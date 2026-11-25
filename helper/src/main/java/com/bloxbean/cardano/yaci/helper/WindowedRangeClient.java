package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.network.ConnectionPolicy;
import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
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
import lombok.extern.slf4j.Slf4j;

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
final class WindowedRangeClient implements RangeClient, StartConnection.Owner, WindowedRange.Connection {
    private final VersionTable versionTable;
    private final RangeSettings settings;
    private final RangeDelivery delivery;
    private final BooleanSupplier halted;
    private final StartConnection lifecycle;
    private final PeerAddress.Tracker peer;
    private final AtomicReference<WindowedRange> range = new AtomicReference<>();
    /** A fetch from another thread while the range's last callback runs: started when that callback returns. */
    private final AtomicReference<WindowedRange> pending = new AtomicReference<>();
    private final AtomicLong d4cRanges = new AtomicLong();
    private volatile AcceptVersion acceptedVersion;
    private volatile int lastKeepAliveResponseCookie;
    private volatile long lastKeepAliveResponseTime;

    /**
     * @param listener the start's listener chain, as {@code BlockfetchAgent} would call it
     * @param halted   true once that chain halted the start (a Leios halt): no more requests from then on
     */
    WindowedRangeClient(String host, int port, long protocolMagic, RangeSettings settings, NodeClientConfig config,
                        BlockfetchAgentListener listener, BooleanSupplier halted) {
        this(host, port, protocolMagic, settings, config, listener, halted, StartConnection.Timings.DEFAULT);
    }

    WindowedRangeClient(String host, int port, long protocolMagic, RangeSettings settings, NodeClientConfig config,
                        BlockfetchAgentListener listener, BooleanSupplier halted, StartConnection.Timings timings) {
        this.versionTable = N2NVersionTableConstant.v4AndAbove(protocolMagic);
        this.settings = settings;
        this.delivery = RangeDelivery.synchronous(listener);
        this.halted = halted;
        this.peer = new PeerAddress.Tracker(host, port);
        this.lifecycle = new StartConnection(new ConnectionPolicy(host, port, config), this, timings);
    }

    // ---- RangeClient ----

    @Override
    public void start(Consumer<Block> receiver) {
        if (receiver != null)
            throw new IllegalArgumentException("A windowed range publishes to its listener only");
        lifecycle.start();
    }

    /**
     * Starts a range on the start's loop. Fails fast if the start is retired, or a range is still in progress. While
     * the range's last callback ({@code batchDone} or {@code noBlockFound}) runs, a fetch from inside it starts the
     * next range at once; one from another thread is held and starts when that callback returns, unless the
     * callback fetched one itself (the delivering listener's fetch wins), as today's fetch there would be served.
     */
    @Override
    public void fetch(Point from, Point to) {
        if (lifecycle.isRetired())
            throw new IllegalStateException("fetch() should be called after start()");
        WindowedRange previous = range.get();
        WindowedRange next = new WindowedRange(from, to, settings,
                new RangePublisher(delivery, this::stopped, this::markerFailed), this);
        if (previous == null || previous.isOver() || (previous.isFinishing() && lifecycle.inLoop())) {
            admit(previous, next);
        } else if (previous.isFinishing()) {
            if (!pending.compareAndSet(null, next))
                throw new IllegalStateException("A range is in progress: " + previous.state());
            if (previous.isOver() && pending.compareAndSet(next, null)) //its callback returned meanwhile
                admit(previous, next);
        } else {
            throw new IllegalStateException("A range is in progress: " + previous.state());
        }
    }

    /** Makes {@code next} the range and starts it on the loop. */
    private void admit(WindowedRange previous, WindowedRange next) {
        if (!range.compareAndSet(previous, next))
            throw new IllegalStateException("A range is in progress");
        if (!lifecycle.execute(() -> drive(next))) {
            range.compareAndSet(next, previous);
            throw new IllegalStateException("fetch() should be called after start()");
        }
    }

    /** On the loop: start {@code next} now if a connection is up; else the next accepted handshake starts it. */
    private void drive(WindowedRange next) {
        RangeLink link = lifecycle.current();
        if (range.get() == next && link != null && link.accepted && active() == next)
            next.connected(link);
    }

    /** Retires the start at once; its connection closes on the start's loop (D1, I-Stop). Never waits. */
    @Override
    public void shutdown() {
        lifecycle.retire();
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
        RangeLink link = new RangeLink(generation, versionTable);
        link.handshake.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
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
        WindowedRange current = active();
        if (current != null)
            current.connected(link);
    }

    @Override
    public void linkLost(RangeLink link) {
        WindowedRange current = active();
        if (current != null)
            current.connectionLost();
    }

    @Override
    public void disconnected() {
        delivery.disconnected();
    }

    // ---- WindowedRange.Connection ----

    @Override
    public void finished(WindowedRange ended) {
        WindowedRange held = pending.getAndSet(null);
        if (held == null)
            return;
        if (range.get() == ended && !lifecycle.isRetired())
            admit(ended, held);
        else
            log.warn("A fetch made while the last range ended is dropped: the listener started another range");
    }

    @Override
    public void replaceForD4c() {
        d4cRanges.incrementAndGet();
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
    private void markerFailed(Exception e) {
        RangeLink link = lifecycle.current();
        if (link != null && link.isRegistered())
            link.fireExceptionCaught(e);
        else
            log.warn("A listener callback failed", e);
    }

    /** The range to drive, or null: none, or the start is stopped (then the range is frozen here). */
    private WindowedRange active() {
        WindowedRange current = range.get();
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
}
