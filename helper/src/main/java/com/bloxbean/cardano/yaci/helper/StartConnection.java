package com.bloxbean.cardano.yaci.helper;

import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.ScheduledFuture;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * The connection lifecycle of one windowed start (ADR 0018 D1, D3, D4c), on the start's own pinned event loop: one
 * single thread, created with the start and shut down when it retires. Every connection of the start registers on it,
 * and every lifecycle step runs on it: opening a link, the connect and handshake outcomes, a close, the reconnect, the
 * private replacement and its promotion, retirement. So does every listener callback (C1). Nothing here is locked.
 * <ul>
 *   <li><b>Links.</b> One {@link RangeLink} at a time is current; a link's events count only while it is current.</li>
 *   <li><b>Connecting.</b> The address is resolved off the loop; the connect and the handshake are asynchronous on it.
 *       A failed connect, a refused handshake, or none within the handshake timeout closes the link, and a new one
 *       is tried after the delay. After the close of an accepted link a new one is tried at once.</li>
 *   <li><b>onDisconnect</b> is reported as today: when a connection is made (as {@code Session} reports it) and when
 *       it closes, except during a private replacement.</li>
 *   <li><b>Private replacement</b> (D4c entry): the current link is closed; nothing is reported until a handshake
 *       is accepted. If none is within the promotion delay, one {@code onDisconnect} is reported then, ahead of
 *       anything the replacement delivers, and the replacement goes on.</li>
 *   <li><b>Retirement.</b> {@link #retire()} only sets the flag and posts the rest: no lock, no wait. On the loop the
 *       current link is closed (a connect or handshake in progress is cancelled with it), its close is reported
 *       (I-Stop), and the loop shuts down.</li>
 * </ul>
 */
@Slf4j
final class StartConnection {
    /** The lifecycle's delays. */
    record Timings(long reconnectDelayMillis, long promotionMillis, long handshakeTimeoutMillis) {
        static final Timings DEFAULT = new Timings(8_000, 15_000, 30_000);
    }

    /** What the start's client does for its lifecycle. Every call is on the start's loop. */
    interface Owner {
        /** A new link, its listeners wired; it is not connected yet. */
        RangeLink newLink(int generation);

        /** The current link's handshake was accepted: the range may use it. */
        void linkUp(RangeLink link);

        /** The current link, accepted before, closed. */
        void linkLost(RangeLink link);

        /** A genuine disconnect, for the listener ({@code onDisconnect}). */
        void disconnected();
    }

    /** Resolves addresses: blocking DNS never runs on a start's loop. */
    private static final ExecutorService RESOLVER = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "yaci-range-resolve");
        thread.setDaemon(true);
        return thread;
    });

    private final String host;
    private final int port;
    private final Owner owner;
    private final Timings timings;
    private final EventLoopGroup group = new NioEventLoopGroup(1, new DefaultThreadFactory("yaci-range-start"));
    private final EventLoop loop = group.next();
    private final CompletableFuture<Void> firstAttemptDone = new CompletableFuture<>();
    private volatile boolean retired;
    /** The current link; read by other threads (keep-alive, peer address), changed on the loop only. */
    private volatile RangeLink current;
    private int generation;
    /** The private replacement in progress, if any: its promotion acts only on this token. */
    private Object replacement;
    private ScheduledFuture<?> promotion;

    StartConnection(String host, int port, Owner owner, Timings timings) {
        this.host = host;
        this.port = port;
        this.owner = owner;
        this.timings = timings;
    }

    /** Connects the first link and returns once its handshake was accepted, or the start retired (today's start). */
    void start() {
        if (!execute(this::connectAttempt))
            return;
        try {
            firstAttemptDone.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }

    boolean isRunning() {
        return !retired;
    }

    boolean isRetired() {
        return retired;
    }

    /** True on the start's loop. */
    boolean inLoop() {
        return loop.inEventLoop();
    }

    /** Runs {@code task} on the start's loop; false if the loop has shut down. */
    boolean execute(Runnable task) {
        try {
            loop.execute(task);
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    /** The current link, or null between links. */
    RangeLink current() {
        return current;
    }

    /** True once the start's loop has terminated (tests). */
    boolean isTerminated() {
        return group.isTerminated();
    }

    /** Retires the start (D1 stop): sets the flag and posts the rest to the loop; never locks, never waits. */
    void retire() {
        if (retired)
            return;
        retired = true;
        firstAttemptDone.complete(null);
        if (!execute(this::retireOnLoop))
            shutdownLoop();
    }

    private void retireOnLoop() {
        cancelPromotion();
        replacement = null;
        RangeLink link = current;
        if (link != null && link.channel() != null) {
            //the link's own close listener, added first, reports the close before the loop goes
            link.channel().closeFuture().addListener(closed -> shutdownLoop());
            link.close();
        } else {
            shutdownLoop();
        }
    }

    private void shutdownLoop() {
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
    }

    /**
     * D4c entry (ADR 0018 D4c, fixed order): close the current link privately; the reconnect opens the fresh one,
     * whose accepted handshake is reported through {@link Owner#linkUp}. Without an accepted link a reconnect is
     * already under way, and it serves.
     */
    void replacePrivately() {
        RangeLink link = current;
        if (retired || link == null || !link.accepted)
            return;
        Object token = new Object();
        replacement = token;
        promotion = loop.schedule(() -> promote(token), timings.promotionMillis(), TimeUnit.MILLISECONDS);
        link.close();
    }

    /** A link's handshake ended: accepted, or refused. */
    void handshakeEnded(RangeLink link, boolean accepted) {
        if (link != current || retired)
            return; //a retired start closes its link itself
        if (!accepted) {
            log.warn("Connection attempt {}: the handshake was refused", link.generation);
            link.close(); //closed() retries after the delay
            return;
        }
        //the outcome is recorded before any range or application code runs (linkUp)
        link.handshakeAccepted();
        cancelPromotion();
        replacement = null;
        firstAttemptDone.complete(null);
        owner.linkUp(link);
    }

    private void connectAttempt() {
        if (retired)
            return;
        int attempt = ++generation;
        CompletableFuture.supplyAsync(() -> new InetSocketAddress(host, port), RESOLVER)
                .whenComplete((address, error) -> execute(() -> connect(attempt, address, error)));
    }

    private void connect(int attempt, InetSocketAddress address, Throwable error) {
        if (retired || attempt != generation)
            return;
        if (error != null) {
            log.warn("Connection attempt {}: no address for {}:{}: {}", attempt, host, port, error.toString());
            scheduleAttempt(timings.reconnectDelayMillis());
            return;
        }
        RangeLink link = owner.newLink(attempt);
        current = link;
        link.connect(loop, address).addListener(connected -> {
            if (!connected.isSuccess() || link != current || retired) {
                if (!connected.isSuccess())
                    log.warn("Connection attempt {} failed: {}", attempt, connected.cause() != null
                            ? connected.cause().toString() : "cancelled");
                link.close();
                return;
            }
            loop.schedule(() -> {
                if (link == current && !link.accepted) {
                    log.warn("Connection attempt {}: no handshake within {} ms", attempt,
                            timings.handshakeTimeoutMillis());
                    link.close();
                }
            }, timings.handshakeTimeoutMillis(), TimeUnit.MILLISECONDS);
            try {
                report(); //a connection was made: Session reports it so today, before the handshake
            } finally {
                link.startHandshake();
            }
        });
        link.channel().closeFuture().addListener(closed -> closed(link));
    }

    /** A link's channel closed: a failed connect, a refused or silent handshake, a close, or retirement. */
    private void closed(RangeLink link) {
        if (link != current)
            return;
        current = null;
        boolean wasAccepted = link.accepted;
        link.accepted = false;
        try {
            if (wasAccepted)
                owner.linkLost(link);
            if (link.connected)
                report(); //genuine, as today; also a retired start's close (I-Stop)
        } finally { //a listener's exception reaches the channel's listener notifier; the start goes on
            if (!retired)
                scheduleAttempt(wasAccepted ? 0 : timings.reconnectDelayMillis());
        }
    }

    private void scheduleAttempt(long delayMillis) {
        if (delayMillis <= 0)
            loop.execute(this::connectAttempt);
        else
            loop.schedule(this::connectAttempt, delayMillis, TimeUnit.MILLISECONDS);
    }

    /** {@code onDisconnect} for the listener, unless a private replacement is in progress. */
    private void report() {
        if (replacement == null)
            owner.disconnected();
    }

    /** The private replacement took too long: it is a genuine disconnect from now on (D3). */
    private void promote(Object token) {
        if (replacement != token || retired)
            return;
        replacement = null;
        log.warn("The private replacement of a range connection did not complete within {} ms",
                timings.promotionMillis());
        owner.disconnected();
    }

    private void cancelPromotion() {
        if (promotion != null)
            promotion.cancel(false);
        promotion = null;
    }
}
