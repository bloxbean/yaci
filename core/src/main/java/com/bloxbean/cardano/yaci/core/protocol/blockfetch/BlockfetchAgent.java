package com.bloxbean.cardano.yaci.core.protocol.blockfetch;

import com.bloxbean.cardano.yaci.core.common.EraUtil;
import com.bloxbean.cardano.yaci.core.common.GenesisConfig;
import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockHeaderSerializer;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.model.serializers.ByronBlockSerializer;
import com.bloxbean.cardano.yaci.core.model.serializers.ByronEbBlockSerializer;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.messages.*;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;

import static com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchState.Idle;

@Slf4j
public class BlockfetchAgent extends Agent<BlockfetchAgentListener> {
    private Point from;
    private Point to;
    private byte[] lastDeliveredBlock;
    private boolean resuming;
    private boolean shutDown;
    private final long startTime;
    private long counter;
    private long errorBlks;
    private volatile byte[] blockBytes;

    public BlockfetchAgent() {
        this(true);
    }
    public BlockfetchAgent(boolean isClient) {
        super(isClient);
        this.currentState = Idle;

        this.startTime = System.currentTimeMillis();
    }

    @Override
    public int getProtocolId() {
        return 3;
    }

    @Override
    public Message buildNextMessage() {
        if (shutDown)
            return new ClientDone();

        switch ((BlockfetchState) currentState) {
            case Idle:
                if (from != null && to != null) {
                    return new RequestRange(from, to);
                } else
                    return null;
            default:
                return null;
        }
    }

    @Override
    public void processResponse(Message message) {
        if (message == null) return;
        if (message instanceof StartBatch) {
            if (log.isDebugEnabled())
                log.debug("Batch starting !!!");
            onBachStart();
        } else if (message instanceof BatchDone) { //Blocks found
            if (log.isDebugEnabled())
                log.debug("BatchDone >> {}", message);
            onBatchDone();
        } else if (message instanceof NoBlocks) {
            if (log.isDebugEnabled()) {
                log.debug("NoBlocks {}", message);
                log.debug("NoBlocks : {} to {}", from, to);
            }

            log.warn("NoBlocks : {} to {}", from, to);
            onNoBlocks(from, to);
        } else if (message instanceof MsgBlock) {
            if (log.isDebugEnabled())
                log.debug("Msg block");
            onReceiveBlocks((MsgBlock) message);
        }
    }

    private void onNoBlocks(Point fromPoint, Point toPoint) {
        clearResumeState();
        getAgentListeners().stream()
                .forEach(blockfetchAgentListener -> blockfetchAgentListener.noBlockFound(fromPoint, toPoint));
    }

    private void onBachStart() {
        getAgentListeners().stream().forEach(blockfetchAgentListener -> blockfetchAgentListener.batchStarted());
    }

    private void onReceiveBlocks(MsgBlock message) {
        byte[] body = message.getBytes();
        blockBytes = body; //for this block's callbacks only: not kept after them
        try {
            receiveBlock(body);
        } finally {
            blockBytes = null;
        }
    }

    private void receiveBlock(byte[] body) {

        // A reconnect requests the range from the last delivered point, inclusively.
        // Compare only the first reply. A fresh fetch may intentionally replay the same block.
        if (resuming) {
            resuming = false;
            if (Arrays.equals(lastDeliveredBlock, body))
                return;
        }

        try {
            int eraValue = EraUtil.getEraValue(body);
            Era era = EraUtil.getEra(eraValue);

            if (era == Era.Byron) {
                if (eraValue == 0) { //Epoch boundry block
                    ByronEbBlock block = ByronEbBlockSerializer.INSTANCE.deserialize(body);

                    //move from cursor
                    counter++;
                    getAgentListeners().stream().forEach(blockfetchAgentListener -> blockfetchAgentListener.byronEbBlockFound(block));

                    long absoluteSlot = GenesisConfig.getInstance().absoluteSlot(Era.Byron,
                            block.getHeader().getConsensusData().getEpoch(), 0);
                    this.from = new Point(absoluteSlot, block.getHeader().getBlockHash());
                } else if (eraValue == 1) {
                    ByronMainBlock block = ByronBlockSerializer.INSTANCE.deserialize(body);

                    //move from cursor
                    counter++;
                    getAgentListeners().stream().forEach(blockfetchAgentListener -> blockfetchAgentListener.byronBlockFound(block));

                    long absoluteSlot = GenesisConfig.getInstance().absoluteSlot(Era.Byron,
                            block.getHeader().getConsensusData().getSlotId().getEpoch(),
                            block.getHeader().getConsensusData().getSlotId().getSlot());
                    this.from = new Point(absoluteSlot, block.getHeader().getBlockHash());
                }
            } else {
                Block block = BlockSerializer.INSTANCE.deserialize(body);
                if (log.isDebugEnabled())
                    log.info("Block >> {}, {}, {}", eraValue, block.getHeader().getHeaderBody().getBlockNumber(), block.getHeader().getHeaderBody().getSlot());

                //move from cursor
                counter++;
                getAgentListeners().stream().forEach(blockfetchAgentListener -> blockfetchAgentListener.blockFound(block));
                this.from = new Point(block.getHeader().getHeaderBody().getSlot(), block.getHeader().getHeaderBody().getBlockHash());
            }
            // Advance only after the listeners have accepted the block.
            if (to != null)
                lastDeliveredBlock = body;
        } catch (Exception e) {
            errorBlks++;
            log.error("Error in parsing", e);

            Long blockNumber = null;
            //Catch exception to avoid exception propagation
            try {
                // Diagnostics must not decode the failing transaction data again.
                BlockHeader blockHeader = BlockHeaderSerializer.INSTANCE.deserializeHeaderOfBlock(body);
                log.error("BlockHeader >> Block No: " + blockHeader.getHeaderBody().getBlockNumber() + ", Slot: " + blockHeader.getHeaderBody().getSlot());
                blockNumber = blockHeader.getHeaderBody().getBlockNumber();
            } catch (Exception | StackOverflowError e1) {
                log.error("Error in parsing block header", e1);
            }

            var blockParseException = new BlockParseRuntimeException(blockNumber, body, e);
            getAgentListeners().stream().forEach(blockfetchAgentListener -> blockfetchAgentListener.onParsingError(blockParseException));
        }
    }

    private void onBatchDone() {
        clearResumeState();
        getAgentListeners().stream().forEach(blockfetchAgentListener -> blockfetchAgentListener.batchDone());
        from = null;
        to = null;

        long timeTaken = ((System.currentTimeMillis() - startTime) / 1000) / 60;

        if (log.isDebugEnabled()) {
            log.debug("Batch done");
            log.debug("Total no of block processed: " + counter);
            log.debug("Total no of err blocks: " + errorBlks);
            log.debug("Agent finished in : " + timeTaken + " min");
        }

        getAgentListeners().stream().forEach(blockfetchAgentListener -> blockfetchAgentListener.readyForNextBatch());
    }

    @Override
    public boolean isDone() {
        return currentState == BlockfetchState.Done;
    }

    private void clearResumeState() {
        lastDeliveredBlock = null;
        resuming = false;
    }

    public void shutdown() {
        this.shutDown = true;
    }


    @Override
    public void reset() {
        resuming = lastDeliveredBlock != null;
        this.currentState = Idle;
    }

    public void resetPoints(Point from, Point to) {
        clearResumeState();
        this.from = from;
        this.to = to;
    }

    /**
     * Sends {@code RequestRange(from, to)} now, even while earlier requests are unanswered: BlockFetch allows a client
     * to pipeline its requests, and the peer answers them in order, each with {@code StartBatch} ... {@code BatchDone}
     * or with {@code NoBlocks}. The caller matches the answers to its requests; this agent's cursor and state are not
     * used, so do not mix this with {@link #resetPoints} and {@code sendNextMessage} on one connection.
     */
    public void requestRange(Point from, Point to) {
        writeMessage(new RequestRange(from, to), null);
    }

    /**
     * The bytes of the block being received, as sent ({@code MsgBlock}'s block bytes): set only while that block's
     * listeners are called (its block or parse error callback), null otherwise.
     */
    public byte[] getBlockBytes() {
        return blockBytes;
    }
}
