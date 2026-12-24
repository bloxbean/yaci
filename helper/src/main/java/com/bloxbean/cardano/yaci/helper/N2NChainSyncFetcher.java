package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.common.Constants;
import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.byron.ByronBlockHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.network.TCPNodeClient;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.ChainSyncAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.ChainsyncAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.keepalive.KeepAliveAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.helper.api.Fetcher;
import com.bloxbean.cardano.yaci.core.common.GenesisConfig;
import com.bloxbean.cardano.yaci.core.model.Era;
import lombok.extern.slf4j.Slf4j;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Use this fetcher to fetch blocks from the current tip or from a wellknown point. The fetcher connects to a remote
 * Cardano node through node host and port using node-to-node mini-protocol.
 * The block can be received by passing a {@link Consumer} to the start method.
 * The following listeners can be added to receive various events from the agents
 * 1. {@link BlockfetchAgentListener} - To listen to events published by {@link BlockfetchAgent}
 * 2. {@link ChainSyncAgentListener} - To listen to events published by {@link ChainsyncAgent}
 * <p>
 * Blocks are delivered as received, including through {@link #start(Consumer)}: a Leios block that certifies an
 * endorser block comes without the endorser block's transactions. {@link BlockSync} delivers such blocks complete.
 */
@Slf4j
public class N2NChainSyncFetcher implements Fetcher<Block> {
    private String host;
    private int port;
    private final PeerAddress.Tracker mainPeer;
    private VersionTable versionTable;
    private Point wellKnownPoint;
    private boolean syncFromLatest;
    private boolean tipFound = false;
    private HandshakeAgent handshakeAgent;
    private KeepAliveAgent keepAliveAgent;
    private ChainsyncAgent chainSyncAgent;
    private BlockfetchAgent blockFetchAgent;
    private TCPNodeClient n2nClient;
    /** {@link BlockSync} on one connection (ADR 0018 D10): delivery and pacing; null otherwise. */
    private PacedDelivery paced;

    private int lastKeepAliveResponseCookie = 0;
    private long lastKeepAliveResponseTime = 0;

    /**
     * Construct {@link N2NChainSyncFetcher} to sync the blockchain
     *
     * @param host           Cardano node host
     * @param port           Cardano node port
     * @param wellKnownPoint a well known point
     * @param protocolMagic  protocol magic
     */
    public N2NChainSyncFetcher(String host, int port, Point wellKnownPoint, long protocolMagic) {
        this(host, port, wellKnownPoint, N2NVersionTableConstant.v4AndAbove(protocolMagic), true);
    }

    /**
     * Construct {@link N2NChainSyncFetcher} to sync the blockchain
     * @param host  Cardano node host
     * @param port  Cardano node port
     * @param wellKnownPoint point
     * @param protocolMagic protocol magic
     * @param syncFromLatest true if sync from latest block, false if sync from the well known point
     */
    public N2NChainSyncFetcher(String host, int port, Point wellKnownPoint, long protocolMagic, boolean syncFromLatest) {
        this(host, port, wellKnownPoint, N2NVersionTableConstant.v4AndAbove(protocolMagic), syncFromLatest);
    }

    /**
     * Construct {@link N2NChainSyncFetcher} to sync the blockchain
     *
     * @param host           Cardano host
     * @param port           Cardano node port
     * @param wellKnownPoint a well known point
     * @param versionTable   N2N version table
     */
    public N2NChainSyncFetcher(String host, int port, Point wellKnownPoint, VersionTable versionTable) {
        this(host, port, wellKnownPoint, versionTable, true);
    }

    /**
     * Construct {@link N2NChainSyncFetcher} to sync the blockchain
     *
     * @param host           Cardano node host
     * @param port           Cardano node port
     * @param wellKnownPoint a well known point
     * @param versionTable   N2N version table
     * @param syncFromLatest true if sync from latest block, false if sync from the well known point
     */
    public N2NChainSyncFetcher(String host, int port, Point wellKnownPoint, VersionTable versionTable, boolean syncFromLatest) {
        this(host, port, wellKnownPoint, versionTable, syncFromLatest, null);
    }

    /**
     * {@link BlockSync} on one connection (ADR 0018 D10), with {@code halted} non-null: the connection also runs
     * LeiosFetch; listeners are called on a delivery thread of this fetcher's own, in order; and a block is confirmed,
     * and the next one asked for, only once its delivery concluded ({@link PacedDelivery}).
     *
     * @param halted true once the start halted: nothing more is asked for
     */
    N2NChainSyncFetcher(String host, int port, Point wellKnownPoint, VersionTable versionTable, boolean syncFromLatest,
                        BooleanSupplier halted) {
        this.host = host;
        this.port = port;
        this.mainPeer = new PeerAddress.Tracker(host, port);
        this.versionTable = versionTable;
        this.wellKnownPoint = wellKnownPoint;
        this.syncFromLatest = syncFromLatest;

        init(halted);
    }

    private void init(BooleanSupplier halted) {
        handshakeAgent = new HandshakeAgent(versionTable);
        keepAliveAgent = new KeepAliveAgent();
        chainSyncAgent = new ChainsyncAgent(new Point[]{wellKnownPoint});
        blockFetchAgent = new BlockfetchAgent();
        blockFetchAgent.resetPoints(wellKnownPoint, wellKnownPoint);
        PipelinedLeiosFetchAgent leiosFetchAgent = halted != null ? new PipelinedLeiosFetchAgent() : null;
        if (leiosFetchAgent != null)
            paced = new PacedDelivery(chainSyncAgent, blockFetchAgent, leiosFetchAgent, halted,
                    () -> ClientRetirement.shutdownNow(this, this::shutdown));

        handshakeAgent.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
                keepAliveAgent.sendKeepAlive(1234);
                //start
                if (paced != null)
                    paced.handshakeOk(); //unless a block's delivery has not concluded yet
                else
                    chainSyncAgent.sendNextMessage();
            }
        });

        chainSyncAgent.addListener(new ChainSyncAgentListener() {
            @Override
            public void intersactFound(Tip tip, Point point) {
                if (log.isDebugEnabled()) {
                    log.debug("Intersect found : Point : {},  Tip: {}", point, tip);
                    log.debug("Tip Found: {}", tipFound);
                }

                if (syncFromLatest) {
                    if (!tip.getPoint().equals(point) && !tipFound) {
                        chainSyncAgent.reset(tip.getPoint());
                        tipFound = true;
                    }
                } else {
                    if (!tipFound) {
                        chainSyncAgent.reset(point);
                        tipFound = true;
                    }
                }

                chainSyncAgent.sendNextMessage();
            }

            @Override
            public void intersactNotFound(Tip tip) {
                log.error("IntersactNotFound: {}", tip);
            }

            @Override
            public void rollforward(Tip tip, BlockHeader blockHeader) {
                long slot = blockHeader.getHeaderBody().getSlot();
                String hash = blockHeader.getHeaderBody().getBlockHash();

                resetBlockFetchAgentAndFetchBlock(slot, hash);
            }

            @Override
            public void rollforwardByronEra(Tip tip, ByronBlockHead byronHead) {
                long absoluteSlot = byronHead.getConsensusData().getAbsoluteSlot();
                String hash = byronHead.getBlockHash();
                resetBlockFetchAgentAndFetchBlock(absoluteSlot, hash);
            }

            @Override
            public void rollforwardByronEra(Tip tip, ByronEbHead byronEbHead) {
                long epoch = byronEbHead.getConsensusData().getEpoch();
                String hash = byronEbHead.getBlockHash();
                resetBlockFetchAgentAndFetchBlock(byronEbHead.getConsensusData().getAbsoluteSlot(), hash);
            }

            @Override
            public void rollbackward(Tip tip, Point toPoint) {
                chainSyncAgent.sendNextMessage();
            }
        });

        if (paced != null) {
            //the paced delivery confirms and asks for the next block once a block's delivery concluded
            chainSyncAgent.addListener(paced.chainSyncSide);
            blockFetchAgent.addListener(paced.blockFetchSide);
        } else blockFetchAgent.addListener(new BlockfetchAgentListener() {
            @Override
            public void blockFound(Block block) {
                if (log.isDebugEnabled()) {
                    log.debug("Block Found >> " + block);
                }

                Point fetchedPoint = new Point(
                    block.getHeader().getHeaderBody().getSlot(),
                    block.getHeader().getHeaderBody().getBlockHash()
                );
                chainSyncAgent.confirmBlock(fetchedPoint);

                chainSyncAgent.sendNextMessage();
            }

            @Override
            public void byronBlockFound(ByronMainBlock byronBlock) {
                long absoluteSlot = GenesisConfig.getInstance().absoluteSlot(Era.Byron,
                        byronBlock.getHeader().getConsensusData().getSlotId().getEpoch(),
                        byronBlock.getHeader().getConsensusData().getSlotId().getSlot());

                Point fetchedPoint = new Point(
                    absoluteSlot,
                    byronBlock.getHeader().getBlockHash()
                );

                chainSyncAgent.confirmBlock(fetchedPoint);

                chainSyncAgent.sendNextMessage();
            }

            @Override
            public void byronEbBlockFound(ByronEbBlock byronEbBlock) {
                long absoluteSlot = GenesisConfig.getInstance().absoluteSlot(
                    Era.Byron,
                    byronEbBlock.getHeader().getConsensusData().getEpoch(),
                    0
                );
                Point fetchedPoint = new Point(
                    absoluteSlot,
                    byronEbBlock.getHeader().getBlockHash()
                );
                chainSyncAgent.confirmBlock(fetchedPoint);

                chainSyncAgent.sendNextMessage();
            }

            @Override
            public void onParsingError(BlockParseRuntimeException e) {
                chainSyncAgent.sendNextMessage();
            }
        });

        keepAliveAgent.addListener(response -> {
            lastKeepAliveResponseCookie = response.getCookie();
            lastKeepAliveResponseTime = System.currentTimeMillis();
        });

        n2nClient = leiosFetchAgent != null
                ? new TCPNodeClient(host, port, handshakeAgent, keepAliveAgent, chainSyncAgent, blockFetchAgent,
                        leiosFetchAgent)
                : new TCPNodeClient(host, port, handshakeAgent, keepAliveAgent, chainSyncAgent, blockFetchAgent);
    }

    private void resetBlockFetchAgentAndFetchBlock(long slot, String hash) {
        if (log.isDebugEnabled()) {
            log.debug("Rolled to slot: {}, block: {}", slot, hash);
        }

        blockFetchAgent.resetPoints(new Point(slot, hash), new Point(slot, hash));

        if (log.isDebugEnabled())
            log.debug("Trying to fetch block for {}", new Point(slot, hash));
        blockFetchAgent.sendNextMessage();
    }

    /**
     * Invoke this method or {@link #start()} method to start the sync process
     *
     * @param consumer
     */
    @Override
    public void start(Consumer<Block> consumer) {
        BlockfetchAgentListener blocks = new BlockfetchAgentListener() {
            @Override
            public void blockFound(Block block) {
                if (consumer != null)
                    consumer.accept(block);
            }
        };
        if (paced != null) {
            if (consumer != null)
                paced.addBlockFetchListener(blocks);
            paced.starting(n2nClient::start); //its start-up onDisconnect is delivered on this thread, as today
            return;
        } else {
            blockFetchAgent.addListener(blocks);
        }

        n2nClient.start();
    }

    /**
     * Add a {@link BlockfetchAgentListener} to listen to {@link BlockfetchAgent} events
     *
     * @param listener
     */
    public void addBlockFetchListener(BlockfetchAgentListener listener) {
        if (this.isRunning())
            throw new IllegalStateException("Listener can be added only before start() call");

        if (listener != null && paced != null)
            paced.addBlockFetchListener(listener);
        else if (listener != null)
            blockFetchAgent.addListener(listener);
    }

    /**
     * Add a {@link ChainSyncAgentListener} to listen to {@link ChainsyncAgent} events
     *
     * @param listener
     */
    public void addChainSyncListener(ChainSyncAgentListener listener) {
        if (this.isRunning())
            throw new IllegalStateException("Listener can be added only before start() call");

        if (listener != null && paced != null)
            paced.addChainSyncListener(listener);
        else if (listener != null)
            chainSyncAgent.addListener(listener);
    }

    /**
     * Send keep alive message
     * @param cookie
     */
    public void sendKeepAliveMessage(int cookie) {
        if (n2nClient.isRunning())
            keepAliveAgent.sendKeepAlive(cookie);
    }

    /**
     * Get the last keep alive response cookie
     * @return
     */
    public int getLastKeepAliveResponseCookie() {
        return lastKeepAliveResponseCookie;
    }

    /**
     * Get the last keep alive response time
     * @return
     */
    public long getLastKeepAliveResponseTime() {
        return lastKeepAliveResponseTime;
    }

    /**
     * Check if the connection is alive
     *
     * @return
     */
    @Override
    public boolean isRunning() {
        return n2nClient.isRunning();
    }

    /**
     * The version the handshake of this fetcher's connection accepted, or null before a handshake succeeded.
     */
    AcceptVersion getAcceptedVersion() {
        return handshakeAgent != null ? handshakeAgent.getProtocolVersion() : null;
    }

    /**
     * The address this fetcher's connection is connected to, else its configured host and port: side connections dial
     * it so they reach the same relay (ADR 0016 D4a).
     */
    PeerAddress mainPeer() {
        return mainPeer.current(handshakeAgent);
    }

    /**
     * Shutdown connection
     */
    @Override
    public void shutdown() {
        if (paced != null)
            paced.stop(); //nothing more is sent; callbacks already raised are still delivered
        n2nClient.shutdown();
    }

    /** The paced delivery of {@link BlockSync} on one connection, else null. */
    PacedDelivery paced() {
        return paced;
    }

    public static void main(String[] args) throws Exception {
        N2NChainSyncFetcher chainSyncFetcher = new N2NChainSyncFetcher("localhost", 30000, Constants.WELL_KNOWN_PREPROD_POINT, Constants.PREPROD_PROTOCOL_MAGIC);

        chainSyncFetcher.addChainSyncListener(new ChainSyncAgentListener() {
            @Override
            public void rollforward(Tip tip, BlockHeader blockHeader) {
                log.info("RollForward !!!");
            }
        });

        chainSyncFetcher.start(block -> {
            log.info(">>>> Block >>>> " + block.getHeader().getHeaderBody().getBlockNumber());
        });
    }
}
