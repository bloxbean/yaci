package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import lombok.extern.slf4j.Slf4j;

/**
 * BlockFetch ownership on a range connection (ADR 0018 D4): one operation at a time, each tagged with its purpose.
 * It is the only listener of the connection's {@link BlockfetchAgent}, so nothing reaches an application listener
 * except what an operation publishes (I-Suppress).
 * <ul>
 *   <li>{@link #begin} sets the agent's points and sends the {@code RequestRange}.</li>
 *   <li>Every block, marker and parse error goes to the operation that owns the request.</li>
 *   <li>An operation ends on {@code BatchDone} or {@code NoBlocks}. On both, the agent's cursor is reset here
 *       (today's agent keeps it after {@code NoBlocks}) before the operation is told, so the operation may begin
 *       the next one at once.</li>
 *   <li>{@link #abandon} drops the current operation: whatever its request still delivers is discarded.</li>
 * </ul>
 * Connection loss is reported to the {@link Operation}'s owner separately, through {@code onDisconnect}. Every call
 * into an operation, and every change of ownership, holds the owner's lock, so they are serialized with the owner's
 * other events.
 */
@Slf4j
final class BlockFetchOwnership implements BlockfetchAgentListener {
    enum Purpose {
        /** Step 2's internal {@code [to, to]} or {@code [from, from]}. */
        ANCHOR,
        /** A window of the verified path. */
        WINDOW,
        /** Today's single request, for a whole range or the rest of one. */
        D4C
    }

    /** What an operation is told. Called on the connection's event loop. */
    interface Operation {
        default void batchStarted() {
        }

        void block(RangeBlock block);

        void parsingError(BlockParseRuntimeException e);

        /** {@code BatchDone}: the operation has ended. */
        void done();

        /** {@code NoBlocks}: the operation has ended. */
        void noBlocks();
    }

    private record Owned(Purpose purpose, Point from, Point to, Operation operation) {
    }

    private final BlockfetchAgent agent;
    private final Object lock;
    private final Runnable onDisconnect;
    private Owned current;

    /**
     * @param lock         the owner's lock, held for every call into an operation
     * @param onDisconnect told of every {@code onDisconnect} of the agent: a close, and each connection start
     */
    BlockFetchOwnership(BlockfetchAgent agent, Object lock, Runnable onDisconnect) {
        this.agent = agent;
        this.lock = lock;
        this.onDisconnect = onDisconnect;
        agent.addListener(this);
    }

    void begin(Purpose purpose, Point from, Point to, Operation operation) {
        synchronized (lock) {
            if (current != null)
                throw new IllegalStateException("BlockFetch is owned by a " + current.purpose() + " operation");
            current = new Owned(purpose, from, to, operation);
            agent.resetPoints(from, to);
            agent.sendNextMessage();
        }
    }

    /** Drops the current operation, if any: its request's remaining replies are discarded. */
    void abandon() {
        synchronized (lock) {
            current = null;
            agent.resetPoints(null, null);
        }
    }

    Purpose purpose() {
        synchronized (lock) {
            return current != null ? current.purpose() : null;
        }
    }

    @Override
    public void batchStarted() {
        synchronized (lock) {
            if (current != null)
                current.operation().batchStarted();
        }
    }

    @Override
    public void blockFound(Block block) {
        block(RangeBlock.of(block));
    }

    @Override
    public void byronBlockFound(ByronMainBlock byronBlock) {
        block(RangeBlock.of(byronBlock));
    }

    @Override
    public void byronEbBlockFound(ByronEbBlock byronEbBlock) {
        block(RangeBlock.of(byronEbBlock));
    }

    private void block(RangeBlock block) {
        synchronized (lock) {
            if (current != null)
                current.operation().block(block);
            else if (log.isDebugEnabled())
                log.debug("Discarded block {} of an abandoned BlockFetch operation", block.header().point());
        }
    }

    @Override
    public void onParsingError(BlockParseRuntimeException e) {
        synchronized (lock) {
            if (current != null)
                current.operation().parsingError(e);
        }
    }

    @Override
    public void batchDone() {
        synchronized (lock) {
            Operation ended = end();
            if (ended != null)
                ended.done();
        }
    }

    @Override
    public void noBlockFound(Point from, Point to) {
        synchronized (lock) {
            Operation ended = end();
            if (ended != null)
                ended.noBlocks();
        }
    }

    /** Ends the current operation: the agent's cursor is reset before the operation may begin the next one. */
    private Operation end() {
        Owned ended = current;
        current = null;
        agent.resetPoints(null, null);
        return ended != null ? ended.operation() : null;
    }

    @Override
    public void onDisconnect() {
        onDisconnect.run();
    }
}
