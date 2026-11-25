package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.RollForward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.RangeChainSyncListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * {@link BlockRangeSync}'s client with {@link LeiosConfig#isOneConnection()} on (ADR 0018 D4, phase 2): each
 * {@code fetch(from, to)} is a {@link WindowedRange} on the start's one connection, whose lifecycle
 * {@link StartConnection} owns.
 * <ul>
 *   <li>The listener receives only what a range publishes ({@link RangeDelivery#synchronous}): blocks and markers
 *       reach {@code CompleteBlockAssembler} on the connection's event loop, as today; endorser blocks still come
 *       over its side connection. {@code onDisconnect} is reported as today, except for D4c's private replacement.
 *   </li>
 *   <li>This object's monitor serializes the range's events, and listener callbacks run under it, as on today's
 *       event loop. {@link #fetch} and {@link #shutdown} never take it: a fetch is checked on the range's own state
 *       and started on the event loop; a stop retires the start at once and closes it asynchronously (D1).</li>
 * </ul>
 */
final class WindowedRangeClient implements RangeClient, StartConnection.Owner, WindowedRange.Connection {
    private final String host;
    private final int port;
    private final VersionTable versionTable;
    private final RangeSettings settings;
    private final RangeDelivery delivery;
    private final StartConnection lifecycle;
    private final PeerAddress.Tracker peer;
    private final AtomicReference<WindowedRange> range = new AtomicReference<>();
    private final AtomicLong d4cRanges = new AtomicLong();
    private volatile AcceptVersion acceptedVersion;
    private volatile int lastKeepAliveResponseCookie;
    private volatile long lastKeepAliveResponseTime;

    /** @param listener the start's listener chain, as {@code BlockfetchAgent} would call it */
    WindowedRangeClient(String host, int port, long protocolMagic, RangeSettings settings,
                        BlockfetchAgentListener listener) {
        this(host, port, protocolMagic, settings, listener, StartConnection.RECONNECT_DELAY_MILLIS,
                StartConnection.PROMOTION_MILLIS);
    }

    WindowedRangeClient(String host, int port, long protocolMagic, RangeSettings settings,
                        BlockfetchAgentListener listener, long reconnectDelayMillis, long promotionMillis) {
        this.host = host;
        this.port = port;
        this.versionTable = N2NVersionTableConstant.v4AndAbove(protocolMagic);
        this.settings = settings;
        this.delivery = RangeDelivery.synchronous(listener);
        this.peer = new PeerAddress.Tracker(host, port);
        this.lifecycle = new StartConnection(this, this, reconnectDelayMillis, promotionMillis);
    }

    // ---- RangeClient ----

    @Override
    public void start(Consumer<Block> receiver) {
        if (receiver != null)
            throw new IllegalArgumentException("A windowed range publishes to its listener only");
        lifecycle.start();
    }

    /**
     * Starts a range. Fails fast, without waiting for a callback in progress, if the start is retired or a range is
     * still in progress (with the feature on, as {@link BlockRangeSync#fetch} documents).
     */
    @Override
    public void fetch(Point from, Point to) {
        if (lifecycle.isRetired())
            throw new IllegalStateException("fetch() should be called after start()");
        WindowedRange previous = range.get();
        if (previous != null && !previous.isFinished())
            throw new IllegalStateException("A range is in progress: " + previous.state());
        WindowedRange next = new WindowedRange(from, to, settings, new RangePublisher(delivery, lifecycle::isRetired),
                this);
        if (!range.compareAndSet(previous, next))
            throw new IllegalStateException("A range is in progress");
        RangeLink link = lifecycle.current();
        if (link != null && link.accepted)
            link.execute(() -> drive(link, next)); //else the next accepted handshake starts it
    }

    private void drive(RangeLink link, WindowedRange next) {
        synchronized (this) {
            if (link == lifecycle.current() && link.accepted && range.get() == next && !lifecycle.isRetired())
                next.connected(link);
        }
    }

    /** Retires the start at once; its connection is closed on another thread (D1, I-Stop). Never waits. */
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
        if (link != null && link.accepted)
            link.keepAlive.sendKeepAlive(cookie);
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

    // ---- StartConnection.Owner ----

    @Override
    public RangeLink newLink(int generation) {
        RangeLink link = new RangeLink(generation, host, port, versionTable, this, lifecycle::disconnected);
        link.handshake.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
                acceptedVersion = link.handshake.getProtocolVersion();
                link.keepAlive.sendKeepAlive(1234); //as BlockFetcher does
                lifecycle.handshakeAccepted(link);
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
    public void replaceForD4c() {
        d4cRanges.incrementAndGet();
        lifecycle.replacePrivately();
    }

    /** The range to drive, or null: none, or the start was retired (then the range is frozen here). Under the lock. */
    private WindowedRange active() {
        WindowedRange current = range.get();
        if (current != null && lifecycle.isRetired()) {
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
            synchronized (WindowedRangeClient.this) {
                WindowedRange current = target();
                if (current != null)
                    current.intersectFound(point);
            }
        }

        @Override
        public void intersectNotFound(Tip tip) {
            synchronized (WindowedRangeClient.this) {
                WindowedRange current = target();
                if (current != null)
                    current.intersectNotFound();
            }
        }

        @Override
        public void rollForward(RollForward rollForward) {
            synchronized (WindowedRangeClient.this) {
                WindowedRange current = target();
                if (current != null)
                    current.rollForward(rollForward);
            }
        }

        @Override
        public void rollBackward(Point point, Tip tip) {
            synchronized (WindowedRangeClient.this) {
                WindowedRange current = target();
                if (current != null)
                    current.rollBackward(point);
            }
        }

        @Override
        public void awaitReply() {
            synchronized (WindowedRangeClient.this) {
                WindowedRange current = target();
                if (current != null)
                    current.awaitReply();
            }
        }

        @Override
        public void unreadableReply() {
            synchronized (WindowedRangeClient.this) {
                WindowedRange current = target();
                if (current != null)
                    current.unreadableReply();
            }
        }
    }
}
