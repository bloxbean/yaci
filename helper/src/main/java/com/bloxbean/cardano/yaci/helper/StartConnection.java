package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.network.ConnectionPolicy;
import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.network.NodeClientException;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.ScheduledFuture;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The connection lifecycle of one windowed start (ADR 0018 D1, D3, D4c), on the start's own pinned event loop: one
 * single thread, created with the start and shut down when it retires. Every connection of the start registers on it,
 * and every lifecycle step runs on it: opening a link, the connect and handshake outcomes, a close, the reconnect, the
 * private replacement and its promotion, retirement. So does every listener callback (C1), with one exception kept
 * from today: the notification a connection reports while {@link #start} is connecting runs on the starting thread.
 * <ul>
 *   <li><b>Connecting</b> follows {@link NodeClientConfig} as {@code Session} does ({@link ConnectionPolicy}, ADR
 *       0002): a cycle tries each address candidate (resolved off the loop), binding the local address if set, with
 *       its fallback; after a failed cycle the next follows the retry delay while the policy allows one, else the
 *       start ends. A refused handshake, or none within the handshake timeout, is a failed cycle too. After the close
 *       of an accepted link a new cycle starts at once.</li>
 *   <li><b>onDisconnect</b> is reported as today: when a connection is made (as {@code Session} reports it) and when
 *       it closes, except during a private replacement. A listener exception there goes to the channel's error
 *       handling, and the lifecycle goes on.</li>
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
    /** The lifecycle's own delays; the connect timeout, retry delay and retry limit come from the config. */
    record Timings(long promotionMillis, long handshakeTimeoutMillis) {
        static final Timings DEFAULT = new Timings(15_000, 30_000);
    }

    /** What the start's client does for its lifecycle. Every call is on the start's loop, except as noted. */
    interface Owner {
        /** A new link, its listeners wired; it is not connected yet. */
        RangeLink newLink(int generation);

        /** The current link's handshake was accepted: the range may use it. */
        void linkUp(RangeLink link);

        /** The current link, accepted before, closed. */
        void linkLost(RangeLink link);

        /** A genuine disconnect, for the listener ({@code onDisconnect}); while starting, on the starting thread. */
        void disconnected();
    }

    /** Resolves addresses: blocking DNS never runs on a start's loop. Small and bounded, shared by all starts. */
    private static final ExecutorService RESOLVER = Executors.newFixedThreadPool(2, task -> {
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
    /** The start's first outcome: null once a handshake was accepted (or the start retired), else the failure. */
    private final CompletableFuture<Throwable> started = new CompletableFuture<>();
    /** While {@link #start} waits: what the loop hands to the starting thread (the start-up notification). */
    private final BlockingQueue<Runnable> startingThreadTasks = new LinkedBlockingQueue<>();
    private volatile boolean starting = true;
    /** The current link; read by other threads (keep-alive, peer address), changed on the loop only. */
    private volatile RangeLink current;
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
                if (task != null)
                    task.run();
            }
        } catch (InterruptedException e) {
            log.error("Interrupted while starting: the start is retired");
            retire();
            Thread.currentThread().interrupt();
            return;
        } finally {
            starting = false;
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
        if (!retired.compareAndSet(false, true))
            return;
        started.complete(null);
        if (!execute(this::retireOnLoop))
            shutdownLoop();
    }

    private void retireOnLoop() {
        cancelPromotion();
        replacement = null;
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

    /** The connection policy gave up: the start ends, as a {@code Session} that may not reconnect. */
    private void end(Throwable failure) {
        log.error("The range connection gives up: the start ends", failure);
        started.complete(failure);
        retire();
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
            log.warn("Connection attempt {}: the handshake was refused", link.generation);
            link.close(); //closed() fails the cycle
            return;
        }
        //the outcome is recorded before any range or application code runs (linkUp)
        link.handshakeAccepted();
        retriesUsed = 0;
        cancelPromotion();
        replacement = null;
        started.complete(null);
        owner.linkUp(link);
    }

    // ---- connecting ----

    /** A connection cycle: resolve the candidates off the loop, then try them in order on it. */
    private void connectCycle() {
        if (retired.get())
            return;
        try {
            CompletableFuture.supplyAsync(this::resolvedCandidates, RESOLVER).whenComplete((candidates, error) ->
                    execute(() -> {
                        if (error != null)
                            cycleFailed(error);
                        else
                            tryCandidate(candidates, 0, false, null);
                    }));
        } catch (RejectedExecutionException e) {
            cycleFailed(e);
        }
    }

    /** The cycle's candidates, each resolved to an address: Netty must never resolve on the loop. */
    private List<SocketAddress> resolvedCandidates() {
        List<SocketAddress> candidates = policy.candidates();
        if (candidates == null || candidates.isEmpty())
            throw new IllegalStateException("No socket addresses available for connection");
        for (SocketAddress candidate : candidates) {
            if (candidate instanceof InetSocketAddress address && address.isUnresolved())
                throw new IllegalStateException("Unable to resolve " + address.getHostString());
        }
        return candidates;
    }

    private void tryCandidate(List<SocketAddress> candidates, int index, boolean ephemeral, Throwable lastFailure) {
        if (retired.get())
            return;
        if (index >= candidates.size()) {
            cycleFailed(lastFailure);
            return;
        }
        SocketAddress remote = candidates.get(index);
        SocketAddress local = ephemeral ? null : policy.localBindAddress();
        RangeLink link = owner.newLink(++generation);
        current = link;
        link.connect(loop, remote, local, policy.config().getConnectionTimeoutMs()).addListener(connected -> {
            if (link != current || retired.get()) {
                link.close();
                return;
            }
            if (!connected.isSuccess()) { //refused, timed out, or never registered: no close is awaited
                current = null;
                link.close();
                Throwable cause = connected.cause();
                log.warn("Connection attempt {} to {} failed: {}", link.generation, remote, String.valueOf(cause));
                if (local != null && policy.fallsBackToEphemeral(cause))
                    tryCandidate(candidates, index, true, cause);
                else
                    tryCandidate(candidates, index + 1, false, cause);
                return;
            }
            link.closeFuture().addListener(closed -> closed(link));
            if (starting)
                startingThreadTasks.add(() -> connectionMade(link)); //today's start-up notification thread
            else
                connectionMade(link);
        });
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
            report(link);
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
            if (wasAccepted)
                owner.linkLost(link);
            report(link); //genuine, as today; also a retired start's close (I-Stop)
        } finally {
            if (!retired.get()) {
                if (!wasAccepted)
                    cycleFailed(new IllegalStateException("The connection closed without an accepted handshake"));
                else if (replacement != null || policy.config().isAutoReconnect())
                    connectCycle();
                else
                    end(new IllegalStateException("The connection closed, and autoReconnect is off"));
            }
        }
    }

    /** {@code onDisconnect} for the listener, unless a private replacement is in progress. */
    private void report(RangeLink link) {
        if (replacement != null)
            return;
        try {
            owner.disconnected();
        } catch (Exception e) {
            link.fireExceptionCaught(e); //a marker's exception: the connection's channel error handling (D1)
        }
    }

    /** The private replacement took too long: it is a genuine disconnect from now on (D3). */
    private void promote(Object token) {
        if (replacement != token || retired.get())
            return;
        replacement = null;
        log.warn("The private replacement of a range connection did not complete within {} ms",
                timings.promotionMillis());
        try {
            owner.disconnected();
        } catch (Exception e) {
            RangeLink link = current;
            if (link != null && link.isRegistered())
                link.fireExceptionCaught(e);
            else
                log.error("onDisconnect failed between connections", e);
        }
    }

    private void cancelPromotion() {
        if (promotion != null)
            promotion.cancel(false);
        promotion = null;
    }
}
