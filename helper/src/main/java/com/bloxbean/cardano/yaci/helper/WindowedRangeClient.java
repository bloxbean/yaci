package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.network.ConnectionPolicy;
import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.protocol.StallClock;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.RollForward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.RangeChainSyncListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.Reason;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.helper.listener.TransactionListBuilder;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * {@link BlockRangeSync}'s client with {@link LeiosConfig#isOneConnection()} on (ADR 0018 D4, phase 2): each
 * {@code fetch(from, to)} is a {@link WindowedRange} on the start's one connection, whose lifecycle
 * {@link StartConnection} owns on the start's pinned event loop (D1).
 * <ul>
 *   <li>The listener receives only what a range publishes ({@link RangeDelivery#synchronous}), on the start's loop:
 *       blocks and markers reach {@code CompleteBlockAssembler} as today, and endorser blocks still come over its side
 *       connection. {@code onDisconnect} is reported as today, except for D4c's private replacement.</li>
 *   <li>Everything here runs on that loop, except {@link #fetch} and {@link #shutdown}, which only read volatile state
 *       and post to it: neither waits for a callback in progress.</li>
 * </ul>
 */
@Slf4j
final class WindowedRangeClient implements RangeClient, StartConnection.Owner, WindowedRange.Connection,
        SyncControl.RetiresAtOnce {
    private static final long WATCH_MILLIS = 1_000;
    private final VersionTable versionTable;
    private final RangeSettings settings;
    private final RangeDelivery delivery;
    private final BooleanSupplier halted;
    private final StartConnection lifecycle;
    /** fetch() admits a range, and the loop publishes that the start ends for good, under it. */
    private final Object admission = new Object();
    /** Tests only: runs right after a fetch's range was installed, under the admission lock. A no-op otherwise. */
    volatile Runnable afterInstall = () -> {
    };
    private final PeerAddress.Tracker peer;
    private final DeliveryQueue queue;
    /** The certifying blocks waiting in the queue for their EBs (ADR 0018 D2); null without inline EB txs. */
    private final WaitingBlocks waiting;
    /** Which range is admitted, and its phase: every admission is one transition of this. */
    private final AtomicReference<Slot> slot = new AtomicReference<>(Slot.IDLE);
    private final AtomicLong d4cRanges = new AtomicLong();
    private volatile AcceptVersion acceptedVersion;
    /** D3: a protocol with a request unanswered for this long, listener time excluded, is stalled. */
    private final long stallNanos;
    private long watches;
    private volatile int lastKeepAliveResponseCookie;
    private volatile long lastKeepAliveResponseTime;
    /** Runs on the loop just before D4c asks for direct delivery; tests put a barrier there. */
    volatile Runnable beforeDirectGrant = () -> {
    };
    /**
     * Applied on the loop to a request ("window", "d4c", ...) before it is submitted; tests put a barrier there and
     * see whether the write runs.
     */
    volatile java.util.function.BiFunction<WindowedRange.Request, Runnable, Runnable> writeHook =
            (what, write) -> write;
    /** The thread inside {@link #start}: its start-up {@code onDisconnect} is delivered at once, as today (D1). */
    private volatile Thread startingThread;

    /**
     * @param listener the start's listener chain, as {@code BlockfetchAgent} would call it
     * @param halted   true once that chain halted the start (a Leios halt): no more requests from then on
     */
    /**
     * The admitted range and its phase. {@code IDLE}: none; {@code ACTIVE}: {@code range} runs; {@code FINISHING}: its
     * last callback is queued or running, and {@code held} is a fetch from another thread made meanwhile.
     */
    private record Slot(Phase phase, WindowedRange range, WindowedRange held) {
        static final Slot IDLE = new Slot(Phase.IDLE, null, null);
    }

    private enum Phase {IDLE, ACTIVE, FINISHING}

    /**
     * @param listener the start's listener chain, as {@code BlockfetchAgent} would call it
     * @param queue    the start's delivery queue, at the chain's end ({@link SyncControl})
     * @param halted   true once that chain halted the start (a Leios halt): no more requests from then on
     */
    WindowedRangeClient(String host, int port, long protocolMagic, RangeSettings settings, NodeClientConfig config,
                        BlockfetchAgentListener listener, DeliveryQueue queue, BooleanSupplier halted) {
        this(host, port, protocolMagic, settings, config, listener, queue, halted, StartConnection.Timings.DEFAULT);
    }

    WindowedRangeClient(String host, int port, long protocolMagic, RangeSettings settings, NodeClientConfig config,
                        BlockfetchAgentListener listener, DeliveryQueue queue, BooleanSupplier halted,
                        StartConnection.Timings timings) {
        this(host, port, new ConnectionPolicy(host, port, config), protocolMagic, settings, listener, queue, halted,
                timings);
    }

    WindowedRangeClient(String host, int port, ConnectionPolicy policy, long protocolMagic, RangeSettings settings,
                        BlockfetchAgentListener listener, DeliveryQueue queue, BooleanSupplier halted,
                        StartConnection.Timings timings) {
        this(host, port, policy, protocolMagic, settings, listener, queue, halted, timings, null);
    }

    /** @param assembler the start's {@code CompleteBlockAssembler}, whose certifying blocks then wait in the queue */
    WindowedRangeClient(String host, int port, ConnectionPolicy policy, long protocolMagic, RangeSettings settings,
                        BlockfetchAgentListener listener, DeliveryQueue queue, BooleanSupplier halted,
                        StartConnection.Timings timings, CompleteBlockAssembler assembler) {
        policy.validate(); //a configuration that can never connect fails the start now
        // With Leios, LeiosFetch runs on this connection (ADR 0018), which a Leios node serves from V16. The
        // connection runs no transaction submission, so V16 changes nothing else here.
        this.versionTable = assembler != null
                ? N2NVersionTableConstant.withV16(N2NVersionTableConstant.v4AndAbove(protocolMagic))
                : N2NVersionTableConstant.v4AndAbove(protocolMagic);
        this.settings = settings;
        this.delivery = new Deliveries(RangeDelivery.synchronous(listener),
                assembler != null ? assembler.cache() : null);
        this.queue = queue;
        this.halted = halted;
        this.peer = new PeerAddress.Tracker(host, port);
        this.lifecycle = new StartConnection(policy, this, timings);
        this.waiting = assembler == null ? null : new WaitingBlocks(queue, assembler, new WaitingBlocks.Loop() {
            @Override
            public boolean execute(Runnable task) {
                return lifecycle.execute(task);
            }

            @Override
            public Runnable schedule(Runnable task, long millis) {
                return lifecycle.schedule(task, millis);
            }
        }, new MainLeiosFetch());
        queue.afterTerminal(this::terminalDelivered);
        this.stallNanos = TimeUnit.MILLISECONDS.toNanos(timings.stallMillis());
        queue.listenerFailure(this::listenerFailed);
    }

    // ---- RangeClient ----

    @Override
    public void start(Consumer<Block> receiver) {
        if (receiver != null)
            throw new IllegalArgumentException("A windowed range publishes to its listener only");
        lifecycle.schedule(this::watchStalls, WATCH_MILLIS);
        startingThread = Thread.currentThread();
        try {
            lifecycle.start();
        } finally {
            startingThread = null;
        }
    }

    /**
     * The stall watchdog (ADR 0018 D3), on the loop once a second: a request of BlockFetch, the range's ChainSync or
     * LeiosFetch unanswered for {@code stallMillis}, counting neither listener-callback time nor a parked
     * {@code MsgAwaitReply}, replaces the connection privately. Off during D4c, today's path.
     */
    private void watchStalls() {
        if (lifecycle.isRetired())
            return;
        try {
            RangeLink link = lifecycle.current();
            if (link != null && link.accepted && !onTodaysPath() && !queue.inCallback()) {
                long now = System.nanoTime();
                String stalled = stalled(link.blockFetch.clock, now) ? "BlockFetch"
                        : stalled(link.chainSyncClock, now) ? "ChainSync"
                        : stalled(link.leiosFetch.getStallClock(), now) ? "LeiosFetch" : null;
                if (stalled != null) {
                    log.warn("Connection {}: no {} progress for {} ms: replaced", link.generation, stalled,
                            TimeUnit.NANOSECONDS.toMillis(stallNanos));
                    lifecycle.replacePrivately(); //the watchdog's own replacement is private (D3)
                }
            }
        } finally {
            if (waiting != null && log.isDebugEnabled() && ++watches % 10 == 0)
                log.debug("LeiosFetch {}", waiting.pipeline(depth()));
            lifecycle.schedule(this::watchStalls, WATCH_MILLIS);
        }
    }

    private boolean stalled(StallClock clock, long now) {
        if (clock == null || !clock.isArmed())
            return false;
        long since = Math.max(clock.lastProgressNanos(), queue.lastCallbackEndNanos());
        return now - since >= stallNanos;
    }

    /** D4c delivers as today's path: the watchdog is off for it. */
    private boolean onTodaysPath() {
        if (queue.isDirect())
            return true;
        WindowedRange range = slot.get().range();
        WindowedRange.State state = range != null ? range.state() : null;
        return state == WindowedRange.State.D4C || state == WindowedRange.State.D4C_ENTRY;
    }

    /**
     * Starts a range on the start's loop, or fails fast: when the start is retired, or a range is still in progress.
     * While the range's last callback ({@code batchDone} or {@code noBlockFound}) is queued or running, a fetch from
     * inside that callback starts the next range at once (it wins); one from another thread is held, and starts
     * when the callback returns, unless the callback fetched first. A second such fetch is refused.
     */
    @Override
    public void fetch(Point from, Point to) {
        boolean displacedAHeldFetch;
        synchronized (admission) { //against endingForGood: admitted before the start ends for good, or refused
            displacedAHeldFetch = admit(from, to);
        }
        if (displacedAHeldFetch) //logged outside the lock: an appender never runs under it
            log.warn("A fetch made while the last range ended is dropped: the listener fetched first");
    }

    /** @return true if this fetch displaced one held behind the running terminal */
    private boolean admit(Point from, Point to) {
        if (lifecycle.isRetired() || lifecycle.isEnding()) //ending: no connection will come for a new range
            throw new IllegalStateException("fetch() should be called after start()");
        WindowedRange next = new WindowedRange(from, to, settings,
                new RangePublisher(delivery, this::stopped, this::listenerFailed), this);
        while (true) {
            Slot now = slot.get();
            boolean own = now.phase() == Phase.FINISHING && queue.inTerminalCallbackOf(now.range());
            if (now.phase() == Phase.IDLE || own) {
                if (slot.compareAndSet(now, new Slot(Phase.ACTIVE, next, null))) { //admitted: nothing throws now
                    afterInstall.run();
                    begin(next);
                    return now.held() != null;
                }
            } else if (now.phase() == Phase.FINISHING && now.held() == null) {
                if (slot.compareAndSet(now, new Slot(Phase.FINISHING, now.range(), next))) {
                    afterInstall.run();
                    return false; //started by terminalDelivered
                }
            } else {
                throw new IllegalStateException("A range is in progress");
            }
        }
    }

    /**
     * Starts an admitted range on the loop. If the loop is already shut down, the start was stopped, and the stop ends
     * this range as any other: the admitted fetch still returns normally. Any other refusal (a full task queue on a
     * live loop) is surfaced: a live start never returns success for a range that will not run.
     */
    private void begin(WindowedRange next) {
        if (lifecycle.execute(() -> drive(next)))
            return;
        slot.compareAndSet(slot.get(), Slot.IDLE);
        if (!lifecycle.isLoopShutDown())
            throw new IllegalStateException("The start's loop refused the range");
    }

    /** On the loop: start {@code next} now if a connection is up; else the next accepted handshake starts it. */
    private void drive(WindowedRange next) {
        RangeLink link = lifecycle.current();
        if (link != null && link.accepted && active() == next)
            next.connected(link);
    }

    /** After {@code ended}'s last callback returned: the range is over, or a held fetch starts. */
    private void terminalDelivered(Object ended) {
        while (true) {
            Slot now = slot.get();
            if (now.phase() != Phase.FINISHING || now.range() != ended)
                return; //the callback fetched the next range itself, or this is an earlier range's
            Slot after = now.held() != null ? new Slot(Phase.ACTIVE, now.held(), null) : Slot.IDLE;
            if (slot.compareAndSet(now, after)) {
                if (now.held() != null && !lifecycle.execute(() -> drive(now.held())))
                    slot.compareAndSet(after, Slot.IDLE);
                return;
            }
        }
    }

    /** Retires the start at once; its connection closes on the start's loop (D1, I-Stop). Never waits. */
    @Override
    public void shutdown() {
        retireAtOnce();
    }

    /**
     * As {@link #shutdown()}: retirement is a flag and a posted close, so every stop() publishes it now; the waiting
     * blocks' side attempts are cancelled before it returns ({@link #retiring()}).
     */
    @Override
    public void retireAtOnce() {
        lifecycle.retire();
    }

    /** The deepest LeiosFetch pipeline of the current connection (D3). */
    private int depth() {
        RangeLink link = lifecycle.current();
        return link != null ? link.leiosFetch.getMaxDepthReached() : 0;
    }

    /** True until the start is retired: also while a connection is being replaced (C11). */
    @Override
    public boolean isRunning() {
        return lifecycle.isRunning();
    }

    @Override
    public PeerAddress mainPeer() {
        RangeLink link = lifecycle.current();
        return peer.current(link != null ? link.blockfetch : null);
    }

    @Override
    public AcceptVersion getAcceptedVersion() {
        return acceptedVersion;
    }

    @Override
    public void sendKeepAliveMessage(int cookie) {
        RangeLink link = lifecycle.current();
        if (link != null)
            link.sendKeepAlive(cookie);
    }

    @Override
    public int getLastKeepAliveResponseCookie() {
        return lastKeepAliveResponseCookie;
    }

    @Override
    public long getLastKeepAliveResponseTime() {
        return lastKeepAliveResponseTime;
    }

    /** The ranges of this start that went to today's path, D4c (a metric: a sync that falls back often shows). */
    long d4cRanges() {
        return d4cRanges.get();
    }

    StartConnection lifecycle() {
        return lifecycle;
    }

    // ---- StartConnection.Owner (on the loop) ----

    @Override
    public RangeLink newLink(int generation) {
        RangeLink link = new RangeLink(generation, versionTable, settings.leiosFetchMaxInFlight(),
                settings.leiosFetchMaxInFlightBytes());
        link.handshake.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
                // A reply already on the loop can arrive between retirement and the posted close.
                if (lifecycle.isRetired() || lifecycle.current() != link)
                    return;
                acceptedVersion = link.handshake.getProtocolVersion();
                link.keepAlive.sendKeepAlive(1234); //as BlockFetcher does
                lifecycle.handshakeEnded(link, true);
            }

            @Override
            public void handshakeError(Reason reason) {
                lifecycle.handshakeEnded(link, false);
            }
        });
        link.keepAlive.addListener(response -> {
            lastKeepAliveResponseCookie = response.getCookie();
            lastKeepAliveResponseTime = System.currentTimeMillis();
        });
        link.chainSync.addListener(new HeaderEvents(link));
        return link;
    }

    @Override
    public void linkUp(RangeLink link) {
        if (waiting != null) {
            waiting.connected();
            if (waiting.frontPending()) { //D2: the new connection first finishes the front's EB, then step 1 runs
                waiting.whenFrontDecided(() -> {
                    WindowedRange current = active();
                    if (current != null && link == lifecycle.current() && link.accepted)
                        current.connected(link);
                });
                return;
            }
        }
        WindowedRange current = active();
        if (current != null)
            current.connected(link);
    }

    /** Front isolation (D3) follows what was outstanding, whoever closed the connection. */
    @Override
    public void linkLost(RangeLink link) {
        if (waiting != null)
            waiting.lost(leiosFetchOutstanding(link));
        WindowedRange current = active();
        if (current != null)
            current.connectionLost();
    }

    /**
     * V6: the peer's close with LeiosFetch outstanding is private (D3); a close of this side's own making (a LeiosFetch
     * abort, a failed write: its cause is on the channel) is not. A range in D4c carries no LeiosFetch.
     */
    @Override
    public boolean closeIsPrivate(RangeLink link) {
        return leiosFetchOutstanding(link) && !link.leiosFetch.closedLocally();
    }

    private boolean leiosFetchOutstanding(RangeLink link) {
        return waiting != null && link.leiosFetch.getInFlightCount() > 0;
    }

    /** The connection policy gave up: the waiting blocks get their outcomes queued first (their deadlines run here). */
    @Override
    public void ending(Runnable end) {
        if (waiting != null)
            waiting.policyGaveUp(end);
        else
            end.run();
    }

    /** Published under the admission lock: a fetch() is admitted before it, or refused after it (no rollback). */
    @Override
    public void endingForGood(Runnable publish) {
        synchronized (admission) {
            publish.run();
        }
    }

    /** S4: side attempts are cancelled by stop() itself, before anything is posted. */
    @Override
    public void retiring() {
        if (waiting != null)
            waiting.cancel();
    }

    /** Every exit path ends here once: a stop, a replacement, a halt, the policy giving up, an interrupt. */
    @Override
    public void retired() {
        if (waiting != null)
            waiting.retire();
    }

    @Override
    public void disconnected(StartConnection.Disconnect kind) {
        //a close passes retirement (I-Stop); one reported while start() runs on its caller is delivered at once
        queue.disconnect(kind == StartConnection.Disconnect.CLOSE, Thread.currentThread() == startingThread);
    }

    // ---- WindowedRange.Connection ----

    @Override
    public void finishing(WindowedRange ended) {
        if (waiting != null && log.isDebugEnabled())
            log.debug("Range {} done: LeiosFetch {}", ended, waiting.pipeline(depth()));
        Slot now = slot.get();
        if (now.phase() == Phase.ACTIVE && now.range() == ended)
            slot.compareAndSet(now, new Slot(Phase.FINISHING, ended, null));
    }

    @Override
    public DeliveryQueue.Grant reserve(long bytes, WindowedRange waiting) {
        return queue.reserve(bytes, waiting, () -> lifecycle.execute(() -> {
            if (active() == waiting)
                waiting.roomAgain();
        }));
    }

    @Override
    public void release(long bytes) {
        queue.release(bytes);
    }

    @Override
    public DeliveryQueue.Grant reserveAnchor(long bytes) {
        return queue.reserveAnchor(bytes);
    }

    @Override
    public DeliveryQueue.Grant reserveFixed(long bytes) {
        return queue.reserveFixed(bytes);
    }

    @Override
    public void releaseFixed(long bytes) {
        queue.releaseFixed(bytes);
    }

    @Override
    public void whenDrained(WindowedRange waiting, int generation) {
        queue.whenDrained(() -> lifecycle.execute(() -> {
            if (active() == waiting)
                waiting.drainedForD4c(generation);
        }));
    }

    @Override
    public DeliveryQueue.Grant deliverDirectlyIfDrained() {
        beforeDirectGrant.run();
        return queue.deliverDirectlyIfDrained();
    }

    @Override
    public void deliverThroughQueue() {
        queue.deliverThroughQueue();
        if (waiting != null) {
            waiting.sideConnectionOnly(false);
            RangeLink link = lifecycle.current();
            if (link != null)
                link.leiosFetch.resetMaxDepthReached(); //the depth is logged per range (D3)
        }
    }

    @Override
    public boolean send(WindowedRange.Request what, Runnable write) {
        RangeLink link = lifecycle.current();
        if (link != null && what.chainSync())
            link.chainSyncClock.requestWritten(System.nanoTime()); //D3: armed until its reply
        return lifecycle.submit(writeHook.apply(what, write));
    }

    @Override
    public EbAnnouncementCache announcements() {
        return waiting != null ? waiting.cache() : null;
    }

    @Override
    public boolean isCurrent(RangeLink link) {
        return link == lifecycle.current() && link.accepted;
    }

    @Override
    public void replaceForD4c() {
        d4cRanges.incrementAndGet();
        if (waiting != null)
            waiting.sideConnectionOnly(true); //D4c entry: a retained front completes over the side connection
        lifecycle.replacePrivately();
    }

    /** True once the start is retired or halted: nothing more is requested or published. */
    private boolean stopped() {
        return lifecycle.isRetired() || halted.getAsBoolean();
    }

    /**
     * A marker callback threw (D1): it goes to the connection's channel error handling, as today's
     * {@code Agent.receiveResponse} lets it, never to a block's {@code onParsingError}.
     */
    private void listenerFailed(Throwable e) {
        if (!(e instanceof Exception)) {
            retireAtOnce();
            log.error("Stopping range after a fatal listener failure", e);
            return;
        }
        RangeLink link = lifecycle.current();
        if (link != null && link.isRegistered())
            link.fireExceptionCaught(e);
        else
            log.warn("A listener callback failed", e);
    }

    /** The range to drive, or null: none, or the start is stopped (then the range is frozen here). */
    private WindowedRange active() {
        WindowedRange current = slot.get().range();
        if (current != null && stopped()) {
            current.stop();
            return null;
        }
        return current;
    }

    /** One link's ChainSync replies, acted on only while that link is current. */
    private final class HeaderEvents implements RangeChainSyncListener {
        private final RangeLink link;

        HeaderEvents(RangeLink link) {
            this.link = link;
        }

        private WindowedRange target() {
            link.chainSyncClock.bytesReceived(System.nanoTime());
            if (link.chainSync.isIdle())
                link.chainSyncClock.disarm();
            return link == lifecycle.current() ? active() : null;
        }

        @Override
        public void intersectFound(Point point, Tip tip) {
            WindowedRange current = target();
            if (current != null)
                current.intersectFound(point);
        }

        @Override
        public void intersectNotFound(Tip tip) {
            WindowedRange current = target();
            if (current != null)
                current.intersectNotFound();
        }

        @Override
        public void rollForward(RollForward rollForward) {
            WindowedRange current = target();
            if (current != null)
                current.rollForward(rollForward);
        }

        @Override
        public void rollBackward(Point point, Tip tip) {
            WindowedRange current = target();
            if (current != null)
                current.rollBackward(point);
        }

        @Override
        public void awaitReply() {
            link.chainSyncClock.disarm(); //parked, not stalled (D3)
            WindowedRange current = target();
            if (current != null)
                current.awaitReply();
        }

        @Override
        public void unreadableReply() {
            WindowedRange current = target();
            if (current != null)
                current.unreadableReply();
        }
    }

    /**
     * Where a range's callbacks go (ADR 0018 D2): into the start's queue, each with the facts the listener interface
     * has no room for as arguments (a block's bytes, the range a terminal ends). A certifying block waits there for
     * its EB. On D4c's direct path, blocks go through today's chain ({@code CompleteBlockAssembler}), which completes
     * them synchronously, and the queue delivers them at once.
     */
    private final class Deliveries implements RangeDelivery {
        private final RangeDelivery today;
        /** Announcements are indexed on read (ADR 0017 D4); null without inline EB transactions. */
        private final EbAnnouncementCache cache;

        Deliveries(RangeDelivery today, EbAnnouncementCache cache) {
            this.today = today;
            this.cache = cache;
        }

        @Override
        public void batchStarted() {
            queue.batchStarted();
        }

        @Override
        public void block(RangeBlock block) {
            if (queue.isDirect()) {
                today.block(block);
                return;
            }
            if (block.byronBlock() != null) {
                queue.byronBlock(block.byronBlock(), block.bytes());
                return;
            }
            if (block.byronEbBlock() != null) {
                queue.byronEbBlock(block.byronEbBlock(), block.bytes());
                return;
            }
            Block b = block.block();
            List<com.bloxbean.cardano.yaci.helper.model.Transaction> transactions = TransactionListBuilder.build(b);
            if (waiting != null && Boolean.TRUE.equals(b.getHeader().getHeaderBody().getLeiosCertInBody())) {
                waiting.read(b.getEra(), b, transactions, block.bytes());
                return;
            }
            if (cache != null) {
                var header = b.getHeader().getHeaderBody();
                cache.put(header.getBlockHash(), header.getSlot(), header.getEbAnnouncement());
            }
            queue.block(b.getEra(), b, transactions, block.bytes());
        }

        @Override
        public void parsingError(BlockParseRuntimeException e) {
            queue.onParsingError(e);
        }

        @Override
        public void blockFailed(BlockParseRuntimeException e) {
            queue.admittedBlockFailed(e);
        }

        @Override
        public void batchDone(Object range) {
            queue.batchDone(range);
        }

        @Override
        public void noBlockFound(Object range, Point from, Point to) {
            queue.noBlockFound(range, from, to);
        }

        @Override
        public void disconnected() {
            queue.disconnect(true, false);
        }
    }

    /** The current connection's LeiosFetch, for {@link WaitingBlocks} (D3). */
    private final class MainLeiosFetch implements WaitingBlocks.MainConnection {
        @Override
        public WaitingBlocks.Main state() {
            RangeLink link = lifecycle.current();
            if (link == null || !link.accepted || lifecycle.isRetired())
                return WaitingBlocks.Main.NO_CONNECTION;
            if (LeiosFetchEndorserBlocks.versionProblem(link.handshake.getProtocolVersion()) != null)
                return WaitingBlocks.Main.NO_LEIOS_FETCH;
            return link.leiosFetch.isReady() ? WaitingBlocks.Main.READY : WaitingBlocks.Main.NO_CONNECTION;
        }

        @Override
        public String noLeiosFetch() {
            RangeLink link = lifecycle.current();
            return link != null ? String.valueOf(LeiosFetchEndorserBlocks.versionProblem(
                    link.handshake.getProtocolVersion())) : "no connection";
        }

        @Override
        public java.util.concurrent.CompletableFuture<LeiosFetchEndorserBlocks.Resolved> fetch(
                Block certifying, EbAnnouncementCache.Announced parent, LeiosFetchEndorserBlocks.Credit ebCredit,
                LeiosFetchEndorserBlocks.Credits txsCredits, boolean oneAtATime, BooleanSupplier mayWrite) {
            RangeLink link = lifecycle.current();
            return LeiosFetchEndorserBlocks.fetch(link.leiosFetch, certifying, parent, ebCredit, txsCredits,
                    oneAtATime, () -> mayWrite.getAsBoolean() && !lifecycle.isRetired() && link == lifecycle.current(),
                    task -> {
                        if (!lifecycle.execute(task))
                            task.run();
                    });
        }
    }
}
