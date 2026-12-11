package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.common.GenesisConfig;
import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.byron.ByronBlockHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.ChainSyncAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.ChainsyncAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import io.netty.channel.Channel;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * {@link BlockSync} on one connection (ADR 0018 D10): the listener calls of an {@link N2NChainSyncFetcher}, delivered
 * on one thread of their own, in the order the agents raised them, and ChainSync paced by those deliveries.
 * <ul>
 *   <li><b>One delivery thread per start.</b> Every listener call runs there, so a certifying block can wait for its
 *       endorser block (fetched over LeiosFetch on this same connection) without holding the connection's event
 *       loop. Calls are serialized, with happens-before between them (C1).</li>
 *   <li><b>Paced by delivery.</b> A block is confirmed (ChainSync's resume point) and {@code RequestNext} is sent only
 *       once the block's delivery concluded: {@code onBlock} returned → confirm, then {@code RequestNext}; it threw,
 *       or the block did not parse → its {@code onParsingError}, then {@code RequestNext} without a confirm; a halt
 *       or a stop → neither. So one block is in flight, and nothing waits behind it but its own markers.</li>
 *   <li><b>Reconnect.</b> A new connection's handshake starts ChainSync again only once the waiting block's delivery
 *       concluded, so its {@code FindIntersect} starts from the last block delivered. Callbacks raised before the
 *       close are still delivered, in order.</li>
 *   <li><b>Start-up.</b> A callback raised on the thread inside {@code start()} (the connection start's
 *       {@code onDisconnect}) is delivered at once on that thread, as today (D1's start-up exception): a
 *       {@code startSync} from inside another helper's {@code batchDone} gets it re-entrant, not concurrent.</li>
 *   <li><b>Stop.</b> Once {@link #stop()} returned, no queued callback is delivered but the close's
 *       {@code onDisconnect} (I-Stop); a block whose delivery already began finishes it.</li>
 *   <li><b>A failed {@code onRollback}</b> stalls the sync, as today: nothing more is delivered or asked for, so no
 *       block of the new fork lands on state that was not rolled back (C4). The same for an {@code Error} thrown by a
 *       listener for a block. A restart recovers.</li>
 *   <li><b>A private BlockFetch</b> ({@link #fetchPrivately}) fetches a certifying block's parent for its endorser
 *       block announcement. Its block and batch markers reach no listener (I-Suppress).</li>
 * </ul>
 * The connection's state here is guarded by one lock, and no agent is called while it is held: agents call this
 * class holding their own lock.
 * <p>
 * Known limitations (simpler than ADR 0018 D10's text; each gives a trace today's path can give too):
 * <ul>
 *   <li>No sibling handling: if the peer switches to another child of the parent while a certifying block waits
 *       across a reconnect, the block is completed or halts as usual, and the next {@code FindIntersect} from it may
 *       find no intersection ({@code intersactNotFound}, which callers already restart on).</li>
 *   <li>A connection this side closes (a LeiosFetch stall, a parent lookup given up) is not private: the listener
 *       sees {@code onDisconnect}, {@code intersactFound} and the roll back to the last delivered block, as after any
 *       reconnect.</li>
 *   <li>A parent is looked up only at a point this start knows (the intersection or a rollback point). A certifying
 *       block whose parent's body failed to parse cannot be completed, and is skipped or halts.</li>
 *   <li>The hand-over from {@code BlockRangeSync} to {@code BlockSync} on one listener is not gated: it overlaps as
 *       today.</li>
 * </ul>
 */
@Slf4j
final class PacedDelivery {
    private static final long IDLE_SECONDS = 30;
    private final ChainsyncAgent chainSync;
    private final BlockfetchAgent blockFetch;
    private final PipelinedLeiosFetchAgent leiosFetch;
    private final BooleanSupplier halted;
    private final List<ChainSyncAgentListener> chainSyncListeners = new CopyOnWriteArrayList<>();
    private final List<BlockfetchAgentListener> blockFetchListeners = new CopyOnWriteArrayList<>();
    private final ExecutorService delivery;
    /** The thread inside the fetcher's {@code start()}, or null. */
    private volatile Thread startingThread;

    private final Object lock = new Object();
    /** The current connection's handshake was accepted; false from its close. */
    private boolean ready;
    /** Completed when a handshake is accepted; replaced at each close. */
    private CompletableFuture<Void> connected = new CompletableFuture<>();
    /** A block's delivery has not concluded: ChainSync sends nothing until it has. */
    private boolean awaiting;
    private volatile boolean stopped;
    /** A listener's {@code onRollback} failed, or it threw an Error for a block: the sync stalls, as today. */
    private volatile boolean broken;
    /** The private BlockFetch outstanding, or null. */
    private PrivateFetch privateFetch;

    /** One private BlockFetch: requested once BlockFetch is idle; its markers are dropped until its batch ends. */
    private static final class PrivateFetch {
        final Point point;
        final CompletableFuture<Block> result = new CompletableFuture<>();
        /** The connection it was asked on: closed if the lookup is given up while outstanding. */
        Channel channel;
        boolean sent;
        /** Its block, handed over when its batch ends (BlockFetch is idle again then). */
        Block block;

        PrivateFetch(Point point) {
            this.point = point;
        }
    }

    PacedDelivery(ChainsyncAgent chainSync, BlockfetchAgent blockFetch, PipelinedLeiosFetchAgent leiosFetch,
                  BooleanSupplier halted) {
        this.chainSync = chainSync;
        this.blockFetch = blockFetch;
        this.leiosFetch = leiosFetch;
        this.halted = halted != null ? halted : () -> false;
        //one thread at most, so calls stay in order; it ends when idle, and is never shut down: the close's
        //onDisconnect after a stop is still delivered, as today
        java.util.concurrent.ThreadPoolExecutor executor = new java.util.concurrent.ThreadPoolExecutor(1, 1,
                IDLE_SECONDS, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>(),
                task -> {
                    Thread thread = new Thread(task, "yaci-blocksync-delivery");
                    thread.setDaemon(true);
                    return thread;
                });
        executor.allowCoreThreadTimeOut(true);
        this.delivery = executor;
    }

    void addChainSyncListener(ChainSyncAgentListener listener) {
        chainSyncListeners.add(listener);
    }

    void addBlockFetchListener(BlockfetchAgentListener listener) {
        blockFetchListeners.add(listener);
    }

    PipelinedLeiosFetchAgent leiosFetch() {
        return leiosFetch;
    }

    // ---- the connection, on its event loop ----

    /** The handshake was accepted: ChainSync starts, unless a block's delivery has not concluded yet. */
    void handshakeOk() {
        boolean start;
        CompletableFuture<Void> nowConnected;
        synchronized (lock) {
            ready = true;
            nowConnected = connected;
            start = !awaiting && !stopped && !broken;
        }
        nowConnected.complete(null);
        if (start)
            chainSync.sendNextMessage();
    }

    /** Stops: nothing more is sent, and of the queued calls only close reports are delivered. */
    void stop() {
        PrivateFetch outstanding;
        synchronized (lock) {
            stopped = true;
            ready = false;
            outstanding = privateFetch;
            privateFetch = null;
        }
        if (outstanding != null)
            outstanding.result.cancel(false);
    }

    // ---- ChainSync: delivered in order; the fetcher's own listener drives the protocol ----

    /** Registered on the ChainSync agent. */
    final ChainSyncAgentListener chainSyncSide = new ChainSyncAgentListener() {

        @Override
        public void intersactFound(Tip tip, Point point) {
            toChainSync(l -> l.intersactFound(tip, point));
        }

        @Override
        public void intersactNotFound(Tip tip) {
            toChainSync(l -> l.intersactNotFound(tip));
        }

        @Override
        public void rollforward(Tip tip, BlockHeader blockHeader) {
            toChainSync(l -> l.rollforward(tip, blockHeader));
        }

        @Override
        public void rollforward(Tip tip, BlockHeader blockHeader, byte[] originalHeaderBytes) {
            toChainSync(l -> l.rollforward(tip, blockHeader, originalHeaderBytes));
        }

        @Override
        public void rollforwardByronEra(Tip tip, ByronBlockHead byronBlockHead) {
            toChainSync(l -> l.rollforwardByronEra(tip, byronBlockHead));
        }

        @Override
        public void rollforwardByronEra(Tip tip, ByronBlockHead byronBlockHead, byte[] originalHeaderBytes) {
            toChainSync(l -> l.rollforwardByronEra(tip, byronBlockHead, originalHeaderBytes));
        }

        @Override
        public void rollforwardByronEra(Tip tip, ByronEbHead byronEbHead) {
            toChainSync(l -> l.rollforwardByronEra(tip, byronEbHead));
        }

        @Override
        public void rollforwardByronEra(Tip tip, ByronEbHead byronEbHead, byte[] originalHeaderBytes) {
            toChainSync(l -> l.rollforwardByronEra(tip, byronEbHead, originalHeaderBytes));
        }

        @Override
        public void rollbackward(Tip tip, Point toPoint) {
            post(() -> {
                if (stopped || broken)
                    return;
                for (ChainSyncAgentListener listener : chainSyncListeners) {
                    try {
                        listener.rollbackward(tip, toPoint);
                    } catch (Throwable e) {
                        log.error("onRollback failed: the sync stalls until it is restarted", e);
                        broken = true; //as today, where the exception stops ChainSync (C4)
                        return;
                    }
                }
            });
        }

        @Override
        public void onDisconnect() {
            closed();
            post(() -> each(chainSyncListeners, ChainSyncAgentListener::onDisconnect));
        }
    };

    // ---- BlockFetch ----

    /** Registered on the BlockFetch agent. */
    final BlockfetchAgentListener blockFetchSide = new BlockfetchAgentListener() {

        @Override
        public void blockFound(Block block) {
            if (takenPrivately(block))
                return;
            Point point = new Point(block.getHeader().getHeaderBody().getSlot(),
                    block.getHeader().getHeaderBody().getBlockHash());
            deliverBlock(l -> l.blockFound(block), block.getHeader().getHeaderBody().getBlockNumber(), point,
                    blockFetch.getBlockBytes());
        }

        @Override
        public void byronBlockFound(ByronMainBlock byronBlock) {
            if (privateFetchSent())
                return;
            long slot = GenesisConfig.getInstance().absoluteSlot(Era.Byron,
                    byronBlock.getHeader().getConsensusData().getSlotId().getEpoch(),
                    byronBlock.getHeader().getConsensusData().getSlotId().getSlot());
            deliverBlock(l -> l.byronBlockFound(byronBlock), null, new Point(slot, byronBlock.getHeader().getBlockHash()),
                    blockFetch.getBlockBytes());
        }

        @Override
        public void byronEbBlockFound(ByronEbBlock byronEbBlock) {
            if (privateFetchSent())
                return;
            long slot = GenesisConfig.getInstance().absoluteSlot(Era.Byron,
                    byronEbBlock.getHeader().getConsensusData().getEpoch(), 0);
            deliverBlock(l -> l.byronEbBlockFound(byronEbBlock), null,
                    new Point(slot, byronEbBlock.getHeader().getBlockHash()), blockFetch.getBlockBytes());
        }

        @Override
        public void onParsingError(BlockParseRuntimeException e) {
            PrivateFetch fetch = sentPrivateFetch();
            if (fetch != null) {
                fetch.result.completeExceptionally(e);
                return;
            }
            synchronized (lock) {
                awaiting = true;
            }
            post(() -> {
                if (stopped || broken)
                    return;
                try {
                    parsingError(e);
                } finally {
                    concluded(null);
                }
            });
        }

        @Override
        public void batchStarted() {
            if (privateFetchSent())
                return;
            toBlockFetch(BlockfetchAgentListener::batchStarted);
        }

        @Override
        public void batchDone() {
            PrivateFetch fetch;
            boolean send = false;
            synchronized (lock) {
                fetch = privateFetch;
                if (fetch != null && fetch.sent)
                    privateFetch = null; //its batch ended
                else if (fetch != null)
                    send = true; //the block's own batch ended: BlockFetch is idle now
            }
            if (fetch != null && fetch.sent) { //handed over only now: BlockFetch is idle for the next block
                if (fetch.block != null)
                    fetch.result.complete(fetch.block);
                else
                    fetch.result.completeExceptionally(new IllegalStateException("No block " + fetch.point));
                return;
            }
            toBlockFetch(BlockfetchAgentListener::batchDone);
            if (send)
                sendPrivately(fetch);
        }

        @Override
        public void noBlockFound(Point from, Point to) {
            PrivateFetch fetch;
            synchronized (lock) {
                fetch = privateFetch != null && privateFetch.sent ? privateFetch : null;
                if (fetch != null)
                    privateFetch = null;
            }
            if (fetch != null) {
                fetch.result.completeExceptionally(new IllegalStateException("The peer has no block " + fetch.point));
                return;
            }
            toBlockFetch(l -> l.noBlockFound(from, to));
        }

        @Override
        public void onDisconnect() {
            closed();
            post(() -> each(blockFetchListeners, BlockfetchAgentListener::onDisconnect));
        }
    };

    /**
     * Both agents report a close, and each report is delivered, as today. The first one ends the connection here: a
     * private BlockFetch fails, and ChainSync waits for the next handshake.
     */
    private void closed() {
        PrivateFetch fetch;
        synchronized (lock) {
            ready = false;
            if (connected.isDone())
                connected = new CompletableFuture<>();
            fetch = privateFetch;
            privateFetch = null;
        }
        if (fetch != null)
            fetch.result.completeExceptionally(new IllegalStateException("The connection closed"));
    }

    // ---- delivery ----

    /** @param bytes the block as received: a listener exception's {@code onParsingError} carries them (C8) */
    private void deliverBlock(Consumer<BlockfetchAgentListener> call, Long blockNumber, Point point, byte[] bytes) {
        synchronized (lock) {
            awaiting = true;
        }
        post(() -> {
            if (stopped || broken)
                return; //I-Stop: not begun before the stop, so not delivered
            Point confirm = null;
            boolean conclude = true;
            try {
                for (BlockfetchAgentListener listener : blockFetchListeners)
                    call.accept(listener);
                confirm = point;
            } catch (Exception e) { //as BlockfetchAgent does: the listener's exception is the block's parsing error
                log.error("Error in parsing", e);
                parsingError(new BlockParseRuntimeException(blockNumber, bytes, e));
            } catch (Throwable e) {
                log.error("A listener failed with an Error for block {}: the sync stalls until it is restarted",
                        blockNumber, e);
                broken = true; //as today: the block is neither confirmed nor followed by a request
                conclude = false;
            } finally {
                if (conclude)
                    concluded(confirm);
            }
        });
    }

    private void parsingError(BlockParseRuntimeException e) {
        for (BlockfetchAgentListener listener : blockFetchListeners) {
            try {
                listener.onParsingError(e);
            } catch (Exception failure) {
                log.error("onParsingError failed", failure);
            }
        }
    }

    /**
     * The block's delivery concluded, on the delivery thread: confirm it (if {@code delivered}), then ask for the next
     * one, unless the start halted or stopped. With no accepted connection, the next handshake asks.
     */
    private void concluded(Point delivered) {
        if (halted.getAsBoolean() || stopped || broken)
            return; //neither: the start ends (or stalls, as today)
        Channel channel;
        try {
            if (delivered != null)
                chainSync.confirmBlock(delivered); //sets the resume point first; a reset racing it changes nothing else
        } finally {
            synchronized (lock) {
                awaiting = false;
                channel = ready && !stopped ? chainSync.getChannel() : null;
            }
        }
        if (channel == null)
            return; //no accepted connection: the next handshake asks
        try {
            channel.eventLoop().execute(() -> {
                synchronized (lock) {
                    if (!ready || stopped || chainSync.getChannel() != channel)
                        return; //closed meanwhile: the next handshake asks
                }
                chainSync.sendNextMessage();
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.debug("The connection's loop has shut down: the start was stopped");
        }
    }

    /** Ordinary callbacks: dropped once the start stopped or stalled. */
    private void toChainSync(Consumer<ChainSyncAgentListener> call) {
        post(() -> {
            if (!stopped && !broken)
                each(chainSyncListeners, call);
        });
    }

    private void toBlockFetch(Consumer<BlockfetchAgentListener> call) {
        post(() -> {
            if (!stopped && !broken)
                each(blockFetchListeners, call);
        });
    }

    private static <L> void each(List<L> listeners, Consumer<L> call) {
        for (L listener : listeners) {
            try {
                call.accept(listener);
            } catch (Exception e) {
                log.error("A listener failed", e);
            }
        }
    }

    /** The fetcher's {@code start()} runs {@code start} on this thread; callbacks it raises run at once (D1). */
    void starting(Runnable start) {
        startingThread = Thread.currentThread();
        try {
            start.run();
        } finally {
            startingThread = null;
        }
    }

    private void post(Runnable task) {
        if (Thread.currentThread() == startingThread) {
            task.run(); //start-up: nothing can be queued before it
            return;
        }
        delivery.execute(task);
    }

    // ---- the private BlockFetch, from the delivery thread ----

    /** Completes when a handshake is accepted on the current connection (at once if it is). */
    CompletableFuture<Void> connected() {
        synchronized (lock) {
            return connected;
        }
    }

    /**
     * Fetches the block at {@code point} over this connection's BlockFetch, for this side only: nothing reaches a
     * listener. Called from the delivery thread while a block waits, so ChainSync is idle and BlockFetch idle once
     * the waiting block's batch has ended.
     */
    CompletableFuture<Block> fetchPrivately(Point point) {
        PrivateFetch fetch = new PrivateFetch(point);
        Channel channel;
        synchronized (lock) {
            if (!ready || stopped)
                return CompletableFuture.failedFuture(new IllegalStateException("No connection"));
            if (privateFetch != null)
                return CompletableFuture.failedFuture(new IllegalStateException("A parent lookup is outstanding"));
            channel = chainSync.getChannel();
            if (channel == null)
                return CompletableFuture.failedFuture(new IllegalStateException("No connection"));
            fetch.channel = channel;
            privateFetch = fetch;
        }
        try {
            channel.eventLoop().execute(() -> {
                if (blockFetch.hasAgency())
                    sendPrivately(fetch);
                //else the waiting block's batch has not ended yet: its batchDone sends it
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            fetch.result.completeExceptionally(new IllegalStateException("The connection's loop has shut down"));
        }
        return fetch.result;
    }

    /**
     * The caller gave up on {@code result} (its deadline): if that lookup is still outstanding, its connection is
     * closed, so BlockFetch is not left busy; the reconnect starts afresh.
     */
    void abandonPrivateFetch(CompletableFuture<Block> result) {
        Channel channel = null;
        synchronized (lock) {
            if (privateFetch != null && privateFetch.result == result) {
                channel = privateFetch.channel;
                privateFetch = null;
            }
        }
        if (channel != null) {
            log.warn("No parent block within the lookup's time: the connection is replaced");
            channel.close();
        }
    }

    /** The current connection, or null: an attempt closes only the connection it ran on. */
    Channel channel() {
        synchronized (lock) {
            return ready ? chainSync.getChannel() : null;
        }
    }

    /** On the event loop, with BlockFetch idle. */
    private void sendPrivately(PrivateFetch fetch) {
        synchronized (lock) {
            if (privateFetch != fetch || fetch.sent)
                return;
            fetch.sent = true;
        }
        blockFetch.resetPoints(fetch.point, fetch.point);
        blockFetch.sendNextMessage();
    }

    private boolean takenPrivately(Block block) {
        PrivateFetch fetch = sentPrivateFetch();
        if (fetch == null)
            return false;
        String hash = block.getHeader().getHeaderBody().getBlockHash();
        if (fetch.point.getHash().equals(hash))
            fetch.block = block; //handed over when its batch ends
        else
            fetch.result.completeExceptionally(new IllegalStateException("Asked for " + fetch.point + ", got " + hash));
        return true;
    }

    private boolean privateFetchSent() {
        return sentPrivateFetch() != null;
    }

    private PrivateFetch sentPrivateFetch() {
        synchronized (lock) {
            return privateFetch != null && privateFetch.sent ? privateFetch : null;
        }
    }
}
