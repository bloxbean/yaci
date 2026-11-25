package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.RollForward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.RangeChainSyncAgent;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.RangeChainSyncListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * {@link BlockRangeSync}'s client with {@link LeiosConfig#isOneConnection()} on (ADR 0018 D4, phase 2): BlockFetch and
 * a header-only ChainSync on one connection, and {@code fetch(from, to)} served as a {@link WindowedRange}.
 * <ul>
 *   <li>The listener given to {@link #addBlockFetchListener} receives only what a range publishes, through
 *       {@link RangeDelivery#synchronous}: blocks and markers reach {@code CompleteBlockAssembler} on this
 *       connection's event loop, as today, and endorser blocks still come over its side connection.</li>
 *   <li>{@code onDisconnect} of the BlockFetch agent is forwarded as today (a close, and each connection start), except
 *       during D4c's private replacement of the connection. That one turns genuine if the fresh connection is not up
 *       within {@value #PROMOTION_MILLIS} ms (D3).</li>
 *   <li>This object's monitor serializes the range: replies (event loop), {@code fetch} (caller), D4c entry (its own
 *       thread). {@link #shutdown} never takes it: it stops the range's publishing at once, and the range is
 *       frozen at its next event.</li>
 * </ul>
 */
@Slf4j
final class WindowedBlockFetcher extends BlockFetcher implements WindowedRange.Connection {
    static final long PROMOTION_MILLIS = 15_000;
    private static final ScheduledExecutorService PROMOTIONS = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "yaci-range-promotion");
        thread.setDaemon(true);
        return thread;
    });

    private final RangeSettings settings;
    private final RangeChainSyncAgent chainSync;
    private final BlockFetchOwnership blockFetch;
    private volatile RangeDelivery delivery;
    private volatile WindowedRange range;
    private boolean connected;
    /** True from D4c's retirement of the connection until the fresh one's handshake: its disconnects are private. */
    private boolean privateReplacement;
    private volatile boolean stopped;

    WindowedBlockFetcher(String host, int port, long protocolMagic, RangeSettings settings) {
        this(host, port, protocolMagic, settings, new RangeChainSyncAgent());
    }

    private WindowedBlockFetcher(String host, int port, long protocolMagic, RangeSettings settings,
                                 RangeChainSyncAgent chainSync) {
        super(host, port, N2NVersionTableConstant.v4AndAbove(protocolMagic), chainSync);
        this.settings = settings;
        this.chainSync = chainSync;
        this.blockFetch = new BlockFetchOwnership(blockfetchAgent(), this, this::connectionLost);
        chainSync.addListener(new HeaderEvents());
        handshakeAgent().addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
                onConnected();
            }
        });
    }

    /** The listener chain the range publishes to; set before {@link #start}. */
    @Override
    public void addBlockFetchListener(BlockfetchAgentListener listener) {
        if (isRunning())
            throw new IllegalStateException("Listener can be added only before start() call");
        if (listener != null)
            this.delivery = RangeDelivery.synchronous(listener);
    }

    @Override
    public void start(Consumer<Block> receiver) {
        if (receiver != null)
            throw new IllegalArgumentException("A windowed range publishes to its BlockFetch listener only");
        startConnection();
    }

    /**
     * Starts a range. Throws if the client is not running, or a range is still in progress (finish it, or stop).
     */
    @Override
    public synchronized void fetch(Point from, Point to) {
        if (!isRunning() || stopped)
            throw new IllegalStateException("fetch() should be called after start()");
        if (range != null && !range.isFinished())
            throw new IllegalStateException("A range is in progress: " + range.state());
        RangeDelivery target = delivery != null ? delivery //with no listener, blocks go nowhere, as on BlockFetcher
                : RangeDelivery.synchronous(new BlockfetchAgentListener() {
                });
        range = new WindowedRange(from, to, settings, chainSync, blockFetch, new RangePublisher(target), this);
        if (connected)
            range.connected();
    }

    @Override
    public void shutdown() {
        stopped = true;
        WindowedRange current = range;
        if (current != null)
            current.stopPublishing(); //without the monitor: a listener blocked in a callback may hold it
        super.shutdown();
    }

    /** The range to drive, or null: none, or stopped (then it is frozen here). Called holding the monitor. */
    private WindowedRange active() {
        WindowedRange current = range;
        if (current != null && stopped)
            current.stop();
        return stopped ? null : current;
    }

    // ---- connection events ----

    private synchronized void onConnected() {
        connected = true;
        privateReplacement = false;
        WindowedRange current = active();
        if (current != null)
            current.connected();
    }

    /** Every onDisconnect of the BlockFetch agent: a close, or a connection start (Session calls it on each). */
    private synchronized void connectionLost() {
        connected = false;
        WindowedRange current = active();
        if (current != null)
            current.connectionLost();
        if (!privateReplacement && delivery != null)
            delivery.disconnected(); //genuine: as today
    }

    /**
     * D4c entry (ADR 0018 D4c, fixed order): retire the connection, then open a fresh one and complete its handshake,
     * on a thread of its own, never the event loop. The range sends its request from {@link #onConnected()}. Phase 2
     * delivers synchronously, so no front block is retained to complete first.
     */
    @Override
    public void replaceForD4c() {
        privateReplacement = true;
        connected = false;
        Thread thread = new Thread(this::replaceConnection, "yaci-range-d4c");
        thread.setDaemon(true);
        thread.start();
    }

    private void replaceConnection() {
        ScheduledFuture<?> promotion = PROMOTIONS.schedule(this::promote, PROMOTION_MILLIS, TimeUnit.MILLISECONDS);
        try {
            if (!stopped)
                restartConnection();
        } catch (RuntimeException e) {
            log.warn("Could not open a fresh connection for today's path (D4c)", e);
        } finally {
            promotion.cancel(false);
        }
        if (stopped)
            super.shutdown(); //a stop that raced the restart: no connection survives it
    }

    /** The private replacement took too long: from now on it is a genuine disconnect (D3). */
    private synchronized void promote() {
        if (!privateReplacement || stopped)
            return;
        privateReplacement = false;
        if (delivery != null)
            delivery.disconnected();
    }

    /** The range's ChainSync replies, serialized with everything else. */
    private final class HeaderEvents implements RangeChainSyncListener {
        @Override
        public void intersectFound(Point point, Tip tip) {
            synchronized (WindowedBlockFetcher.this) {
                WindowedRange current = active();
                if (current != null)
                    current.intersectFound(point);
            }
        }

        @Override
        public void intersectNotFound(Tip tip) {
            synchronized (WindowedBlockFetcher.this) {
                WindowedRange current = active();
                if (current != null)
                    current.intersectNotFound();
            }
        }

        @Override
        public void rollForward(RollForward rollForward) {
            synchronized (WindowedBlockFetcher.this) {
                WindowedRange current = active();
                if (current != null)
                    current.rollForward(rollForward);
            }
        }

        @Override
        public void rollBackward(Point point, Tip tip) {
            synchronized (WindowedBlockFetcher.this) {
                WindowedRange current = active();
                if (current != null)
                    current.rollBackward(point);
            }
        }

        @Override
        public void awaitReply() {
            synchronized (WindowedBlockFetcher.this) {
                WindowedRange current = active();
                if (current != null)
                    current.awaitReply();
            }
        }
    }
}
