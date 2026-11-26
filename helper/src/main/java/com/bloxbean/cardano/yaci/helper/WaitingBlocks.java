package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.helper.listener.TransactionListBuilder;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent;
import com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent.Outcome;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The certifying blocks of a windowed start that wait in its delivery queue for their endorser blocks (ADR 0018 D2,
 * D3, D5), with the rules of ADR 0017 D4. Everything here runs on the start's loop and never waits.
 * <ul>
 *   <li><b>Ahead.</b> A certifying block's EB is fetched as soon as the block is queued, over LeiosFetch on the main
 *       connection, within the prefetch share of the budget. A failure there is internal: no callback; the block is
 *       tried again later.</li>
 *   <li><b>At the front</b> its 45 s budget starts (the queue starts it). A failed attempt with time left is reported
 *       {@code RETRYING} in front of it, then retried after the pause; a connection loss counts as a failed attempt.
 *       When the budget runs out: skip (the report, then the block as received) or halt (the report, then nothing).
 *       Success, retry, skip and halt are decided by the queue's commit rule, against the deadline and a stop.</li>
 *   <li><b>Front isolation</b> (D3): after a close with LeiosFetch outstanding, or from the front's second attempt,
 *       only the front's EB is fetched, one request at a time, until the front's outcome is decided.</li>
 *   <li><b>Today's path</b> (D4c), or a parent this start never read: the front is completed over the side
 *       connection ({@code CompleteBlockAssembler}'s source), with its deadline and attempt count carried on. (The
 *       parent lookup on the main connection, D4b, comes with phase 4.)</li>
 * </ul>
 */
@Slf4j
final class WaitingBlocks {
    /** Runs side-connection attempts, which block; never on the start's loop. */
    private static final ExecutorService SIDE = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "yaci-eb-side");
        thread.setDaemon(true);
        return thread;
    });

    /** The start's loop, and timers on it. */
    interface Loop {
        boolean execute(Runnable task);

        /** @return cancels the timer */
        Runnable schedule(Runnable task, long millis);
    }

    private final DeliveryQueue queue;
    private final CompleteBlockAssembler assembler;
    private final EbAnnouncementCache cache;
    private final Loop loop;
    private final Executor onLoop;
    private final Supplier<RangeLink> link;
    /** True while the start's queue delivers directly (D4c): blocks are then completed as today's path does. */
    private final BooleanSupplier direct;
    /** Queued behind the front with no fetch in progress, in queue order. */
    private final List<WaitingBlock> notFetched = new ArrayList<>();
    private final List<Runnable> whenFrontDecided = new ArrayList<>();
    private WaitingBlock front;
    private boolean isolated;
    private boolean sideOnly;
    private long nextOrder;
    /** Blocks behind the front whose EB was fetched ahead (in flight or complete): at most {@link #maxAhead}. */
    private int ahead;
    private final int maxAhead;
    /** Counted for the per-range debug line: fetches started ahead and at the front, and failed ahead. */
    private long aheadStarted;
    private long aheadFailed;
    private long frontStarted;
    private long frontWaitNanos;
    private String lastLogged;

    WaitingBlocks(DeliveryQueue queue, CompleteBlockAssembler assembler, Loop loop, Supplier<RangeLink> link,
                  BooleanSupplier direct, int maxAhead) {
        this.maxAhead = maxAhead;
        this.queue = queue;
        this.assembler = assembler;
        this.cache = assembler.cache();
        this.loop = loop;
        this.onLoop = task -> {
            if (!loop.execute(task))
                task.run(); //the start has ended: settle on this thread; nothing is sent
        };
        this.link = link;
        this.direct = direct;
        queue.onFrontReached(waiting -> loop.execute(() -> reachedFront(waiting)));
    }

    /** True while a certifying block goes into the queue to wait (not on today's direct path). */
    boolean accepts() {
        return !direct.getAsBoolean();
    }

    // ---- what the start uses, on its loop ----

    /** A certifying block was read: indexed, queued to wait, and its EB fetched ahead if there is credit. */
    void read(Era era, Block block, List<Transaction> transactions) {
        HeaderBody header = block.getHeader().getHeaderBody();
        cache.put(header.getBlockHash(), header.getSlot(), header.getEbAnnouncement()); //indexed on read
        WaitingBlock waiting = new WaitingBlock(era, block, transactions,
                TimeUnit.MILLISECONDS.toNanos(assembler.budgetMillis()));
        waiting.order = nextOrder++;
        queue.waitFor(waiting);
        if (waiting.state != WaitingBlock.State.WAITING)
            return;
        notFetched.add(waiting);
        fetchAhead();
    }

    /** An accepted connection: a front waiting for one tries now, and fetching ahead resumes. */
    void connected() {
        WaitingBlock waiting = front;
        if (waiting != null && waiting.awaitingConnection && waiting.attempt == null)
            start(waiting, true);
        fetchAhead();
    }

    /**
     * A connection closed. With LeiosFetch outstanding on it, the front is isolated (D3). Its requests fail through
     * their futures, which count as a failed attempt at the front.
     */
    void lost(boolean leiosFetchOutstanding) {
        if (leiosFetchOutstanding)
            isolated = true;
    }

    /** D4c: from now on the front completes over the side connection; off when the next range starts. */
    void sideConnectionOnly(boolean on) {
        sideOnly = on;
        if (!on)
            fetchAhead();
    }

    /** True while the front is a certifying block whose outcome is not decided. */
    boolean frontPending() {
        return front != null && front.state == WaitingBlock.State.WAITING;
    }

    /** Runs {@code task} on the loop once the front's outcome is decided (now if none is pending). */
    void whenFrontDecided(Runnable task) {
        if (frontPending())
            whenFrontDecided.add(task);
        else
            task.run();
    }

    /** The deepest LeiosFetch pipeline of the current connection (D3: logged per range), with the fetch counts. */
    String pipeline() {
        RangeLink current = link.get();
        return "depth " + (current != null ? current.leiosFetch.getMaxDepthReached() : 0) + ", fetched ahead "
                + aheadStarted + " (" + aheadFailed + " failed), at the front " + frontStarted
                + ", front waited " + TimeUnit.NANOSECONDS.toMillis(frontWaitNanos) + " ms";
    }

    // ---- the front ----

    private void reachedFront(WaitingBlock waiting) {
        if (waiting.state != WaitingBlock.State.WAITING)
            return;
        front = waiting;
        waiting.frontSinceNanos = System.nanoTime();
        notFetched.remove(waiting);
        uncountAhead(waiting);
        waiting.cancelDeadline = loop.schedule(() -> expire(waiting), remainingMillis(waiting));
        if (waiting.attempt != null) { //fetched ahead: that fetch is its first attempt
            waiting.attempts = 1;
            Runnable credit = waiting.pendingCredit;
            if (credit != null)
                credit.run(); //it waited for prefetch credit: as the front, it is admitted now
            return;
        }
        attempt(waiting);
    }

    private void attempt(WaitingBlock waiting) {
        if (front != waiting || waiting.state != WaitingBlock.State.WAITING)
            return;
        waiting.attempts++;
        if (waiting.attempts > 1)
            isolated = true; //the front's second attempt or later (D3)
        start(waiting, true);
    }

    /** Starts a fetch of {@code waiting}'s EB; false if it cannot start now (no connection or no credit). */
    private boolean start(WaitingBlock waiting, boolean atFront) {
        EbAnnouncementCache.Announced parent = cache.get(waiting.header().getPrevHash());
        boolean announced = parent != null && parent.announcement() != null
                && parent.announcement().getHash() != null;
        if (sideOnly || !announced) {
            if (!atFront)
                return false; //only the front goes to the side connection
            sideAttempt(waiting);
            return true;
        }
        RangeLink current = link.get();
        if (current == null || !current.accepted) {
            if (atFront)
                waiting.awaitingConnection = true;
            return false;
        }
        waiting.awaitingConnection = false;
        PipelinedLeiosFetchAgent agent = current.leiosFetch;
        Object token = new Object();
        if (!agent.isReady()) {
            if (atFront) {
                waiting.attempt = token;
                finished(waiting, token, null, new IllegalStateException("LeiosFetch is not available on this "
                        + "connection: " + PipelinedLeiosFetchAgent.versionProblem(current.handshake
                        .getProtocolVersion())));
            }
            return false;
        }
        long ebBytes = LeiosFetchEndorserBlocks.requestBytes(parent.announcement());
        DeliveryQueue.Grant grant = atFront ? queue.reserveFront(ebBytes)
                : queue.reservePrefetch(ebBytes, this, () -> loop.execute(this::fetchAhead));
        if (grant != DeliveryQueue.Grant.GRANTED)
            return false;
        waiting.attempt = token;
        waiting.attemptAhead = !atFront;
        if (atFront) {
            frontStarted++;
        } else {
            aheadStarted++;
            ahead++;
            waiting.countedAhead = true;
        }
        LeiosFetchEndorserBlocks.Credit ebCredit = new LeiosFetchEndorserBlocks.Credit(queue, ebBytes, !atFront);
        LeiosFetchEndorserBlocks.fetch(agent, waiting.block, parent, ebCredit, txsCredits(waiting),
                        isolated && atFront, onLoop)
                .whenComplete((resolved, failure) -> onLoop.execute(() -> finished(waiting, token, resolved,
                        failure)));
        return true;
    }

    /**
     * The transactions' credit: as the front, always admitted; ahead, within the prefetch share, waiting for room if
     * need be (and admitted at once if the block reaches the front meanwhile).
     */
    private LeiosFetchEndorserBlocks.Credits txsCredits(WaitingBlock waiting) {
        return (bytes, requests) -> {
            CompletableFuture<LeiosFetchEndorserBlocks.Credit> granted = new CompletableFuture<>();
            reserveTxs(waiting, granted, bytes, requests);
            return granted;
        };
    }

    private void reserveTxs(WaitingBlock waiting, CompletableFuture<LeiosFetchEndorserBlocks.Credit> granted,
                            long bytes, int requests) {
        if (granted.isDone())
            return;
        waiting.pendingCredit = null;
        boolean atFront = front == waiting;
        DeliveryQueue.Grant grant = atFront ? queue.reserveFront(bytes)
                : queue.reservePrefetch(bytes, waiting, () -> loop.execute(() -> reserveTxs(waiting, granted, bytes,
                requests)));
        switch (grant) {
            case GRANTED -> {
                queue.cancelWait(waiting); //an earlier wait of it, as a block ahead, must not keep it alive
                LeiosFetchEndorserBlocks.Credit credit = new LeiosFetchEndorserBlocks.Credit(queue, bytes, !atFront);
                credit.requests(requests);
                granted.complete(credit);
            }
            case WAIT -> waiting.pendingCredit = () -> reserveTxs(waiting, granted, bytes, requests);
            case CLOSED -> granted.completeExceptionally(new CancellationException("The start was stopped"));
        }
    }

    /** D4c, or a parent this start never read: the front completes over the side connection, off the loop. */
    private void sideAttempt(WaitingBlock waiting) {
        Object token = new Object();
        waiting.attempt = token;
        waiting.attemptAhead = false;
        AttemptDeadline deadline = new AttemptDeadline(waiting.deadlineNanos, new CompletableFuture<>());
        SIDE.execute(() -> {
            LeiosFetchEndorserBlocks.Resolved resolved = null;
            Throwable failure = null;
            try {
                CompleteBlockAssembler.Completed completed = assembler.source().completeCounted(waiting.block, null,
                        deadline);
                resolved = new LeiosFetchEndorserBlocks.Resolved(completed.block(),
                        TransactionListBuilder.build(completed.block()), completed.transactionBytes(), null);
            } catch (Throwable t) {
                failure = t;
            }
            LeiosFetchEndorserBlocks.Resolved result = resolved;
            Throwable error = failure;
            onLoop.execute(() -> finished(waiting, token, result, error));
        });
    }

    /** An attempt ended: on the loop. A result of an attempt given up only releases its credit. */
    private void finished(WaitingBlock waiting, Object token, LeiosFetchEndorserBlocks.Resolved resolved,
                          Throwable failure) {
        if (waiting.attempt != token) {
            if (resolved != null && resolved.credit() != null)
                resolved.credit().used();
            return;
        }
        waiting.attempt = null;
        boolean ahead = waiting.attemptAhead;
        if (failure == null) {
            queue.commit(waiting, resolved.block(), resolved.transactions(), resolved.transactionBytes());
            if (resolved.credit() != null)
                resolved.credit().used(); //moved into the entry, or dropped
            if (waiting == front)
                decided(waiting);
            fetchAhead();
            return;
        }
        if (waiting.state != WaitingBlock.State.WAITING)
            return;
        String reason = reasonOf(failure);
        if (waiting != front) { //fetched ahead: internal, tried again later
            aheadFailed++;
            uncountAhead(waiting);
            if (log.isDebugEnabled())
                log.debug("A fetch ahead for {} failed: {}", waiting, reason);
            requeue(waiting);
            return;
        }
        if (ahead) { //its fetch ahead failed: the front starts afresh, with no callback
            waiting.attempts = 0;
            attempt(waiting);
            return;
        }
        failedAtFront(waiting, reason, failure);
    }

    /** A failed attempt at the front: RETRYING in front of it, then another attempt after the pause. */
    private void failedAtFront(WaitingBlock waiting, String reason, Throwable failure) {
        waiting.lastReason = reason;
        HeaderBody header = waiting.header();
        if (!reason.equals(lastLogged))
            log.warn("Block {} (slot {}): attempt {} to get the endorser block failed: {}", header.getBlockNumber(),
                    header.getSlot(), waiting.attempts, reason, failure);
        lastLogged = reason;
        long left = remainingMillis(waiting);
        if (left <= 0)
            return; //the deadline decides
        if (!queue.retrying(waiting, assembler.event(header, reason, waiting.attempts, Outcome.RETRYING)))
            return;
        loop.schedule(() -> attempt(waiting), Math.min(assembler.pauseMillis(), remainingMillis(waiting)));
    }

    /** The front's budget ran out: exactly one terminal outcome, unless it was decided first. */
    private void expire(WaitingBlock waiting) {
        if (front != waiting || waiting.state != WaitingBlock.State.WAITING)
            return;
        waiting.attempt = null; //given up: its requests keep their credit until they settle
        boolean skip = assembler.skipsUnavailable();
        EndorserBlockUnavailableEvent event = assembler.event(waiting.header(), waiting.lastReason,
                waiting.attempts, skip ? Outcome.DELIVERED_WITHOUT_EB_TXS : Outcome.SYNC_HALTED);
        if (skip)
            queue.expire(waiting, true, event);
        else
            assembler.haltAtQueueFront(event, () -> queue.expire(waiting, false, event));
        decided(waiting);
    }

    private void decided(WaitingBlock waiting) {
        if (front != waiting)
            return;
        frontWaitNanos += System.nanoTime() - waiting.frontSinceNanos;
        if (waiting.cancelDeadline != null)
            waiting.cancelDeadline.run(); //a pending timer would keep the delivered block alive for its budget
        waiting.cancelDeadline = null;
        front = null;
        isolated = false;
        lastLogged = null;
        List<Runnable> tasks = new ArrayList<>(whenFrontDecided);
        whenFrontDecided.clear();
        tasks.forEach(Runnable::run);
        fetchAhead();
    }

    // ---- ahead ----

    /** Starts fetches ahead of the front, in queue order, while there is credit and nothing isolates the front. */
    private void fetchAhead() {
        if (isolated || sideOnly)
            return;
        for (int i = 0; i < notFetched.size(); i++) {
            WaitingBlock waiting = notFetched.get(i);
            if (waiting.state != WaitingBlock.State.WAITING || waiting == front) {
                notFetched.remove(i--);
                continue;
            }
            if (waiting.attempt != null)
                continue;
            if (ahead >= maxAhead)
                return; //enough complete or in flight behind the front: their mapped transactions use heap
            if (!start(waiting, false))
                return; //no connection, or no credit: woken when there is
            notFetched.remove(i--);
        }
    }

    private void uncountAhead(WaitingBlock waiting) {
        if (waiting.countedAhead) {
            waiting.countedAhead = false;
            ahead--;
        }
    }

    /** A fetch ahead failed: the block goes back, in queue order, to be fetched again. */
    private void requeue(WaitingBlock waiting) {
        int at = 0;
        while (at < notFetched.size() && notFetched.get(at).order < waiting.order)
            at++;
        notFetched.add(at, waiting);
    }

    private static long remainingMillis(WaitingBlock waiting) {
        return TimeUnit.NANOSECONDS.toMillis(waiting.deadlineNanos - System.nanoTime());
    }

    private static String reasonOf(Throwable failure) {
        Throwable cause = failure;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null)
            cause = cause.getCause();
        return cause.getMessage() != null ? cause.getMessage() : cause.toString();
    }
}
