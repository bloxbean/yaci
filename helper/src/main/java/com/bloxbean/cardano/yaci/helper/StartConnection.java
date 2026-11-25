package com.bloxbean.cardano.yaci.helper;

import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * The connection lifecycle of one windowed start (ADR 0018 D1, D3, D4c): the one owner of its current link, its
 * reconnects, its private replacement and its retirement. Phase 3's pinned loop takes over this seam.
 * <ul>
 *   <li><b>Links.</b> One {@link RangeLink} at a time is current. A link's events are acted on only while it is
 *       current, so a late close of a retired connection never touches the fresh one.</li>
 *   <li><b>Connecting.</b> {@link #start} connects on the caller's thread, retrying until a handshake is accepted,
 *       as today's start. After a close the same loop runs on a thread of its own, never an event loop. A refused or
 *       failed handshake is a failed attempt: it is retried after the delay.</li>
 *   <li><b>Private replacement</b> (D4c entry). {@link #replacePrivately} closes the current link; the close and the
 *       next link's start report no {@code onDisconnect}, until a handshake is accepted. If none is accepted within
 *       the promotion delay, the replacement becomes genuine: one {@code onDisconnect} is delivered, and the loop keeps
 *       trying.</li>
 *   <li><b>Retirement.</b> {@link #retire} takes no lock and never waits: the start is retired when it returns
 *       ({@link #isRunning()} is false), and the link is shut down on another thread. A link opened after that is shut
 *       down again (I-Stop).</li>
 * </ul>
 * Every decision is taken under the start's lock; listener callbacks ({@link Owner#disconnected()}) are made after
 * releasing it.
 */
@Slf4j
final class StartConnection {
    static final long RECONNECT_DELAY_MILLIS = 8_000;
    static final long PROMOTION_MILLIS = 15_000;
    /** Timing only: a promotion's callback runs on {@link #CALLBACKS}. */
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "yaci-range-timer");
        thread.setDaemon(true);
        return thread;
    });
    private static final ExecutorService CALLBACKS = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "yaci-range-callback");
        thread.setDaemon(true);
        return thread;
    });

    /** What the start's client does for its lifecycle. */
    interface Owner {
        /** A new link, its listeners wired; it is not connected yet. */
        RangeLink newLink(int generation);

        /** The current link's handshake was accepted. Under the lock. */
        void linkUp(RangeLink link);

        /** The current link closed. Under the lock. */
        void linkLost(RangeLink link);

        /** A genuine disconnect, for the listener ({@code onDisconnect}). Never under the lock. */
        void disconnected();
    }

    private final Object lock;
    private final Owner owner;
    private final long reconnectDelayMillis;
    private final long promotionMillis;
    private final CountDownLatch retirement = new CountDownLatch(1);
    private volatile RangeLink current;
    private volatile boolean retired;
    private int generation;
    /** A private replacement is in progress: its disconnects are not reported. Guarded by the lock. */
    private boolean replacing;
    private ScheduledFuture<?> promotion;

    StartConnection(Object lock, Owner owner, long reconnectDelayMillis, long promotionMillis) {
        this.lock = lock;
        this.owner = owner;
        this.reconnectDelayMillis = reconnectDelayMillis;
        this.promotionMillis = promotionMillis;
    }

    /** Connects the first link, on the caller's thread, as today's start: it returns once a handshake is accepted. */
    void start() {
        connectLoop();
    }

    boolean isRunning() {
        return !retired;
    }

    boolean isRetired() {
        return retired;
    }

    /** The current link, or null between links. */
    RangeLink current() {
        return current;
    }

    /** Retires the start at once (D1 stop): no lock, no wait; the link is shut down on another thread. */
    void retire() {
        retired = true;
        retirement.countDown();
        ScheduledFuture<?> pending = promotion;
        if (pending != null)
            pending.cancel(false);
        RangeLink link = current;
        if (link != null)
            link.shutdownAsync();
    }

    /**
     * D4c entry (ADR 0018 D4c, fixed order): close the current link privately; the reconnect opens the fresh one,
     * whose accepted handshake is reported through {@link Owner#linkUp}. Without a connected link a reconnect is
     * already under way, and it serves. Called under the lock.
     */
    void replacePrivately() {
        RangeLink link = current;
        if (retired || link == null || !link.accepted)
            return;
        replacing = true;
        promotion = TIMER.schedule(() -> CALLBACKS.execute(this::promote), promotionMillis, TimeUnit.MILLISECONDS);
        link.close();
    }

    /** A link's handshake was accepted (its event loop). */
    void handshakeAccepted(RangeLink link) {
        synchronized (lock) {
            if (link != current || retired)
                return;
            link.accepted = true;
            replacing = false;
            if (promotion != null)
                promotion.cancel(false);
            owner.linkUp(link);
        }
    }

    /** A link's BlockFetch agent reported {@code onDisconnect}: its connection's start, or its close. */
    void disconnected(RangeLink link) {
        boolean report;
        boolean closed;
        synchronized (lock) {
            if (link != current)
                return; //a link already replaced: nothing of it reaches the start
            report = !replacing;
            closed = link.accepted;
            if (closed) {
                link.accepted = false;
                current = null;
                owner.linkLost(link);
            }
        }
        if (report)
            owner.disconnected(); //genuine, as today: also for a retired start's close (I-Stop)
        if (closed) {
            link.shutdownAsync();
            if (!retired)
                startThread(this::connectLoop, "yaci-range-connect");
        }
    }

    /** Opens links until one's handshake is accepted, or the start is retired. */
    private void connectLoop() {
        while (true) {
            RangeLink link;
            synchronized (lock) {
                if (retired)
                    return;
                link = owner.newLink(++generation);
                current = link;
            }
            boolean up;
            try {
                up = link.connect();
            } catch (RuntimeException e) {
                log.warn("Connection attempt {} failed: {}", link.generation, e.toString());
                up = false;
            }
            if (retired) {
                link.shutdownAsync(); //opened after the retirement: it must not survive it
                return;
            }
            if (up)
                return; //accepted: its events drive the start from here
            log.warn("Connection attempt {}: no accepted handshake; retrying in {} ms", link.generation,
                    reconnectDelayMillis);
            link.shutdownAsync();
            synchronized (lock) {
                if (current == link)
                    current = null;
            }
            try {
                if (retirement.await(reconnectDelayMillis, TimeUnit.MILLISECONDS))
                    return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** The private replacement took too long: it is a genuine disconnect from now on (D3). */
    private void promote() {
        synchronized (lock) {
            if (!replacing || retired)
                return;
            replacing = false;
        }
        log.warn("The private replacement of a range connection did not complete within {} ms", promotionMillis);
        owner.disconnected();
    }

    private static void startThread(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }
}
