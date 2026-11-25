package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * BlockFetch ownership on a range connection (ADR 0018 D4): each request is an operation tagged with its purpose.
 * It is the only listener of the connection's {@link BlockfetchAgent}, so nothing reaches an application listener
 * except what an operation publishes (I-Suppress).
 * <ul>
 *   <li>{@link #begin} sends the operation's {@code RequestRange} at once ({@link BlockfetchAgent#requestRange}).
 *       Window operations may be pipelined: a window may be requested while earlier ones are unanswered. Any other
 *       operation runs alone.</li>
 *   <li>The peer answers requests in order, so every block, marker and parse error goes to the oldest unanswered
 *       operation. An operation ends on {@code BatchDone} or {@code NoBlocks}; it is removed before it is told, so
 *       it may begin the next one at once.</li>
 *   <li>{@link #abandon} drops every operation. Their requests stay counted until answered: what they still deliver
 *       is discarded, and never reaches a later operation. A new connection starts with nothing outstanding.</li>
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
    /** The live operations, oldest first: the peer answers their requests in this order. */
    private final Deque<Owned> operations = new ArrayDeque<>();
    /** Requests of abandoned operations still to be answered: they come before every live one. */
    private int abandoned;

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
            Owned last = operations.peekLast();
            if (last != null && (purpose != Purpose.WINDOW || last.purpose() != Purpose.WINDOW))
                throw new IllegalStateException("BlockFetch is owned by a " + last.purpose() + " operation");
            operations.add(new Owned(purpose, from, to, operation));
            agent.requestRange(from, to);
        }
    }

    /** Drops every operation: the remaining replies to their requests are discarded. */
    void abandon() {
        synchronized (lock) {
            abandoned += operations.size();
            operations.clear();
        }
    }

    /** The purpose of the operation being answered, or null if none is live. */
    Purpose purpose() {
        synchronized (lock) {
            return abandoned == 0 && !operations.isEmpty() ? operations.peek().purpose() : null;
        }
    }

    /** The live operations: requests sent and not yet answered, abandoned ones not counted. */
    int inFlight() {
        synchronized (lock) {
            return operations.size();
        }
    }

    /** The operation the current reply belongs to; null while an abandoned request is being answered. */
    private Operation answering() {
        return abandoned == 0 && !operations.isEmpty() ? operations.peek().operation() : null;
    }

    @Override
    public void batchStarted() {
        synchronized (lock) {
            Operation operation = answering();
            if (operation != null)
                operation.batchStarted();
        }
    }

    @Override
    public void blockFound(Block block) {
        block(RangeBlock.of(block, agent.getBlockBytes()));
    }

    @Override
    public void byronBlockFound(ByronMainBlock byronBlock) {
        block(RangeBlock.of(byronBlock, agent.getBlockBytes()));
    }

    @Override
    public void byronEbBlockFound(ByronEbBlock byronEbBlock) {
        block(RangeBlock.of(byronEbBlock, agent.getBlockBytes()));
    }

    private void block(RangeBlock block) {
        synchronized (lock) {
            Operation operation = answering();
            if (operation != null)
                operation.block(block);
            else if (log.isDebugEnabled())
                log.debug("Discarded block {} of an abandoned BlockFetch operation", block.header().point());
        }
    }

    @Override
    public void onParsingError(BlockParseRuntimeException e) {
        synchronized (lock) {
            Operation operation = answering();
            if (operation != null)
                operation.parsingError(e);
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

    /** Ends the oldest request: an abandoned one, else the oldest live operation, which is returned. */
    private Operation end() {
        if (abandoned > 0) {
            abandoned--;
            return null;
        }
        Owned ended = operations.poll();
        return ended != null ? ended.operation() : null;
    }

    /** A close, or a connection start: nothing is outstanding on a new connection. */
    @Override
    public void onDisconnect() {
        synchronized (lock) {
            operations.clear();
            abandoned = 0;
        }
        onDisconnect.run();
    }
}
