package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.network.ConnectionPolicy;
import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.network.NodeClientException;
import io.netty.channel.ChannelFuture;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.ScheduledFuture;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The connection lifecycle of one windowed start (ADR 0018 D1, D3, D4c), on the start's own pinned event loop: one
 * single thread, created with the start and shut down when it retires. Every connection of the start registers on it,
 * and every lifecycle step runs on it: opening a link, the connect and handshake outcomes, a close, the reconnect, the
 * private replacement and its promotion, retirement. The one exception kept from today: the notification a
 * connection reports while {@link #start} is still connecting runs on the starting thread.
 * <ul>
 *   <li><b>Connecting</b> follows {@link NodeClientConfig} as {@code Session} does ({@link ConnectionPolicy}, ADR
 *       0002): a cycle resolves its address candidates and local bind address off the loop, then tries each
 *       candidate in turn, with the local bind fallback. A failed connect, a refused handshake, or none within the
 *       handshake timeout moves on to the next candidate; after the last, the next cycle follows the retry delay while
 *       the policy allows one, else the start ends. After the close of an accepted link a new cycle starts at
 *       once. A refusal for a version the peer could not decode, which the handshake then stops offering
 *       ({@code HandshakeAgent#getDroppedVersion}), tries the same candidate again at once.</li>
 *   <li><b>onDisconnect</b> is reported as today: when a connection is made (as {@code Session} reports it) and when
 *       it closes, except during a private replacement ({@link Owner#disconnected} says which).</li>
 *   <li><b>Private replacement</b> (D4c entry): the current link is closed; nothing is reported until a handshake
 *       is accepted. If none is within the promotion delay, or the policy gives up first, one {@code onDisconnect} is
 *       reported, ahead of anything the replacement delivers.</li>
 *   <li><b>Retirement.</b> {@link #retire()} only sets the flag and posts the rest: no lock, no wait. On the loop a
 *       queued address lookup is cancelled, the current link is closed (a connect or handshake in progress with
 *       it), its close is reported (I-Stop), and the loop shuts down.</li>
 * </ul>
 */
@Slf4j
final class StartConnection {
    /** The lifecycle's own delays; the connect timeout, retry delay and retry limit come from the config. */
    record Timings(long promotionMillis, long handshakeTimeoutMillis, long stallMillis) {
        static final Timings DEFAULT = new Timings(15_000, 30_000, 15_000);

        /** With the default stall time (D3: 15 s). */
        Timings(long promotionMillis, long handshakeTimeoutMillis) {
            this(promotionMillis, handshakeTimeoutMillis, 15_000);
        }
    }

    Timings timings() {
        return timings;
    }

    /** Which {@code onDisconnect} a lifecycle step reports (ADR 0018 D1, I-Stop: only a close passes retirement). */
    enum Disconnect {
        /** A connection was made: {@code Session} reports this one today. */
        CONNECTION_MADE,
        /** A connection closed. */
        CLOSE,
        /** A private replacement turned genuine. */
        PROMOTED_LOSS
    }

    /** What the start's client does for its lifecycle. Every call is on the start's loop, except as noted. */
    interface Owner {
        /** A new link, its listeners wired; it is not connected yet. */
        RangeLink newLink(int generation);

        /** The current link's handshake was accepted: the range may use it. */
        void linkUp(RangeLink link);

        /** The current link, accepted before, closed. */
        void linkLost(RangeLink link);

        /**
         * D3 / V6: is a close of this accepted link private? Asked before the link's requests are cleared. True for a
         * remote close with LeiosFetch requests outstanding: a peer closes on a request for an EB it pruned.
         */
        default boolean closeIsPrivate(RangeLink link) {
            return false;
        }

        /**
         * The connection policy gave up: {@code end} ends the start. An owner whose queue still holds waiting blocks
         * (their deadlines run on this loop) runs it once each has its outcome queued (D2).
         */
        default void ending(Runnable end) {
            end.run();
        }

        /**
         * No connection will come (autoReconnect off, or the policy gave up): {@code publish} records it. An owner runs
         * it under its range-admission lock, so a range is either admitted before it or refused after it.
         */
        default void endingForGood(Runnable publish) {
            publish.run();
        }

        /**
         * The start is retiring: called synchronously by every retiring caller, before anything is posted; it must be
         * idempotent.
         */
        default void retiring() {
        }

        /** The start retired: called once, on the loop before it shuts down (or at once if it is already gone). */
        default void retired() {
        }

        /** A genuine disconnect, for the listener; while starting, a connection-made one is on the starting thread. */
        void disconnected(Disconnect kind);
    }

    /** One cycle's addresses, resolved off the loop: Netty must never resolve on it. */
    record Addresses(List<SocketAddress> candidates, SocketAddress local) {
    }

    /** Resolves addresses: two threads, a bounded queue; a lookup is skipped or cancelled once its start retired. */
    private static final ThreadPoolExecutor RESOLVER = new ThreadPoolExecutor(2, 2, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), task -> {
        Thread thread = new Thread(task, "yaci-range-resolve");
        thread.setDaemon(true);
        return thread;
    });

    private final ConnectionPolicy policy;
    private final Owner owner;
    private final Timings timings;
    //non-daemon, as today's NioEventLoopGroup threads: a start keeps the JVM alive until it is stopped
    private final EventLoopGroup group = new NioEventLoopGroup(1, new DefaultThreadFactory("yaci-range-start"));
    private final EventLoop loop = group.next();
    private final AtomicBoolean retired = new AtomicBoolean();
    /** Set once no connection will come (autoReconnect off, or the policy gave up): no new range is admitted. */
    private volatile boolean ending;
    /**
     * The start's first outcome: null once a handshake was accepted (or the start retired), else the failure that
     * ended it. Until it is done, a connection's start-up notification goes to the starting thread; once it is done,
     * to the loop: one transition, so a fast reconnect never hands work to a starter that has returned.
     */
    private final CompletableFuture<Throwable> started = new CompletableFuture<>();
    private final BlockingQueue<Runnable> startingThreadTasks = new LinkedBlockingQueue<>();
    /** The current link; read by other threads (keep-alive, peer address), changed on the loop only. */
    private volatile RangeLink current;
    private volatile Future<?> lookup;
    private int generation;
    /** Failed cycles since the last accepted handshake: the policy's retry count. */
    private long retriesUsed;
    /** The private replacement in progress, if any: its promotion acts only on this token. */
    private Object replacement;
    private ScheduledFuture<?> promotion;

    StartConnection(ConnectionPolicy policy, Owner owner, Timings timings) {
        this.policy = policy;
        this.owner = owner;
        this.timings = timings;
    }

    /**
     * Connects the first link, as today's start: it returns once a handshake was accepted, or the start ended. The
     * start-up notification is delivered on this thread. If the connection policy gives up, the start ends, and the
     * failure is thrown when {@code propagateStartupFailure} is set, else logged. An interrupt retires the start.
     */
    void start() {
        if (!execute(this::connectCycle))
            return;
        try {
            while (!started.isDone()) {
                Runnable task = startingThreadTasks.poll(100, TimeUnit.MILLISECONDS);
                if (task == null)
                    continue;
                try {
                    task.run();
                } catch (RuntimeException e) {
                    log.warn("The start-up onDisconnect failed", e); //the start goes on, its handshake was posted
                }
            }
        } catch (InterruptedException e) {
            log.error("Interrupted while starting: the start is retired");
            retire();
            Thread.currentThread().interrupt();
            return;
        }
        Throwable failure = started.join();
        if (failure == null)
            return;
        if (policy.config().isPropagateStartupFailure())
            throw new NodeClientException("Failed to start node client", failure);
        log.error("Could not connect", failure);
    }

    boolean isRunning() {
        return !retired.get();
    }

    boolean isRetired() {
        return retired.get();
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

    /**
     * Runs {@code task} on the start's loop after {@code millis}; nothing if the loop has shut down.
     *
     * @return cancels it (a cancelled timer keeps nothing alive)
     */
    Runnable schedule(Runnable task, long millis) {
        try {
            ScheduledFuture<?> timer = loop.schedule(task, Math.max(0, millis), TimeUnit.MILLISECONDS);
            return () -> timer.cancel(false);
        } catch (RejectedExecutionException e) {
            return () -> {
            }; //the start has ended
        }
    }

    /** The current link, or null between links. */
    RangeLink current() {
        return current;
    }

    /** True once the start's loop is shutting down or gone (its start retired). */
    boolean isLoopShutDown() {
        return group.isShuttingDown();
    }

    /** True once the start's loop has terminated (tests). */
    boolean isTerminated() {
        return group.isTerminated();
    }

    /** True once the start is ending for good: it still delivers what it has, but admits no new range. */
    boolean isEnding() {
        return ending;
    }

    /** Retires the start (D1 stop): sets the flag and posts the rest to the loop; never locks, never waits. */
    void retire() {
        owner.retiring(); //every caller, synchronously (idempotent): a second stop() never returns before it
        if (!retired.compareAndSet(false, true))
            return; //only the posted cleanup is done once
        started.complete(null);
        if (!execute(this::retireOnLoop)) {
            owner.retired();
            shutdownLoop();
        }
    }

    /**
     * Submits a request ({@code write}: an agent call that hands a message to Netty, never waits) unless the start is
     * retired: a lock-free check, so a retired range stops driving at its next request. A request being submitted
     * while {@link #retire()} runs may still reach the wire before the asynchronous close; its reply is discarded,
     * and no callback follows (I-Stop). On the loop.
     *
     * @return false if retired: nothing was submitted
     */
    boolean submit(Runnable write) {
        if (retired.get())
            return false;
        write.run();
        return true;
    }

    private void retireOnLoop() {
        owner.retired();
        cancelPromotion();
        replacement = null;
        cancelLookup();
        RangeLink link = current;
        if (link != null && link.isRegistered()) {
            //the link's own close listener, added first, reports the close before the loop goes
            link.closeFuture().addListener(closed -> shutdownLoop());
            link.close();
        } else {
            shutdownLoop();
        }
    }

    private void shutdownLoop() {
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
    }

    /**
     * The connection policy gave up: the start ends, as a {@code Session} that may not reconnect. A private
     * replacement in progress is resolved first: its one {@code onDisconnect} is reported.
     */
    private void end(Throwable failure) {
        log.error("The range connection gives up: the start ends", failure);
        owner.endingForGood(() -> ending = true);
        if (replacement != null) {
            replacement = null;
            cancelPromotion();
            owner.disconnected(Disconnect.PROMOTED_LOSS);
        }
        owner.ending(() -> {
            started.complete(failure);
            retire();
        });
    }

    /**
     * D4c entry (ADR 0018 D4c, fixed order): close the current link privately; the reconnect opens the fresh one,
     * whose accepted handshake is reported through {@link Owner#linkUp}. Without an accepted link a reconnect is
     * already under way, and it serves.
     */
    void replacePrivately() {
        RangeLink link = current;
        if (retired.get() || link == null || !link.accepted)
            return;
        Object token = new Object();
        replacement = token;
        promotion = loop.schedule(() -> promote(token), timings.promotionMillis(), TimeUnit.MILLISECONDS);
        link.close();
    }

    /** A link's handshake ended: accepted, or refused. */
    void handshakeEnded(RangeLink link, boolean accepted) {
        if (link != current || retired.get())
            return; //a retired start closes its link itself
        link.cancelHandshakeTimeout();
        if (!accepted) {
            Long dropped = link.handshake.getDroppedVersion();
            if (dropped != null)
                log.warn("Connection attempt {}: the handshake was refused, the peer could not decode V{}; "
                        + "reconnecting without it", link.generation, dropped);
            else
                log.warn("Connection attempt {}: the handshake was refused", link.generation);
            link.close(); //closed() moves on to the next candidate
            return;
        }
        //the outcome is recorded before any range or application code runs (linkUp)
        link.handshakeAccepted();
        retriesUsed = 0;
        cancelPromotion();
        replacement = null;
        started.complete(null); //from here on, connections report on the loop
        owner.linkUp(link);
    }

    // ---- connecting ----

    /** A connection cycle: resolve the addresses off the loop, then try the candidates in turn on it. */
    private void connectCycle() {
        if (retired.get())
            return;
        try {
            lookup = RESOLVER.submit(() -> {
                if (retired.get())
                    return; //retired while queued
                Addresses addresses;
                try {
                    addresses = resolve();
                } catch (RuntimeException e) {
                    execute(() -> cycleFailed(e));
                    return;
                }
                execute(() -> tryCandidate(addresses, 0, false, null));
            });
        } catch (RejectedExecutionException e) {
            cycleFailed(e);
        }
    }

    private Addresses resolve() {
        List<SocketAddress> candidates = policy.candidates();
        if (candidates == null || candidates.isEmpty())
            throw new IllegalStateException("No socket addresses available for connection");
        for (SocketAddress candidate : candidates) {
            if (candidate instanceof InetSocketAddress address && address.isUnresolved())
                throw new IllegalStateException("Unable to resolve " + address.getHostString());
        }
        SocketAddress local = policy.localBindAddress();
        if (local instanceof InetSocketAddress address && address.isUnresolved())
            throw new IllegalStateException("Unable to resolve the local bind host " + address.getHostString());
        return new Addresses(candidates, local);
    }

    private void cancelLookup() {
        Future<?> pending = lookup;
        if (pending instanceof Runnable task) {
            pending.cancel(false);
            RESOLVER.remove(task);
        }
    }

    /** Tries candidate {@code index} of the cycle (from {@code ephemeral}: without the local bind address). */
    private void tryCandidate(Addresses addresses, int index, boolean ephemeral, Throwable lastFailure) {
        if (retired.get())
            return;
        if (index >= addresses.candidates().size()) {
            cycleFailed(lastFailure);
            return;
        }
        SocketAddress remote = addresses.candidates().get(index);
        SocketAddress local = ephemeral ? null : addresses.local();
        RangeLink link = owner.newLink(++generation);
        link.placeInCycle(addresses, index);
        current = link;
        ChannelFuture connecting;
        try {
            connecting = link.connect(loop, remote, local, policy.config().getConnectionTimeoutMs());
        } catch (RuntimeException e) {
            current = null;
            tryCandidate(addresses, index + 1, false, e);
            return;
        }
        connecting.addListener(outcome -> {
            //a channel that failed to register completes elsewhere: every outcome is handled on the loop
            if (loop.inEventLoop())
                connectOutcome(link, outcome.isSuccess(), outcome.cause(), local);
            else
                execute(() -> connectOutcome(link, outcome.isSuccess(), outcome.cause(), local));
        });
    }

    private void connectOutcome(RangeLink link, boolean success, Throwable cause, SocketAddress local) {
        if (link != current || retired.get()) {
            link.close();
            return;
        }
        if (!success) { //refused, timed out, or never registered: no close is awaited
            current = null;
            link.close();
            log.warn("Connection attempt {} to {} failed: {}", link.generation, link.remote(), String.valueOf(cause));
            if (local != null && policy.fallsBackToEphemeral(cause))
                tryCandidate(link.addresses(), link.index(), true, cause);
            else
                tryCandidate(link.addresses(), link.index() + 1, false, cause);
            return;
        }
        link.closeFuture().addListener(closed -> closed(link));
        if (!started.isDone())
            startingThreadTasks.add(() -> connectionMade(link)); //today's start-up notification thread
        else
            connectionMade(link);
    }

    private void cycleFailed(Throwable failure) {
        if (retired.get())
            return;
        if (!policy.mayRetry(retriesUsed)) {
            end(failure);
            return;
        }
        retriesUsed++;
        long delay = policy.config().getInitialRetryDelayMs();
        log.warn("Connection cycle failed; retrying in {} ms: {}", delay, String.valueOf(failure));
        loop.schedule(this::connectCycle, delay, TimeUnit.MILLISECONDS);
    }

    /**
     * A connection was made: report it (on the starting thread while starting, else on the loop), then, on the loop,
     * propose versions if the link is still current, and only then arm the handshake timeout.
     */
    private void connectionMade(RangeLink link) {
        try {
            if (replacement == null && !retired.get())
                owner.disconnected(Disconnect.CONNECTION_MADE);
        } finally {
            execute(() -> {
                if (link != current || retired.get())
                    return;
                link.startHandshake();
                link.armHandshakeTimeout(loop.schedule(() -> {
                    if (link == current && !link.accepted) {
                        log.warn("Connection attempt {}: no handshake within {} ms", link.generation,
                                timings.handshakeTimeoutMillis());
                        link.close();
                    }
                }, timings.handshakeTimeoutMillis(), TimeUnit.MILLISECONDS));
            });
        }
    }

    /** A connected link's channel closed: a refused or silent handshake, a close, or retirement. */
    private void closed(RangeLink link) {
        link.cancelHandshakeTimeout();
        if (link != current)
            return;
        current = null;
        boolean wasAccepted = link.accepted;
        link.accepted = false;
        try {
            if (wasAccepted && replacement == null && !retired.get() && owner.closeIsPrivate(link)) {
                Object token = new Object(); //V6: private, unless the reconnect takes longer than the promotion
                replacement = token;
                promotion = loop.schedule(() -> promote(token), timings.promotionMillis(), TimeUnit.MILLISECONDS);
            }
            if (wasAccepted && replacement == null && !retired.get() && !policy.config().isAutoReconnect())
                owner.endingForGood(() -> ending = true); //published before the loss can expose a range's end
            if (wasAccepted)
                owner.linkLost(link);
            if (replacement == null)
                owner.disconnected(Disconnect.CLOSE); //genuine, as today; also a retired start's close (I-Stop)
        } finally {
            if (!retired.get()) {
                if (!wasAccepted && link.handshake.getDroppedVersion() != null) //once per version: the table
                    tryCandidate(link.addresses(), link.index(), false, null); //no longer offers it
                else if (!wasAccepted) //refused or silent: the cycle goes on with its next candidate
                    tryCandidate(link.addresses(), link.index() + 1, false,
                            new IllegalStateException("The connection closed without an accepted handshake"));
                else if (replacement != null || policy.config().isAutoReconnect())
                    connectCycle();
                else
                    end(new IllegalStateException("The connection closed, and autoReconnect is off"));
            }
        }
    }

    /** The private replacement took too long: it is a genuine disconnect from now on (D3). */
    private void promote(Object token) {
        if (replacement != token || retired.get())
            return;
        replacement = null;
        log.warn("The private replacement of a range connection did not complete within {} ms",
                timings.promotionMillis());
        owner.disconnected(Disconnect.PROMOTED_LOSS);
    }

    private void cancelPromotion() {
        if (promotion != null)
            promotion.cancel(false);
        promotion = null;
    }
}
