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
 * <p>
 * <b>One fetch state per block</b> ({@link WaitingBlock.Fetch}), changed only by {@link #to}, on the loop. Leaving a
 * state ends what it held: {@code FETCHING}'s attempt is given up (none of its requests is written from then on, and
 * its late result only releases its credit), {@code RETRY_PAUSE}'s timer is cancelled.
 * <pre>
 *   QUEUED ──────────── an attempt starts: ahead, within the prefetch part, or at the front ──────▶ FETCHING
 *   FETCHING ────────── a fetch ahead failed (no callback); D4c gave its main attempt up ─────────▶ QUEUED
 *   FETCHING ────────── the front's attempt failed, time left: RETRYING reported ─────────────────▶ RETRY_PAUSE
 *   RETRY_PAUSE ─────── the pause is over; or D4c starts the side attempt at once ────────────────▶ FETCHING
 *   QUEUED, RETRY_PAUSE  at the front with no connection: QUEUED until one is accepted
 *   any ─────────────── its outcome is decided (by the queue's commit rule), or the start retires ─▶ DONE
 * </pre>
 * An attempt starts only from {@code QUEUED} or {@code RETRY_PAUSE}.
 * <ul>
 *   <li><b>Ahead.</b> A certifying block's EB is fetched as soon as the block is queued, over LeiosFetch on the main
 *       connection, while the prefetch part of the budget admits it; LeiosFetch's own caps bound the rest. A block
 *       whose EB is larger than the whole part waits for the front. A failure ahead is internal: no callback; the
 *       block is tried again later, in queue order.</li>
 *   <li><b>At the front</b> its 45 s budget starts (the queue starts it). A failed attempt with time left is reported
 *       {@code RETRYING} in front of it, then retried after the pause; a connection loss counts as a failed attempt.
 *       When the budget runs out: skip (the report, then the block as received) or halt (the report, then nothing).
 *       Success, retry, skip and halt are decided by the queue's commit rule, against the deadline and a stop.</li>
 *   <li><b>Transaction credit</b> is granted in queue order: a later block never takes the room an earlier one waits
 *       for, nor asks while an earlier one is still checking its EB. The front's is always granted. Grants run on the
 *       loop after the stage attached its requests, so the requests go out in queue order too. A stage that cannot fit
 *       the prefetch part beside its own EB request waits for the front, and holds no one back. A block whose fetch
 *       ahead failed is fetched again in queue order by the next pass ahead, and may then hold later pending stages
 *       until its own EB check finishes; stages already granted are not taken back. Order is only guaranteed among
 *       stages that ask while their predecessors are fetching; if the part is full it waits for the front.</li>
 *   <li><b>Front isolation</b> (D3): after a close with LeiosFetch outstanding, or from the front's second attempt,
 *       only the front's EB is fetched, one request at a time, until the front's outcome is decided.</li>
 *   <li><b>Today's path</b> (D4c), or a parent this start never read that the range could not find on its own
 *       connection (D4b): the front is completed over the side connection ({@code CompleteBlockAssembler}'s source), with its deadline and attempt count carried on.</li>
 *   <li><b>The connection policy gave up</b> ({@link #policyGaveUp}): no connection will come, so every waiting
 *       block expires as it reaches the front (skip or halt, in order); once none is left, the start ends.</li>
 *   <li><b>Retirement</b>: {@link #cancel()} first, from {@code stop()} itself (side attempts open nothing from then
 *       on), then {@link #retire()} on the loop, once.</li>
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

        /**
         * @param wanted asked before each of the attempt's requests is written, also on the connection's thread:
         *               false, and the request is not written
         */
        CompletableFuture<LeiosFetchEndorserBlocks.Resolved> fetch(Block certifying,
                                                                   EbAnnouncementCache.Announced parent,
                                                                   LeiosFetchEndorserBlocks.Credit ebCredit,
                                                                   LeiosFetchEndorserBlocks.Credits txsCredits,
                                                                   boolean oneAtATime, BooleanSupplier wanted);
    }

    /** One fetch of one block's EB, on the loop; only {@link #live} is also read by the connection's writer. */
    static final class Attempt {
        final WaitingBlock block;
        /** Begun ahead of the front: a failure of it is internal (ADR 0017 D4). */
        final boolean ahead;
        final boolean side;
        /** False once given up. */
        volatile boolean live = true;
        /** Completed when it is given up: a side attempt then opens no connection. */
        final CompletableFuture<Void> givenUp = new CompletableFuture<>();
        /** Its EB request's credit, held until it ends: its transaction stage must fit the part beside it. */
        long ebBytes;
        /** The transaction stage's credit, and its grant (null until the stage asks). */
        long txsBytes;
        CompletableFuture<LeiosFetchEndorserBlocks.Credit> txsGrant;

        Attempt(WaitingBlock block, boolean ahead, boolean side) {
            this.block = block;
            this.ahead = ahead;
            this.side = side;
        }
    }

    /** What trying to start a fetch ahead did. */
    private enum Ahead {STARTED, PASSED, NOT_NOW}

    private final DeliveryQueue queue;
    private final CompleteBlockAssembler assembler;
    private final EbAnnouncementCache cache;
    private final Loop loop;
    private final Executor onLoop;
    private final MainConnection main;
    /** The undecided waiting blocks, in queue order: the front, when there is one, first. */
    private final List<WaitingBlock> blocks = new ArrayList<>();
    private final List<Runnable> whenFrontDecided = new ArrayList<>();
    /** The owner of the transaction stage's one wait for room. */
    private final Object txsRoom = new Object();
    /** Completed by {@link #cancel()}: side attempts stop, and open nothing new. */
    private final CompletableFuture<Void> cancelled = new CompletableFuture<>();
    /** Cancellations complete under it, and side workers admit a connection under it. */
    private final Object dialLock = new Object();
    /** Read by the connection's writer too ({@link #wanted}). */
    private volatile WaitingBlock front;
    private volatile boolean isolated;
    private boolean sideOnly;
    private boolean retired;
    /** Set once the connection policy gave up: run when no waiting block is left. */
    private Runnable whenNoneLeft;
    private String lastLogged;
    /** Counted for the debug line: fetches started ahead and at the front, and failed ahead. */
    private long aheadStarted;
    private long aheadFailed;
    private long frontStarted;
    private long frontWaitNanos;

    WaitingBlocks(DeliveryQueue queue, CompleteBlockAssembler assembler, Loop loop, MainConnection main) {
        this.queue = queue;
        this.assembler = assembler;
        this.cache = assembler.cache();
        this.loop = loop;
        this.onLoop = task -> {
            if (!loop.execute(task))
                task.run(); //the start has ended: settle on this thread; nothing is sent
        };
        this.main = main;
        queue.onFrontReached(waiting -> loop.execute(() -> reachedFront(waiting)));
    }

    // ---- what the start uses, on its loop ----

    /** A certifying block was read, with its bytes: indexed, queued to wait, and its EB fetched ahead if admitted. */
    void read(Era era, Block block, List<Transaction> transactions, byte[] bytes) {
        HeaderBody header = block.getHeader().getHeaderBody();
        cache.put(header.getBlockHash(), header.getSlot(), header.getEbAnnouncement()); //indexed on read
        WaitingBlock waiting = new WaitingBlock(era, block, transactions,
                TimeUnit.MILLISECONDS.toNanos(assembler.budgetMillis()));
        queue.waitFor(waiting, bytes);
        if (retired || waiting.state != WaitingBlock.State.WAITING)
            return;
        blocks.add(waiting);
        fetchAhead();
    }

    /** The start's announcement cache. */
    EbAnnouncementCache cache() {
        return cache;
    }

    /** An accepted connection: a front waiting for one tries now, and fetching ahead resumes. */
    void connected() {
        WaitingBlock waiting = front;
        if (waiting != null && waiting.fetch == WaitingBlock.Fetch.QUEUED)
            startAtFront(waiting);
        fetchAhead();
    }

    /** A connection closed with LeiosFetch requests outstanding: the front is isolated (D3). */
    void lost(boolean leiosFetchOutstanding) {
        if (leiosFetchOutstanding)
            isolated = true;
    }

    /**
     * D4c: from now on the front completes over the side connection. Attempts on the main connection, about to be lost
     * by D4c's own replacement, and a pending retry are given up silently (no RETRYING of Yaci's making), and the
     * side attempt starts at once, with the deadline and attempt count carried on. Off when the next range starts.
     */
    void sideConnectionOnly(boolean on) {
        sideOnly = on;
        if (!on) {
            fetchAhead();
            return;
        }
        WaitingBlock waiting = front;
        //a pending retry is replaced by the next numbered attempt; an attempt in flight is handed over as it is
        boolean retryPending = waiting != null && waiting.fetch == WaitingBlock.Fetch.RETRY_PAUSE;
        for (WaitingBlock each : blocks)
            if (each.fetch == WaitingBlock.Fetch.RETRY_PAUSE
                    || each.fetch == WaitingBlock.Fetch.FETCHING && !each.attempt.side)
                to(each, WaitingBlock.Fetch.QUEUED, null);
        if (waiting != null && waiting.fetch == WaitingBlock.Fetch.QUEUED) {
            if (retryPending)
                waiting.attempts++;
            sideAttempt(waiting);
        }
    }

    /**
     * The connection policy gave up: no connection will come. Every waiting block expires as it reaches the front,
     * the front at once; once none is left, or a halt discarded the rest, {@code end} ends the start.
     */
    void policyGaveUp(Runnable end) {
        if (retired) {
            end.run();
            return;
        }
        whenNoneLeft = end;
        for (WaitingBlock waiting : blocks) //a late result must not change an outcome S3 prescribes
            if (waiting.fetch == WaitingBlock.Fetch.FETCHING || waiting.fetch == WaitingBlock.Fetch.RETRY_PAUSE)
                to(waiting, WaitingBlock.Fetch.QUEUED, null);
        WaitingBlock waiting = front;
        if (waiting != null)
            expire(waiting);
        endIfNoneLeft();
    }

    /** Retirement's first step, from {@code stop()} itself, on any thread: side attempts open nothing from now on. */
    void cancel() {
        synchronized (dialLock) { //no side dial is admitted from here on (AttemptDeadline.admitDial)
            cancelled.complete(null);
        }
    }

    /** The start retired: nothing more is fetched; written requests keep their credit to settlement. Once. */
    void retire() {
        if (retired)
            return;
        cancel();
        retired = true;
        blocks.forEach(waiting -> to(waiting, WaitingBlock.Fetch.DONE, null));
        blocks.clear();
        front = null;
        whenFrontDecided.clear();
        whenNoneLeft = null;
        queue.cancelWait(this);
        queue.cancelWait(txsRoom);
    }

    /** True while the front is a certifying block whose outcome is not decided. */
    boolean frontPending() {
        WaitingBlock waiting = front;
        return waiting != null && waiting.state == WaitingBlock.State.WAITING;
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

    // ---- the one place a fetch state changes ----

    /** {@code waiting} goes to {@code next}: what its current state held ends first. */
    private void to(WaitingBlock waiting, WaitingBlock.Fetch next, Attempt attempt) {
        if (waiting.cancelPause != null) {
            waiting.cancelPause.run();
            waiting.cancelPause = null;
        }
        Attempt previous = waiting.attempt;
        if (previous != null) {
            previous.live = false;
            synchronized (dialLock) { //its side worker dials nothing from here on
                previous.givenUp.complete(null);
            }
            if (previous.txsGrant != null && !previous.txsGrant.isDone())
                previous.txsGrant.completeExceptionally(new CancellationException("The attempt was given up"));
        }
        if (next == WaitingBlock.Fetch.DONE && waiting.cancelDeadline != null) {
            waiting.cancelDeadline.run(); //a pending timer would keep the delivered block alive for its budget
            waiting.cancelDeadline = null;
        }
        waiting.attempt = attempt;
        waiting.fetch = next;
    }

    /** QUEUED or RETRY_PAUSE → FETCHING with a new attempt. */
    private Attempt begin(WaitingBlock waiting, boolean ahead, boolean side) {
        if (waiting.fetch != WaitingBlock.Fetch.QUEUED && waiting.fetch != WaitingBlock.Fetch.RETRY_PAUSE)
            throw new IllegalStateException(waiting + " cannot start an attempt from " + waiting.fetch);
        Attempt attempt = new Attempt(waiting, ahead, side);
        to(waiting, WaitingBlock.Fetch.FETCHING, attempt);
        return attempt;
    }

    // ---- the front ----

    private void reachedFront(WaitingBlock waiting) {
        if (retired || waiting.state != WaitingBlock.State.WAITING || waiting.fetch == WaitingBlock.Fetch.DONE)
            return;
        front = waiting;
        waiting.frontSinceNanos = System.nanoTime();
        if (whenNoneLeft != null || remainingNanos(waiting) <= 0) { //no connection will come, or already due
            expire(waiting); //before any attempt starts: nothing is requested after the deadline
            return;
        }
        waiting.cancelDeadline = loop.schedule(() -> deadlineDue(waiting), millisUntil(waiting));
        if (waiting.fetch == WaitingBlock.Fetch.FETCHING) { //fetched ahead: that fetch is its first attempt
            waiting.attempts = 1;
            grantTxs(); //a transaction stage waiting for prefetch credit is the front's now: always granted
            return;
        }
        attempt(waiting);
    }

    /** The front's next attempt: only from QUEUED or RETRY_PAUSE. */
    private void attempt(WaitingBlock waiting) {
        if (retired || front != waiting || waiting.state != WaitingBlock.State.WAITING
                || waiting.fetch != WaitingBlock.Fetch.QUEUED && waiting.fetch != WaitingBlock.Fetch.RETRY_PAUSE)
            return;
        waiting.attempts++;
        if (waiting.attempts > 1)
            isolated = true; //the front's second attempt or later (D3)
        startAtFront(waiting);
    }

    /** The front's fetch: on the main connection, else over the side connection; QUEUED while there is none. */
    private void startAtFront(WaitingBlock waiting) {
        // Check before the missing-parent fallback, which would otherwise dial another socket to this peer.
        Main state = main.state();
        if (!assembler.skipsUnavailable() && state == Main.NO_LEIOS_FETCH) {
            waiting.lastReason = main.noLeiosFetch();
            expire(waiting);
            return;
        }
        EbAnnouncementCache.Announced parent = announcedParent(waiting);
        if (sideOnly || parent == null) {
            sideAttempt(waiting);
            return;
        }
        switch (state) {
            case NO_CONNECTION -> {
                to(waiting, WaitingBlock.Fetch.QUEUED, null); //tries when one is accepted
                return;
            }
            case NO_LEIOS_FETCH -> {
                Attempt attempt = begin(waiting, false, false);
                String reason = "LeiosFetch is not available on this connection: " + main.noLeiosFetch();
                loop.execute(() -> finished(attempt, null, new IllegalStateException(reason))); //no recursion
                return;
            }
            default -> {
            }
        }
        long ebBytes = LeiosFetchEndorserBlocks.requestBytes(parent.announcement());
        if (queue.reserveFront(ebBytes) != DeliveryQueue.Grant.GRANTED)
            return; //stopped: the block is cancelled
        frontStarted++;
        fetchOnMain(waiting, parent, ebBytes, false);
    }

    /** A failed attempt at the front: RETRYING in front of it, then another attempt after the pause. */
    private void failedAtFront(WaitingBlock waiting, String reason, Throwable failure) {
        waiting.lastReason = reason;
        HeaderBody header = waiting.header();
        if (!reason.equals(lastLogged))
            log.warn("Block {} (slot {}): attempt {} to get the endorser block failed: {}", header.getBlockNumber(),
                    header.getSlot(), waiting.attempts, reason, failure);
        lastLogged = reason;
        if (remainingNanos(waiting) <= 0 || !queue.retrying(waiting, assembler.event(header, reason, waiting.attempts,
                Outcome.RETRYING))) {
            expire(waiting); //its budget ran out (or its outcome is already decided)
            return;
        }
        to(waiting, WaitingBlock.Fetch.RETRY_PAUSE, null);
        waiting.cancelPause = loop.schedule(() -> {
            waiting.cancelPause = null;
            attempt(waiting);
        }, Math.min(assembler.pauseMillis(), millisUntil(waiting)));
    }

    /** The front's deadline timer: it expires the block once the deadline the queue's commit rule uses has passed. */
    private void deadlineDue(WaitingBlock waiting) {
        if (!retired && front == waiting && remainingNanos(waiting) > 0) { //not yet, to the nanosecond: once more
            waiting.cancelDeadline = loop.schedule(() -> deadlineDue(waiting), millisUntil(waiting));
            return;
        }
        expire(waiting);
    }

    /** The front's budget ran out, or no connection will come: exactly one terminal outcome, unless decided. */
    private void expire(WaitingBlock waiting) {
        if (retired || front != waiting)
            return;
        if (waiting.state != WaitingBlock.State.WAITING) { //decided by the queue itself (a stop)
            decided(waiting);
            return;
        }
        to(waiting, WaitingBlock.Fetch.QUEUED, null); //its attempt is given up: its requests keep credit to settlement
        if (whenNoneLeft != null)
            waiting.lastReason = "the connection policy gave up: no connection will come";
        boolean skip = assembler.skipsUnavailable();
        EndorserBlockUnavailableEvent event = assembler.event(waiting.header(), waiting.lastReason,
                waiting.attempts, skip ? Outcome.DELIVERED_WITHOUT_EB_TXS : Outcome.SYNC_HALTED);
        if (skip)
            queue.expire(waiting, true, event);
        else
            assembler.haltAtQueueFront(event, () -> queue.expire(waiting, false, event));
        decided(waiting);
    }

    /** {@code waiting}'s outcome is decided: DONE; if it was the front, the next block may become it. */
    private void decided(WaitingBlock waiting) {
        to(waiting, WaitingBlock.Fetch.DONE, null);
        blocks.remove(waiting);
        if (front == waiting) {
            frontWaitNanos += System.nanoTime() - waiting.frontSinceNanos;
            front = null;
            isolated = false;
            lastLogged = null;
            List<Runnable> tasks = new ArrayList<>(whenFrontDecided);
            whenFrontDecided.clear();
            tasks.forEach(Runnable::run);
        }
        if (retired)
            return;
        prune();
        grantTxs();
        fetchAhead();
        endIfNoneLeft();
    }

    /** Blocks the queue decided itself (a stop, or a halt before them) are DONE. */
    private void prune() {
        blocks.removeIf(waiting -> {
            if (waiting.state == WaitingBlock.State.WAITING)
                return false;
            to(waiting, WaitingBlock.Fetch.DONE, null);
            return true;
        });
    }

    /** After the policy gave up: ends the start once no waiting block is left. */
    private void endIfNoneLeft() {
        if (whenNoneLeft == null || retired)
            return;
        prune();
        if (!blocks.isEmpty())
            return; //each expires as it reaches the front
        Runnable end = whenNoneLeft;
        whenNoneLeft = null;
        end.run();
    }

    // ---- ahead ----

    /** Starts fetches ahead of the front, in queue order, while there is credit and nothing isolates the front. */
    private void fetchAhead() {
        if (isolated || sideOnly || retired || whenNoneLeft != null || !queue.prefetches())
            return; //at a share of 0 nothing goes ahead: no scan
        for (int i = 0; i < blocks.size(); i++) { //starting a fetch only posts its result: the list stays as it is
            WaitingBlock waiting = blocks.get(i);
            //atFront: its front notification is pending, the front decides it now; frontOnly blocks stay in the scan,
            //skipped at once (pathologically oversized EBs; a cursor is not worth it)
            if (waiting == front || waiting.atFront || waiting.fetch != WaitingBlock.Fetch.QUEUED || waiting.frontOnly
                    || waiting.state != WaitingBlock.State.WAITING)
                continue;
            if (startAhead(waiting) == Ahead.NOT_NOW)
                return; //no connection, or no credit: woken when there is
        }
    }

    /** QUEUED → FETCHING ahead of the front, if the main connection and the prefetch part admit it now. */
    private Ahead startAhead(WaitingBlock waiting) {
        EbAnnouncementCache.Announced parent = announcedParent(waiting);
        if (parent == null) {
            waiting.frontOnly = true; //only the front goes to the side connection
            return Ahead.PASSED;
        }
        if (main.state() != Main.READY)
            return Ahead.NOT_NOW;
        long ebBytes = LeiosFetchEndorserBlocks.requestBytes(parent.announcement());
        switch (queue.reservePrefetch(ebBytes, this, () -> loop.execute(this::fetchAhead))) {
            case GRANTED -> {
            }
            case TOO_LARGE -> {
                waiting.frontOnly = true; //larger than the whole prefetch part: fetched when it reaches the front
                return Ahead.PASSED;
            }
            default -> {
                return Ahead.NOT_NOW; //WAIT (woken when there is room), or CLOSED
            }
        }
        aheadStarted++;
        fetchOnMain(waiting, parent, ebBytes, true);
        return Ahead.STARTED;
    }

    // ---- attempts ----

    /** An attempt over LeiosFetch on the main connection; its EB request's credit is reserved. */
    private void fetchOnMain(WaitingBlock waiting, EbAnnouncementCache.Announced parent, long ebBytes, boolean ahead) {
        Attempt attempt = begin(waiting, ahead, false);
        attempt.ebBytes = ebBytes;
        LeiosFetchEndorserBlocks.Credit ebCredit = new LeiosFetchEndorserBlocks.Credit(queue, ebBytes);
        CompletableFuture<LeiosFetchEndorserBlocks.Resolved> result;
        try {
            result = main.fetch(waiting.block, parent, ebCredit, txsCredits(attempt), isolated && !ahead,
                    () -> wanted(attempt));
        } catch (Throwable e) { //any exceptional exit gives the credit back
            ebCredit.used();
            result = CompletableFuture.failedFuture(e);
        }
        result.whenComplete((resolved, failure) -> onLoop.execute(() -> finished(attempt, resolved, failure)));
    }

    /**
     * Asked before each request of {@code attempt} is written, on the loop or the connection's thread: still wanted,
     * the start not stopped, its front deadline not passed, and no other block isolated at the front.
     */
    private boolean wanted(Attempt attempt) {
        WaitingBlock block = attempt.block;
        boolean due = block.atFront && System.nanoTime() - block.deadlineNanos >= 0; //atFront first: it publishes
        return attempt.live && !cancelled.isDone() && !due && (!isolated || block == front);
    }

    /** The transactions' credit of {@code attempt}: the EB's referenced bytes and K for each transaction. */
    private LeiosFetchEndorserBlocks.Credits txsCredits(Attempt attempt) {
        return (bytes, transactions) -> {
            CompletableFuture<LeiosFetchEndorserBlocks.Credit> granted = new CompletableFuture<>();
            if (!attempt.live) {
                granted.completeExceptionally(new CancellationException("The attempt was given up"));
                return granted;
            }
            attempt.txsBytes = bytes + DeliveryQueue.HEAP_BYTES_PER_TRANSACTION * transactions;
            attempt.txsGrant = granted;
            //granted on a later turn of the loop, once the stage attached its requests: they go out in queue order
            if (!loop.execute(this::grantTxs))
                granted.completeExceptionally(new CancellationException("The start has ended"));
            return granted;
        };
    }

    /**
     * Grants transaction credit in queue order: the front's always; ahead, within the prefetch part, none past a
     * refusal, and none while an earlier block's attempt has yet to ask (its EB is still being fetched or checked).
     */
    private void grantTxs() {
        if (retired)
            return;
        for (WaitingBlock waiting : blocks) {
            Attempt attempt = waiting.attempt;
            if (waiting.fetch != WaitingBlock.Fetch.FETCHING || attempt.side)
                continue;
            if (attempt.txsGrant == null)
                return; //it asks in its turn: the later ones follow it
            if (attempt.txsGrant.isDone())
                continue;
            DeliveryQueue.Grant grant = waiting == front ? queue.reserveFront(attempt.txsBytes)
                    : queue.reservePrefetch(attempt.txsBytes, attempt.ebBytes, txsRoom,
                    () -> loop.execute(this::grantTxs));
            switch (grant) {
                case GRANTED -> attempt.txsGrant.complete(new LeiosFetchEndorserBlocks.Credit(queue,
                        attempt.txsBytes));
                case CLOSED -> attempt.txsGrant.completeExceptionally(
                        new CancellationException("The start was stopped"));
                case TOO_LARGE -> {
                    //beside its own EB it can never fit ahead: granted at the front; it waits for no room
                }
                default -> {
                    return; //WAIT: the later ones wait behind it
                }
            }
        }
        queue.cancelWait(txsRoom);
    }

    /** D4c, or a parent D4b did not find: the front completes over the side connection, off the loop. */
    private void sideAttempt(WaitingBlock waiting) {
        Attempt attempt = begin(waiting, false, true);
        //ends with the start, or as soon as this attempt is given up (a skip, a halt, a retire)
        AttemptDeadline deadline = new AttemptDeadline(waiting.deadlineNanos,
                CompletableFuture.anyOf(cancelled, attempt.givenUp), dialLock);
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
        WaitingBlock waiting = attempt.block;
        if (retired || waiting.attempt != attempt || waiting.state != WaitingBlock.State.WAITING) {
            if (resolved != null && resolved.credit() != null)
                resolved.credit().used();
            if (!retired) {
                prune();
                grantTxs(); //a later block may have waited for this one's turn
            }
            return;
        }
        if (failure == null) {
            boolean committed = queue.commit(waiting, resolved.block(), resolved.transactions(),
                    resolved.transactionBytes(), resolved.transactionCount());
            if (resolved.credit() != null)
                resolved.credit().used(); //moved into the entry, or dropped
            if (committed || waiting.state != WaitingBlock.State.WAITING)
                decided(waiting);
            else if (waiting == front)
                expire(waiting); //the deadline beat the result: the timer may not have run yet
            else
                to(waiting, WaitingBlock.Fetch.QUEUED, null); //not committed ahead: fetched again later
            return;
        }
        String reason = reasonOf(failure);
        if (waiting != front) { //fetched ahead: internal, tried again later
            aheadFailed++;
            if (log.isDebugEnabled())
                log.debug("A fetch ahead for {} failed: {}", waiting, reason);
            to(waiting, WaitingBlock.Fetch.QUEUED, null);
            grantTxs();
            return;
        }
        if (attempt.ahead) { //its fetch ahead failed: the front starts afresh, with no callback
            to(waiting, WaitingBlock.Fetch.QUEUED, null);
            waiting.attempts = 0;
            attempt(waiting);
            return;
        }
        failedAtFront(waiting, reason, failure);
    }

    /** The parent's announcement, if this start read the parent and it announced an EB; else null. */
    private EbAnnouncementCache.Announced announcedParent(WaitingBlock waiting) {
        EbAnnouncementCache.Announced parent = cache.get(waiting.header().getPrevHash());
        return parent != null && parent.announcement() != null && parent.announcement().getHash() != null
                ? parent : null;
    }

    /** The time left before the front's deadline, as the queue's commit rule decides it. */
    private static long remainingNanos(WaitingBlock waiting) {
        return waiting.deadlineNanos - System.nanoTime();
    }

    /** {@link #remainingNanos} in milliseconds, a positive remainder rounded up: a timer never fires early. */
    private static long millisUntil(WaitingBlock waiting) {
        long nanos = remainingNanos(waiting);
        return nanos <= 0 ? 0 : (nanos + 999_999) / 1_000_000;
    }

    private static String reasonOf(Throwable failure) {
        Throwable cause = failure;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null)
            cause = cause.getCause();
        return cause.getMessage() != null ? cause.getMessage() : cause.toString();
    }
}
