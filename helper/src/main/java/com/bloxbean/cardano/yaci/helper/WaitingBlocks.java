package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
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

/**
 * The certifying blocks of a windowed start that wait in its delivery queue for their endorser blocks (ADR 0018 D2,
 * D3, D5), with the rules of ADR 0017 D4. Everything here runs on the start's loop and never waits.
 * <ul>
 *   <li><b>Attempts.</b> Each fetch of a block's EB is an {@link Attempt}: whose it is, whether it began ahead of the
 *       front, and whether it is still wanted. A given-up attempt submits nothing more ({@code mayWrite}), and its
 *       late result only releases its credit.</li>
 *   <li><b>Ahead.</b> A certifying block's EB is fetched as soon as the block is queued, over LeiosFetch on the main
 *       connection, while the prefetch share of the budget admits it; LeiosFetch's own caps bound the rest. A failure
 *       there is internal: no callback; the block is tried again later, in queue order.</li>
 *   <li><b>At the front</b> its 45 s budget starts (the queue starts it). A failed attempt with time left is reported
 *       {@code RETRYING} in front of it, then retried after the pause; a connection loss counts as a failed attempt.
 *       When the budget runs out: skip (the report, then the block as received) or halt (the report, then nothing).
 *       Success, retry, skip and halt are decided by the queue's commit rule, against the deadline and a stop.</li>
 *   <li><b>Transaction credit</b> is granted in queue order: a later block never takes the room an earlier one waits
 *       for. The front's is always granted.</li>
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

    /** What the main connection offers for fetching an EB now. */
    enum Main {READY, NO_CONNECTION, NO_LEIOS_FETCH}

    /** The start's main connection, as far as EBs go (tests script it). */
    interface MainConnection {
        Main state();

        /** Why the current connection runs no LeiosFetch. */
        String noLeiosFetch();

        CompletableFuture<LeiosFetchEndorserBlocks.Resolved> fetch(Block certifying,
                                                                   EbAnnouncementCache.Announced parent,
                                                                   LeiosFetchEndorserBlocks.Credit ebCredit,
                                                                   LeiosFetchEndorserBlocks.Credits txsCredits,
                                                                   boolean oneAtATime, BooleanSupplier mayWrite);
    }

    /** One fetch of one block's EB. */
    private static final class Attempt {
        final WaitingBlock block;
        /** Begun ahead of the front: a failure of it is internal (ADR 0017 D4). */
        final boolean ahead;
        final boolean side;
        boolean live = true;
        long txsBytes;
        CompletableFuture<LeiosFetchEndorserBlocks.Credit> txsGrant;

        Attempt(WaitingBlock block, boolean ahead, boolean side) {
            this.block = block;
            this.ahead = ahead;
            this.side = side;
        }
    }

    private final DeliveryQueue queue;
    private final CompleteBlockAssembler assembler;
    private final EbAnnouncementCache cache;
    private final Loop loop;
    private final Executor onLoop;
    private final MainConnection main;
    /** True while the start's queue delivers directly (D4c): blocks are then completed as today's path does. */
    private final BooleanSupplier direct;
    /** K: the heap a transaction is charged beyond its wire bytes (D5). */
    private final long heapPerTransaction;
    /** Queued behind the front with no fetch in progress, in queue order. */
    private final List<WaitingBlock> notFetched = new ArrayList<>();
    /** Attempts in progress. */
    private final List<Attempt> attempts = new ArrayList<>();
    /** Attempts waiting for transaction credit, in queue order. */
    private final List<Attempt> txsWaiting = new ArrayList<>();
    private final List<Runnable> whenFrontDecided = new ArrayList<>();
    /** The owner of the transaction stage's one wait for room. */
    private final Object txsRoom = new Object();
    /** Completed when the start is retired: side attempts stop, and open nothing new. */
    private final CompletableFuture<Void> retiredSignal = new CompletableFuture<>();
    private WaitingBlock front;
    private boolean isolated;
    private boolean sideOnly;
    private boolean retired;
    private long nextOrder;
    private String lastLogged;
    /** Counted for the debug line: fetches started ahead and at the front, and failed ahead. */
    private long aheadStarted;
    private long aheadFailed;
    private long frontStarted;
    private long frontWaitNanos;

    WaitingBlocks(DeliveryQueue queue, CompleteBlockAssembler assembler, Loop loop, MainConnection main,
                  BooleanSupplier direct, long heapPerTransaction) {
        this.queue = queue;
        this.assembler = assembler;
        this.cache = assembler.cache();
        this.loop = loop;
        this.onLoop = task -> {
            if (!loop.execute(task))
                task.run(); //the start has ended: settle on this thread; nothing is sent
        };
        this.main = main;
        this.direct = direct;
        this.heapPerTransaction = heapPerTransaction;
        queue.onFrontReached(waiting -> loop.execute(() -> reachedFront(waiting)));
    }

    /** True while a certifying block goes into the queue to wait (not on today's direct path). */
    boolean accepts() {
        return !direct.getAsBoolean();
    }

    // ---- what the start uses, on its loop ----

    /** A certifying block was read, with its bytes: indexed, queued to wait, and its EB fetched ahead if admitted. */
    void read(Era era, Block block, List<Transaction> transactions, byte[] bytes) {
        HeaderBody header = block.getHeader().getHeaderBody();
        cache.put(header.getBlockHash(), header.getSlot(), header.getEbAnnouncement()); //indexed on read
        WaitingBlock waiting = new WaitingBlock(era, block, transactions,
                TimeUnit.MILLISECONDS.toNanos(assembler.budgetMillis()));
        waiting.order = nextOrder++;
        queue.waitFor(waiting, bytes);
        if (waiting.state != WaitingBlock.State.WAITING || retired)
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
     * A connection closed. A remote close with LeiosFetch outstanding isolates the front (D3). Its requests fail
     * through their futures, which count as a failed attempt at the front.
     */
    void lost(boolean leiosFetchOutstanding) {
        if (leiosFetchOutstanding)
            isolated = true;
    }

    /**
     * D4c: from now on the front completes over the side connection. Its attempt on the main connection, about to be
     * lost by D4c's own replacement, is given up silently (no RETRYING of Yaci's making), and the side attempt starts
     * at once, with the deadline and attempt count carried on. Off when the next range starts.
     */
    void sideConnectionOnly(boolean on) {
        sideOnly = on;
        if (!on) {
            fetchAhead();
            return;
        }
        for (Attempt attempt : new ArrayList<>(attempts)) {
            if (attempt.side)
                continue;
            abandon(attempt);
            if (attempt.block != front)
                requeue(attempt.block);
        }
        WaitingBlock waiting = front;
        if (waiting != null && waiting.state == WaitingBlock.State.WAITING && waiting.attempt == null)
            sideAttempt(waiting);
    }

    /** The start was stopped or replaced: nothing more is fetched; written requests keep their credit to settlement. */
    void retire() {
        retired = true;
        retiredSignal.complete(null);
        for (Attempt attempt : new ArrayList<>(attempts))
            abandon(attempt);
        WaitingBlock waiting = front;
        if (waiting != null && waiting.cancelDeadline != null)
            waiting.cancelDeadline.run();
        front = null;
        notFetched.clear();
        whenFrontDecided.clear();
        queue.cancelWait(this);
        queue.cancelWait(txsRoom);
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

    /** The LeiosFetch pipeline of this start, for the per-range debug line (D3). */
    String pipeline(int depth) {
        return "depth " + depth + ", fetched ahead " + aheadStarted + " (" + aheadFailed + " failed), at the front "
                + frontStarted + ", front waited " + TimeUnit.NANOSECONDS.toMillis(frontWaitNanos) + " ms";
    }

    // ---- the front ----

    private void reachedFront(WaitingBlock waiting) {
        if (retired || waiting.state != WaitingBlock.State.WAITING)
            return;
        front = waiting;
        waiting.frontSinceNanos = System.nanoTime();
        notFetched.remove(waiting);
        waiting.cancelDeadline = loop.schedule(() -> expire(waiting), remainingMillis(waiting));
        if (waiting.attempt != null) { //fetched ahead: that fetch is its first attempt
            waiting.attempts = 1;
            grantTxs(); //a transaction stage waiting for prefetch credit is the front's now: always granted
            return;
        }
        attempt(waiting);
    }

    private void attempt(WaitingBlock waiting) {
        if (retired || front != waiting || waiting.state != WaitingBlock.State.WAITING)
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
        switch (main.state()) {
            case NO_CONNECTION -> {
                if (atFront)
                    waiting.awaitingConnection = true;
                return false;
            }
            case NO_LEIOS_FETCH -> {
                if (!atFront)
                    return false;
                Attempt attempt = begin(waiting, false, false);
                String reason = "LeiosFetch is not available on this connection: " + main.noLeiosFetch();
                loop.execute(() -> finished(attempt, null, new IllegalStateException(reason))); //no recursion
                return true;
            }
            default -> waiting.awaitingConnection = false;
        }
        long ebBytes = LeiosFetchEndorserBlocks.requestBytes(parent.announcement());
        DeliveryQueue.Grant grant = atFront ? queue.reserveFront(ebBytes)
                : queue.reservePrefetch(ebBytes, this, () -> loop.execute(this::fetchAhead));
        if (grant != DeliveryQueue.Grant.GRANTED)
            return false;
        Attempt attempt = begin(waiting, !atFront, false);
        if (atFront)
            frontStarted++;
        else
            aheadStarted++;
        LeiosFetchEndorserBlocks.Credit ebCredit = new LeiosFetchEndorserBlocks.Credit(queue, ebBytes, !atFront);
        CompletableFuture<LeiosFetchEndorserBlocks.Resolved> result;
        try {
            result = main.fetch(waiting.block, parent, ebCredit, txsCredits(attempt), isolated && atFront,
                    () -> mayWrite(attempt));
        } catch (RuntimeException e) {
            ebCredit.used();
            result = CompletableFuture.failedFuture(e);
        }
        result.whenComplete((resolved, failure) -> onLoop.execute(() -> finished(attempt, resolved, failure)));
        return true;
    }

    private Attempt begin(WaitingBlock waiting, boolean ahead, boolean side) {
        Attempt attempt = new Attempt(waiting, ahead, side);
        waiting.attempt = attempt;
        attempts.add(attempt);
        return attempt;
    }

    /** Asked before each request of {@code attempt}: still wanted, the start running, and no other block isolated. */
    private boolean mayWrite(Attempt attempt) {
        return attempt.live && !retired && attempt.block.attempt == attempt && (!isolated || attempt.block == front);
    }

    /** Gives {@code attempt} up: nothing more is sent for it; what it wrote keeps its credit until it settles. */
    private void abandon(Attempt attempt) {
        attempt.live = false;
        attempts.remove(attempt);
        if (attempt.block.attempt == attempt)
            attempt.block.attempt = null;
        if (txsWaiting.remove(attempt))
            attempt.txsGrant.completeExceptionally(new CancellationException("The attempt was given up"));
        if (!retired)
            grantTxs(); //a later block may have waited for this one's turn
    }

    /** The transactions' credit of {@code attempt}: the EB's referenced bytes and K for each transaction. */
    private LeiosFetchEndorserBlocks.Credits txsCredits(Attempt attempt) {
        return (bytes, transactions) -> {
            CompletableFuture<LeiosFetchEndorserBlocks.Credit> granted = new CompletableFuture<>();
            if (!attempt.live) {
                granted.completeExceptionally(new CancellationException("The attempt was given up"));
                return granted;
            }
            attempt.txsBytes = bytes + heapPerTransaction * transactions;
            attempt.txsGrant = granted;
            int at = 0;
            while (at < txsWaiting.size() && txsWaiting.get(at).block.order < attempt.block.order)
                at++;
            txsWaiting.add(at, attempt);
            grantTxs();
            return granted;
        };
    }

    /**
     * Grants transaction credit in queue order: the front's always; ahead, within the share, none past a refusal, and
     * none while an earlier block's attempt has yet to ask (its EB is still being fetched or checked).
     */
    private void grantTxs() {
        while (!txsWaiting.isEmpty()) {
            Attempt attempt = txsWaiting.get(0);
            boolean atFront = attempt.block == front;
            if (!atFront && earlierStillChecking(attempt))
                return; //it asks in its turn: then this one follows
            DeliveryQueue.Grant grant = atFront ? queue.reserveFront(attempt.txsBytes)
                    : queue.reservePrefetch(attempt.txsBytes, txsRoom, () -> loop.execute(this::grantTxs));
            if (grant == DeliveryQueue.Grant.WAIT)
                return; //the later ones wait behind it
            txsWaiting.remove(0);
            if (grant == DeliveryQueue.Grant.CLOSED) {
                attempt.txsGrant.completeExceptionally(new CancellationException("The start was stopped"));
                continue;
            }
            LeiosFetchEndorserBlocks.Credit credit = new LeiosFetchEndorserBlocks.Credit(queue, attempt.txsBytes,
                    !atFront);
            attempt.txsGrant.complete(credit);
        }
        queue.cancelWait(txsRoom);
    }

    private boolean earlierStillChecking(Attempt later) {
        for (Attempt attempt : attempts)
            if (attempt.live && !attempt.side && attempt.txsGrant == null
                    && attempt.block.order < later.block.order)
                return true;
        return false;
    }

    /** D4c, or a parent this start never read: the front completes over the side connection, off the loop. */
    private void sideAttempt(WaitingBlock waiting) {
        Attempt attempt = begin(waiting, false, true);
        AttemptDeadline deadline = new AttemptDeadline(waiting.deadlineNanos, retiredSignal);
        int ownTransactions = waiting.block.getTransactionBodies() != null
                ? waiting.block.getTransactionBodies().size() : 0;
        SIDE.execute(() -> {
            LeiosFetchEndorserBlocks.Resolved resolved = null;
            Throwable failure = null;
            try {
                CompleteBlockAssembler.Completed completed = assembler.source().completeCounted(waiting.block, null,
                        deadline);
                Block complete = completed.block();
                int all = complete.getTransactionBodies() != null ? complete.getTransactionBodies().size() : 0;
                resolved = new LeiosFetchEndorserBlocks.Resolved(complete, TransactionListBuilder.build(complete),
                        completed.transactionBytes(), Math.max(0, all - ownTransactions), null);
            } catch (Throwable t) {
                failure = t;
            }
            LeiosFetchEndorserBlocks.Resolved result = resolved;
            Throwable error = failure;
            onLoop.execute(() -> finished(attempt, result, error));
        });
    }

    /** An attempt ended: on the loop. A result of an attempt given up only releases its credit. */
    private void finished(Attempt attempt, LeiosFetchEndorserBlocks.Resolved resolved, Throwable failure) {
        attempts.remove(attempt);
        if (!retired)
            grantTxs(); //a later block may have waited for this one's turn
        WaitingBlock waiting = attempt.block;
        boolean current = attempt.live && waiting.attempt == attempt;
        if (current)
            waiting.attempt = null;
        if (!current || retired || waiting.state != WaitingBlock.State.WAITING) {
            if (resolved != null && resolved.credit() != null)
                resolved.credit().used();
            return;
        }
        if (failure == null) {
            boolean committed = queue.commit(waiting, resolved.block(), resolved.transactions(),
                    resolved.transactionBytes(), resolved.transactionCount());
            if (resolved.credit() != null)
                resolved.credit().used(); //moved into the entry, or dropped
            if (committed && waiting == front)
                decided(waiting);
            else if (!committed && waiting == front && waiting.state == WaitingBlock.State.WAITING)
                expire(waiting); //the deadline beat the result: the timer may not have run yet
            fetchAhead();
            return;
        }
        String reason = reasonOf(failure);
        if (waiting != front) { //fetched ahead: internal, tried again later
            aheadFailed++;
            if (log.isDebugEnabled())
                log.debug("A fetch ahead for {} failed: {}", waiting, reason);
            requeue(waiting);
            return;
        }
        if (attempt.ahead) { //its fetch ahead failed: the front starts afresh, with no callback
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
        if (remainingMillis(waiting) <= 0)
            return; //the deadline decides
        if (!queue.retrying(waiting, assembler.event(header, reason, waiting.attempts, Outcome.RETRYING)))
            return;
        loop.schedule(() -> attempt(waiting), Math.min(assembler.pauseMillis(), remainingMillis(waiting)));
    }

    /** The front's budget ran out: exactly one terminal outcome, unless it was decided first. */
    private void expire(WaitingBlock waiting) {
        if (retired || front != waiting || waiting.state != WaitingBlock.State.WAITING)
            return;
        if (waiting.attempt != null)
            abandon((Attempt) waiting.attempt); //given up: its requests keep their credit until they settle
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
        grantTxs();
        fetchAhead();
    }

    // ---- ahead ----

    /** Starts fetches ahead of the front, in queue order, while there is credit and nothing isolates the front. */
    private void fetchAhead() {
        if (isolated || sideOnly || retired)
            return;
        for (int i = 0; i < notFetched.size(); i++) {
            WaitingBlock waiting = notFetched.get(i);
            if (waiting.state != WaitingBlock.State.WAITING || waiting == front) {
                notFetched.remove(i--);
                continue;
            }
            if (waiting.attempt != null)
                continue;
            if (!start(waiting, false))
                return; //no connection, or no credit: woken when there is
            notFetched.remove(i--);
        }
    }

    /** A fetch ahead failed or was given up: the block goes back, in queue order, to be fetched again. */
    private void requeue(WaitingBlock waiting) {
        if (retired || waiting.state != WaitingBlock.State.WAITING || notFetched.contains(waiting))
            return;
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
