package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.byron.ByronBlockHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent;
import lombok.extern.slf4j.Slf4j;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * The in-order delivery queue of one windowed range start (ADR 0018 D2), at the application listener's end
 * ({@link SyncControl} puts it there for {@link BlockRangeSync} with {@link LeiosConfig#isOneConnection()} on).
 * Protocol threads only enqueue, and never wait here; the queue's one drain calls the listener.
 * <ul>
 *   <li><b>Queue.</b> Every callback is an entry, in the order received: blocks, and every other callback as a
 *       marker. One drain at a time delivers from the front, on a delivery thread, never on a protocol loop. With
 *       nothing waiting an entry is delivered at once (the fast path). A drain run delivers one quantum (64 entries
 *       or 50 ms), then goes to the back of the pool's queue. The pool has 64 threads, shared by every start: 64
 *       callbacks blocked at once, on distinct listeners, hold all of them, and other starts' drains wait.</li>
 *   <li><b>The gate</b> (D1, "across starts that share a listener"; C1, V5). Windowed starts that share an
 *       application listener (by identity) take turns: a drain enters only while no other start's callback runs
 *       there; otherwise it waits its turn, first come first served, and is rescheduled when the turn is kept for
 *       it. A drain with a waiter behind it hands over after one entry. Nothing waits on the gate.</li>
 *   <li><b>Closure</b> (I-Stop, D1 "Halt"): one state, under the queue's lock, decides both what enters and what is
 *       delivered. {@link #close()} (stop or replacement): no ordinary entry enters or is delivered from then on,
 *       and the backlog goes at once. {@link #haltAtCurrentPosition()}: what was queued up to and including the
 *       halt's report is still delivered, nothing later enters. An explicit close wins over a halt, also a late
 *       one. Two callbacks pass: a close's {@code onDisconnect} (never after a halt: a halted start delivers
 *       nothing after its {@code SYNC_HALTED} report), and an admitted block's {@code onParsingError} (part of the
 *       same entry).</li>
 *   <li><b>Listener throwables.</b> A block's exception becomes its {@code onParsingError}, in its place, with the
 *       block's original bytes. A marker's exception goes to the start's error handling. An {@code Error}
 *       closes delivery and retires the start before any later entry can be delivered.</li>
 *   <li><b>Credit</b> (D5, staged). Each entry is charged what it retains: its wire bytes, plus
 *       {@link #HEAP_BYTES_PER_TRANSACTION} of heap for each transaction (so the budget bounds heap). The budget has
 *       two parts, fixed at start, and neither takes the other's room: the <i>prefetch part</i>
 *       ({@code prefetchBudgetPercent}) holds endorser blocks: EB requests, EB transaction stages, and a completed
 *       block's EB transactions until it is delivered; the <i>window part</i>, the rest, holds windows, headers,
 *       anchors and the blocks they queued. A request reserves its credit first ({@link #reserve},
 *       {@link #reservePrefetch}): if refused, the same step registers its wake-up, one per owner, run once that
 *       much credit can be had in its part. A prefetch request larger than its whole part is refused for good
 *       ({@code TOO_LARGE}, no wait): its block is fetched when it reaches the front. The front's own fetch is always
 *       admitted, as are anchors and the header stage: they may overshoot their part. Nothing waits.</li>
 *   <li><b>Direct delivery</b> (D4c): once drained, D4c switches delivery to direct in the same step that checks
 *       the drain ({@link #deliverDirectlyIfDrained()}): synchronously, on the calling thread, as today's path.</li>
 * </ul>
 * <b>Explicit facts.</b> A windowed range's client calls {@link #block}, {@link #batchDone(Object)},
 * {@link #noBlockFound(Object, Point, Point)} and {@link #disconnect} with what the listener interface has no room
 * for: a block's bytes as received, the range a terminal callback ends, whether an {@code onDisconnect} is a close,
 * and whether it is a start-up notification to deliver at once. The {@link BlockChainDataListener} methods serve D4c's
 * direct path ({@code CompleteBlockAssembler} in front) and the other markers.
 * <p>
 * <b>Waiting blocks</b> (D2, phase 3): a certifying block of a windowed range is queued before its EB is had
 * ({@link #waitFor}). The drain stops at it while it waits; when it first gets to the front its budget starts, and
 * {@link WaitingBlocks} is told. Its outcome is decided once, here, under this queue's lock: {@link #commit} (its EB
 * arrived, before its deadline and any stop), {@link #retrying} (a report in front of it), or {@link #expire} (skip:
 * the report, then the block as received; halt: the report, then nothing). A stop cancels it.
 */
@Slf4j
final class DeliveryQueue implements BlockChainDataListener {
    /** Runs drains: at most one per queue at a time, at most 64 at once. Threads go when idle. */
    private static final ThreadPoolExecutor DRAINS = new ThreadPoolExecutor(64, 64, 60, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), task -> {
        Thread thread = new Thread(task, "yaci-delivery");
        thread.setDaemon(true);
        return thread;
    });

    static {
        DRAINS.allowCoreThreadTimeOut(true);
    }


    /** A drain run delivers at most this many entries, or for this long, then resubmits itself. */
    private static final int QUANTUM_ENTRIES = 64;
    private static final long QUANTUM_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    private enum Kind {BLOCK, TERMINAL, MARKER}

    private enum Closure {OPEN, HALTED, CLOSED}

    /**
     * K (D5): the heap a queued transaction is charged beyond its wire bytes. Measured on Musashi: about 2.8 kB of heap
     * per transaction after mapping (the decoded body, witnesses, auxiliary data and the listener's transaction view).
     */
    static final long HEAP_BYTES_PER_TRANSACTION = 3_000;

    /**
     * The answer to a request for credit or for direct delivery: {@code GRANTED}; {@code WAIT}, not now (a wake-up
     * is arranged); {@code TOO_LARGE}, a prefetch larger than the whole prefetch part, never ahead of the front (no
     * wait is registered); {@code CLOSED}, never: the start is stopped, replaced or halted, so nothing is written and
     * no wait is registered.
     */
    enum Grant {GRANTED, WAIT, TOO_LARGE, CLOSED}

    /**
     * One callback, in order. {@code passesRetirement}: a close's {@code onDisconnect}; {@code ends}: the range a
     * terminal callback ends.
     */
    private record Entry(long seq, Kind kind, long bytes, boolean passesRetirement, Object ends, Runnable callback,
                         WaitingBlock waiting) {
    }

    /**
     * A request refused credit: woken once {@code bytes} fit its part (the prefetch part if {@code prefetch}, else the
     * window part). One per {@code owner}: a refused owner asking again replaces its wait.
     */
    private record RoomWait(Object owner, long bytes, boolean prefetch, Runnable task) {
    }

    private final BlockChainDataListener listener;
    /** The prefetch part of the budget (D5 "prefetch"): endorser blocks, ahead of the front and queued. */
    private final long prefetchBudget;
    /** The window part: the rest of the budget, for windows, headers, anchors and the blocks they queued. */
    private final long windowBudget;
    private final Gate gate;
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private long nextSeq;
    /** Whether entries are still admitted: {@link #haltAtCurrentPosition()} and {@link #close()} move it, once. */
    private Closure closure = Closure.OPEN;
    /** {@code HALTED}: the last entry still delivered (its {@code SYNC_HALTED} report). */
    private long haltedAfter = -1;
    /** Once halted, also after a later close: nothing is delivered after the halt's report, not even a close. */
    private boolean wasHalted;
    /** The prefetch part held: EB requests and transaction stages reserved, and completed blocks' EB transactions. */
    private long prefetchCharged;
    /** The window part held: queued entries' bytes, and windows, headers and anchors reserved. */
    private long windowCharged;
    /** The part of {@link #windowCharged} held by fixed reservations ({@link #reserveFixed}). */
    private long fixedCharged;
    /** Set once a release was larger than what was charged: logged once (accounting is then off). */
    private boolean underflowLogged;
    /** Requests refused credit, in order: each is woken once its own size fits. */
    private final ArrayDeque<RoomWait> roomWaits = new ArrayDeque<>();
    /** Told when a waiting certifying block reaches the front (its budget starts then). */
    private volatile Consumer<WaitingBlock> frontReached = waiting -> {
    };
    private boolean scheduled;
    private Runnable onDrained;
    private volatile boolean direct;
    /** The thread inside a callback of this queue, and the range its terminal callback ends, while it runs. */
    private volatile Thread callbackThread;
    private volatile Object runningTerminal;
    /** When the last callback returned: the stall watchdog does not count listener time (D3). */
    private volatile long lastCallbackEndNanos = System.nanoTime();
    private volatile Consumer<Object> afterTerminal = ended -> {
    };
    private volatile Consumer<Throwable> listenerFailure = e -> log.warn("A listener callback failed", e);
    private final AtomicLong drainRuns = new AtomicLong();
    /** Runs between a direct entry's admission and its delivery; tests put a barrier there. */
    volatile Runnable afterDirectAdmission = () -> {
    };
    /** Runs the gate's idle notification of an ended drain; tests put a barrier before it. */
    volatile Consumer<Runnable> idleHook = Runnable::run;

    /**
     * @param budget          the credit: queued and reserved bytes up to which requests are admitted (D5)
     * @param prefetchPercent the prefetch part of {@code budget}, in percent: endorser blocks ahead of the front and
     *                        queued; the rest is the window part
     */
    DeliveryQueue(BlockChainDataListener listener, long budget, int prefetchPercent) {
        if (budget < 1 || prefetchPercent < 0 || prefetchPercent > 100)
            throw new IllegalArgumentException("A delivery budget of " + budget + " with a prefetch part of "
                    + prefetchPercent + "%");
        this.listener = listener;
        this.prefetchBudget = prefetchPart(budget, prefetchPercent);
        this.windowBudget = budget - prefetchBudget;
        this.gate = Gate.of(listener);
    }

    /** The prefetch part of {@code budget}: {@code percent} of it, rounded down once, overflow-safe. */
    static long prefetchPart(long budget, int percent) {
        return budget / 100 * percent + budget % 100 * percent / 100;
    }

    /** False at a share of 0: nothing is ever fetched ahead, so there is nothing to look for. */
    boolean prefetches() {
        return prefetchBudget > 0;
    }

    // ---- a windowed range's callbacks, with the facts the listener interface has no room for ----

    /**
     * A block of the range, with its bytes as received: its entry holds them and K bytes for each of its
     * transactions (D5), and a listener exception becomes its {@code onParsingError} with these bytes, in its place.
     */
    void block(Era era, Block block, List<Transaction> transactions, byte[] bytes) {
        Long blockNumber = block.getHeader().getHeaderBody().getBlockNumber();
        enqueueBlock(blockNumber, bytes, transactions.size(), () -> listener.onBlock(era, block, transactions));
    }

    void byronBlock(ByronMainBlock block, byte[] bytes) {
        enqueueBlock(null, bytes, byronTransactions(block), () -> listener.onByronBlock(block));
    }

    /** A Byron main block's transactions, charged as any (an epoch-boundary block has none). */
    private static int byronTransactions(ByronMainBlock block) {
        return block.getBody() != null && block.getBody().getTxPayload() != null
                ? block.getBody().getTxPayload().size() : 0;
    }

    void byronEbBlock(ByronEbBlock block, byte[] bytes) {
        enqueueBlock(null, bytes, 0, () -> listener.onByronEbBlock(block));
    }

    /** The range's last callback, {@code batchDone}: {@code range} is the range it ends. */
    void batchDone(Object range) {
        terminal(range, listener::batchDone);
    }

    /** As {@link #batchDone(Object)}, for {@code noBlockFound}. */
    void noBlockFound(Object range, Point from, Point to) {
        terminal(range, () -> listener.noBlockFound(from, to));
    }

    /**
     * An {@code onDisconnect}. {@code close}: a connection closed, which passes retirement (I-Stop). {@code atOnce}:
     * a start-up notification on the starting thread, delivered at once and ungated, as today (D1).
     */
    void disconnect(boolean close, boolean atOnce) {
        enqueue(Kind.MARKER, 0, close, null, atOnce, () -> {
            try {
                listener.onDisconnect();
            } catch (Exception e) {
                listenerFailure.accept(e);
            }
        });
    }

    // ---- what the start's client uses ----

    /** Called after each terminal callback returned (or was skipped), with the range it ended. */
    void afterTerminal(Consumer<Object> hook) {
        this.afterTerminal = hook;
    }

    /** Reports ordinary marker exceptions and fatal delivery failures to the owning start. */
    void listenerFailure(Consumer<Throwable> sink) {
        this.listenerFailure = sink;
    }

    /** True if the caller is inside the {@code batchDone} or {@code noBlockFound} that ends {@code range}. */
    boolean inTerminalCallbackOf(Object range) {
        return range != null && Thread.currentThread() == callbackThread && runningTerminal == range;
    }

    /**
     * Reserves {@code bytes} of the window part for a window (D5), or, in the same step, registers {@code whenRoom}
     * to run once that much can be had. Granted within the window part, or when nothing is queued or reserved there
     * but the header stage (a range's own oversized window). One wait per {@code owner}: asking again replaces it.
     * Never waits.
     */
    synchronized Grant reserve(long bytes, Object owner, Runnable whenRoom) {
        if (closure != Closure.OPEN)
            return Grant.CLOSED;
        if (fitsWindow(bytes)) {
            windowCharged = Math.addExact(windowCharged, bytes);
            return Grant.GRANTED;
        }
        await(new RoomWait(owner, bytes, false, whenRoom));
        return Grant.WAIT;
    }

    /** Drops {@code owner}'s wait for credit, if any: it got its credit another way, or no longer needs it. */
    synchronized void cancelWait(Object owner) {
        roomWaits.removeIf(wait -> wait.owner() == owner);
    }

    /** Under the lock: {@code wait} replaces its owner's earlier one, if any. */
    private void await(RoomWait wait) {
        roomWaits.removeIf(earlier -> earlier.owner() == wait.owner());
        roomWaits.add(wait);
    }

    /**
     * As {@link #reserve}, in the prefetch part, for an EB stage ahead of the front (D5 "prefetch"). {@code TOO_LARGE}
     * if {@code bytes} exceed the whole part (always at a share of 0): no wait is registered, and the block is fetched
     * when it reaches the front. Released with {@link #releasePrefetch}.
     */
    synchronized Grant reservePrefetch(long bytes, Object owner, Runnable whenRoom) {
        return reservePrefetch(bytes, 0, owner, whenRoom);
    }

    /**
     * As {@link #reservePrefetch(long, Object, Runnable)} for a stage whose own earlier stage holds {@code held} of the
     * part until this one ends: {@code TOO_LARGE} if both cannot fit the whole part, as no release could admit it.
     */
    synchronized Grant reservePrefetch(long bytes, long held, Object owner, Runnable whenRoom) {
        if (closure != Closure.OPEN)
            return Grant.CLOSED;
        if (bytes > prefetchBudget - Math.min(held, prefetchBudget))
            return Grant.TOO_LARGE;
        if (fitsPrefetch(bytes)) {
            prefetchCharged = Math.addExact(prefetchCharged, bytes);
            return Grant.GRANTED;
        }
        await(new RoomWait(owner, bytes, true, whenRoom));
        return Grant.WAIT;
    }

    /**
     * The front block's own EB stages, in the prefetch part: always admitted while the queue is open (D5), so the
     * front can free the budget. Released with {@link #releasePrefetch}.
     */
    synchronized Grant reserveFront(long bytes) {
        if (closure != Closure.OPEN)
            return Grant.CLOSED;
        prefetchCharged = Math.addExact(prefetchCharged, bytes);
        return Grant.GRANTED;
    }

    /** An anchor's body (D5, singleton fetches), in the window part: always admitted while the queue is open. */
    synchronized Grant reserveAnchor(long bytes) {
        if (closure != Closure.OPEN)
            return Grant.CLOSED;
        windowCharged = Math.addExact(windowCharged, bytes);
        return Grant.GRANTED;
    }

    /**
     * A fixed reservation held while a range runs, its header stage (D5), in the window part: always granted while
     * open, and not counted against the one oversized window an otherwise empty queue admits, so it cannot hold back
     * a range's own window. Released with {@link #releaseFixed}.
     */
    synchronized Grant reserveFixed(long bytes) {
        if (closure != Closure.OPEN)
            return Grant.CLOSED;
        windowCharged = Math.addExact(windowCharged, bytes);
        fixedCharged = Math.addExact(fixedCharged, bytes);
        return Grant.GRANTED;
    }

    void releaseFixed(long bytes) {
        synchronized (this) {
            fixedCharged = subtract(fixedCharged, bytes, "fixed reservation");
        }
        release(bytes);
    }

    /** Returns window-part credit: its request was answered, or abandoned. */
    void release(long bytes) {
        List<Runnable> room;
        synchronized (this) {
            windowCharged = subtract(windowCharged, bytes, "window credit");
            room = takeRoomTasks();
        }
        room.forEach(DeliveryQueue::runQuietly);
    }

    /** Returns prefetch-part credit: an EB stage settled, or its data moved into its block's entry. */
    void releasePrefetch(long bytes) {
        List<Runnable> room;
        synchronized (this) {
            prefetchCharged = subtract(prefetchCharged, bytes, "prefetch credit");
            room = takeRoomTasks();
        }
        room.forEach(DeliveryQueue::runQuietly);
    }

    /** Where the start learns that a waiting certifying block reached the front (on the delivery thread). */
    void onFrontReached(Consumer<WaitingBlock> hook) {
        this.frontReached = hook;
    }

    /**
     * Queues a certifying block that waits for its EB (D2), with its bytes as received: charged now as for any block,
     * and kept for a skip-mode delivery or an {@code onParsingError}.
     */
    void waitFor(WaitingBlock waiting, byte[] bytes) {
        waiting.bytes = bytes;
        Runnable callback = blockCallback(waiting.header().getBlockNumber(), bytes, () -> {
            if (waiting.state == WaitingBlock.State.READY)
                listener.onBlock(waiting.era, waiting.complete, waiting.completeTransactions);
            else if (waiting.state == WaitingBlock.State.SKIPPED)
                listener.onBlock(waiting.era, waiting.block, waiting.transactions); //as received
        });
        long charge = charge(bytes, waiting.transactions.size());
        synchronized (this) {
            if (closure != Closure.OPEN) {
                waiting.state = WaitingBlock.State.CANCELLED;
                return;
            }
            entries.add(new Entry(nextSeq++, Kind.BLOCK, charge, false, null, callback, waiting));
            windowCharged = Math.addExact(windowCharged, charge);
        }
        schedule();
    }

    /**
     * The commit rule (D2) for success: {@code waiting} gets its complete block, unless its outcome is already
     * decided, the start was stopped, or its budget at the front ran out (a late success loses to the deadline). Its
     * entry then holds the EB transactions' bytes and K bytes for each of them too (D5).
     *
     * @return true if committed: the caller hands its fetch credit over to the entry
     */
    boolean commit(WaitingBlock waiting, Block complete, List<Transaction> transactions, long endorserBlockBytes,
                   int endorserTransactions) {
        synchronized (this) {
            if (waiting.state != WaitingBlock.State.WAITING || closure != Closure.OPEN
                    || waiting.atFront && System.nanoTime() - waiting.deadlineNanos >= 0)
                return false;
            waiting.complete = complete;
            waiting.completeTransactions = transactions;
            waiting.transactions = null; //as received: kept for a skip only
            waiting.endorserBlockBytes = endorserBlockBytes + HEAP_BYTES_PER_TRANSACTION * endorserTransactions;
            prefetchCharged = Math.addExact(prefetchCharged, waiting.endorserBlockBytes); //until it is delivered
            waiting.state = WaitingBlock.State.READY;
        }
        schedule();
        return true;
    }

    /**
     * A failed attempt at the front, with time left: its {@code RETRYING} report is delivered in front of the block
     * (ADR 0017 D4: only at the front).
     *
     * @return false if the block's outcome is already decided, or its budget ran out
     */
    boolean retrying(WaitingBlock waiting, EndorserBlockUnavailableEvent report) {
        synchronized (this) {
            if (!decidable(waiting) || System.nanoTime() - waiting.deadlineNanos >= 0)
                return false;
            insertBefore(waiting, reportEntry(report));
        }
        schedule();
        return true;
    }

    /**
     * The budget ran out at the front: exactly one terminal outcome, unless already decided. Skip: the report, then
     * the block as received. Halt: the report, and nothing after it (the halt's position).
     *
     * @return true if this decided the outcome
     */
    boolean expire(WaitingBlock waiting, boolean skip, EndorserBlockUnavailableEvent report) {
        synchronized (this) {
            if (!decidable(waiting))
                return false;
            if (skip) {
                waiting.state = WaitingBlock.State.SKIPPED;
                insertBefore(waiting, reportEntry(report));
            } else {
                waiting.state = WaitingBlock.State.HALTED;
                boolean after = false; //the block and everything behind it go; reports already in front of it stay
                for (java.util.Iterator<Entry> it = entries.iterator(); it.hasNext(); ) {
                    Entry entry = it.next();
                    after |= entry.waiting() == waiting;
                    if (!after)
                        continue;
                    it.remove();
                    discharge(entry);
                    if (entry.waiting() != null && entry.waiting() != waiting)
                        entry.waiting().state = WaitingBlock.State.CANCELLED;
                }
                Entry halt = reportEntry(report);
                entries.add(halt);
                closure = Closure.HALTED;
                wasHalted = true;
                haltedAfter = halt.seq();
                roomWaits.clear();
                onDrained = null;
            }
        }
        schedule();
        return true;
    }

    /** Under the lock: the waiting block reached the front (only its reports may be queued before it), and waits. */
    private boolean decidable(WaitingBlock waiting) {
        return waiting.state == WaitingBlock.State.WAITING && waiting.atFront && closure == Closure.OPEN;
    }

    /** Under the lock: {@code entry} goes right before {@code waiting}'s entry, behind earlier reports. */
    private void insertBefore(WaitingBlock waiting, Entry entry) {
        ArrayDeque<Entry> before = new ArrayDeque<>();
        while (!entries.isEmpty() && entries.peek().waiting() != waiting)
            before.add(entries.poll());
        before.add(entry);
        while (!before.isEmpty())
            entries.addFirst(before.pollLast());
    }

    private Entry reportEntry(EndorserBlockUnavailableEvent report) {
        return new Entry(nextSeq++, Kind.MARKER, 0, false, null, () -> {
            try {
                listener.onEndorserBlockUnavailable(report);
            } catch (Exception e) {
                listenerFailure.accept(e);
            }
        }, null);
    }

    /** Runs {@code task} once every queued entry was delivered and no drain runs (now, or on the drain). */
    void whenDrained(Runnable task) {
        synchronized (this) {
            if (closure != Closure.OPEN)
                return; //closed: no more waits
            if (!drained()) {
                onDrained = task;
                return;
            }
        }
        runQuietly(task);
    }

    /**
     * D4c (ADR 0018 D4c entry): if the queue is open and drained, delivery becomes direct from now on, in the same
     * step: at once, on the calling thread, as today's path. {@code WAIT}: not drained yet; {@code CLOSED}: D4c must
     * not start.
     */
    synchronized Grant deliverDirectlyIfDrained() {
        if (closure != Closure.OPEN)
            return Grant.CLOSED;
        if (!drained())
            return Grant.WAIT;
        direct = true;
        return Grant.GRANTED;
    }

    /** D3: a callback is running now, or the time the last one returned. */
    boolean inCallback() {
        return callbackThread != null;
    }

    long lastCallbackEndNanos() {
        return lastCallbackEndNanos;
    }

    /** True while delivery is direct (D4c). */
    boolean isDirect() {
        return direct;
    }

    /** A range starts: its callbacks go through the queue (only D4c delivers directly). */
    void deliverThroughQueue() {
        direct = false;
    }

    /**
     * A halt (D1 "Halt"): what was queued up to now, its {@code SYNC_HALTED} report included, is still delivered;
     * nothing later is admitted. No effect once closed: an explicit stop wins.
     */
    synchronized void haltAtCurrentPosition() {
        if (closure != Closure.OPEN)
            return;
        closure = Closure.HALTED;
        wasHalted = true;
        haltedAfter = nextSeq - 1;
        roomWaits.clear(); //halted: no window is requested any more, and D4c does not start
        onDrained = null;
    }

    /**
     * The start was stopped or replaced (I-Stop): from now on no ordinary entry is admitted or enters, the backlog
     * goes at once, and a halt's position no longer counts. A close's {@code onDisconnect} still passes.
     */
    void close() {
        synchronized (this) {
            closure = Closure.CLOSED;
            haltedAfter = -1;
            entries.removeIf(entry -> {
                if (admitted(entry))
                    return false;
                discharge(entry);
                if (entry.waiting() != null)
                    entry.waiting().state = WaitingBlock.State.CANCELLED;
                return true;
            });
            roomWaits.clear(); //a held request is never woken: it will not be sent
            onDrained = null;
        }
    }

    /** The drain runs started so far (tests: a busy start gives up its pool thread per quantum). */
    long drainRuns() {
        return drainRuns.get();
    }

    // ---- the queue ----

    private boolean drained() {
        return entries.isEmpty() && !scheduled;
    }

    /**
     * Under the lock: within the window part; or nothing queued, and nothing reserved there but the header stage,
     * which admits one window of any size (a range's own oversized window).
     */
    private boolean fitsWindow(long bytes) {
        return windowCharged == fixedCharged && entries.isEmpty()
                || bytes <= windowBudget && windowCharged <= windowBudget - bytes;
    }

    /** Under the lock: within the prefetch part. */
    private boolean fitsPrefetch(long bytes) {
        return bytes <= prefetchBudget && prefetchCharged <= prefetchBudget - bytes;
    }

    /** Under the lock: a delivered or dropped entry gives back what it held, each part its own. */
    private void discharge(Entry entry) {
        windowCharged = subtract(windowCharged, entry.bytes(), "an entry's charge");
        if (entry.waiting() != null)
            prefetchCharged = subtract(prefetchCharged, entry.waiting().endorserBlockBytes, "an entry's EB charge");
    }

    /** Under the lock: {@code value − bytes}, never below 0; an underflow means wrong accounting, logged once. */
    private long subtract(long value, long bytes, String what) {
        if (bytes > value && !underflowLogged) {
            underflowLogged = true;
            log.warn("Delivery queue accounting: released {} bytes of {} with only {} held", bytes, what, value);
        }
        return Math.max(0, value - bytes);
    }

    /**
     * Under the lock: is there something the drain can deliver now? Not if the front is a certifying block still
     * waiting; the first time it gets there, its budget starts and {@code reached} is set to it.
     */
    private boolean deliverable(WaitingBlock[] reached) {
        Entry front = entries.peek();
        if (front == null)
            return false;
        WaitingBlock waiting = front.waiting();
        if (waiting == null || waiting.state != WaitingBlock.State.WAITING)
            return true;
        if (!waiting.atFront && reached != null) {
            waiting.deadlineNanos = System.nanoTime() + waiting.budgetNanos;
            waiting.atFront = true; //volatile, written last: a reader that sees it sees the deadline (wanted)
            reached[0] = waiting;
        }
        return false;
    }

    /** As {@link #deliverable}, and tells the start if a waiting block just reached the front. */
    private boolean deliverableNow() {
        WaitingBlock[] reached = new WaitingBlock[1];
        boolean deliverable;
        synchronized (this) {
            deliverable = deliverable(reached);
        }
        if (reached[0] != null)
            runQuietly(() -> frontReached.accept(reached[0]));
        return deliverable;
    }

    /** Under the lock: may this entry still be delivered? */
    private boolean admitted(Entry entry) {
        return closure == Closure.OPEN || !wasHalted && entry.passesRetirement()
                || wasHalted && entry.seq() <= haltedAfter;
    }

    private void enqueue(Kind kind, long bytes, boolean passesRetirement, Runnable callback) {
        enqueue(kind, bytes, passesRetirement, null, false, callback);
    }

    /**
     * @param ends   the range a terminal callback ends
     * @param atOnce a start-up notification: delivered at once on this thread, as D4c's direct delivery is
     */
    private void enqueue(Kind kind, long bytes, boolean passesRetirement, Object ends, boolean atOnce,
                         Runnable callback) {
        enqueue(kind, bytes, passesRetirement, ends, atOnce, false, callback);
    }

    /** {@code haltReport}: a {@code SYNC_HALTED} report; delivered directly, it records the halt as it is admitted. */
    private void enqueue(Kind kind, long bytes, boolean passesRetirement, Object ends, boolean atOnce,
                         boolean haltReport, Runnable callback) {
        Entry now;
        synchronized (this) {
            if (closure != Closure.OPEN && (!passesRetirement || wasHalted))
                return; //stopped, replaced or halted: nothing new enters (I-Stop); after a halt, not even a close
            if (atOnce || direct) { //a start-up notification, or D4c: at once, on this thread, as today
                wasHalted |= haltReport && direct;
                now = new Entry(Long.MAX_VALUE, kind, bytes, passesRetirement, ends, callback, null);
            } else {
                entries.add(new Entry(nextSeq++, kind, bytes, passesRetirement, ends, callback, null));
                windowCharged = Math.addExact(windowCharged, bytes);
                now = null;
            }
        }
        if (now != null) {
            afterDirectAdmission.run(); //tests pause here: after admission (and a halt's record), before delivery
            deliver(now);
        } else {
            schedule();
        }
    }

    private void schedule() {
        synchronized (this) {
            if (scheduled)
                return;
            scheduled = true;
        }
        DRAINS.execute(this::drain);
    }

    /** Gives up the drain: called by the gate, under its lock, when this queue waits or hands over. */
    private void relinquish() {
        synchronized (this) {
            scheduled = false;
        }
    }

    /** Something the drain could deliver now (a waiting front blocks the queue; it does not hold the gate). */
    private synchronized boolean hasEntries() {
        return deliverable(null);
    }

    /**
     * The one drain: from the front, while the gate lets this start in. A run delivers at most one quantum, then
     * resubmits itself, so a busy start does not keep a pool thread from the others.
     */
    private void drain() {
        drainRuns.incrementAndGet();
        boolean owned = true; //false once the drain was handed on: to the gate, or to a resubmitted run
        long until = System.nanoTime() + QUANTUM_NANOS;
        int delivered = 0;
        try {
            while (owned) {
                if (!deliverableNow())
                    break;
                if (!gate.enterOrWait(this)) {
                    owned = false;
                    break;
                }
                Entry entry = null;
                try {
                    entry = takeFront();
                    if (entry != null)
                        deliver(entry);
                } finally {
                    if (gate.exit(this))
                        owned = false; //another start waited: it has the next turn, this queue waits behind it
                }
                if (entry == null)
                    break; //pruned meanwhile
                if (owned && (++delivered >= QUANTUM_ENTRIES || System.nanoTime() - until >= 0) && hasEntries()) {
                    owned = false; //the quantum is used: the next run goes to the back of the pool's queue
                    DRAINS.execute(this::drain);
                }
            }
        } finally {
            if (owned)
                endDrain();
        }
    }

    /** The drain stops: it can be scheduled again, and does so at once if entries arrived meanwhile. */
    private void endDrain() {
        Runnable drained = null;
        boolean more;
        WaitingBlock[] reached = new WaitingBlock[1];
        synchronized (this) {
            scheduled = false;
            more = deliverable(reached); //a waiting block that got to the front meanwhile is announced here
            if (entries.isEmpty() && onDrained != null) {
                drained = onDrained;
                onDrained = null;
            }
        }
        if (reached[0] != null)
            runQuietly(() -> frontReached.accept(reached[0]));
        if (more)
            schedule();
        else
            idleHook.accept(() -> gate.idle(this)); //a turn kept for this queue, with nothing to deliver, passes on
        runQuietly(drained);
    }

    /** Takes the front entry, if any, and returns its bytes' credit. */
    private Entry takeFront() {
        Entry entry;
        List<Runnable> room;
        synchronized (this) {
            if (!deliverable(null))
                return null; //pruned meanwhile, or a waiting front
            entry = entries.poll();
            discharge(entry);
            room = takeRoomTasks();
        }
        room.forEach(DeliveryQueue::runQuietly);
        return entry;
    }

    /** Delivers one entry if it is still admitted; nothing it throws stops the drain. */
    private void deliver(Entry entry) {
        boolean admitted;
        synchronized (this) {
            admitted = admitted(entry);
        }
        Thread outerThread = callbackThread;
        Object outerTerminal = runningTerminal;
        callbackThread = Thread.currentThread();
        runningTerminal = entry.ends();
        try {
            if (admitted)
                entry.callback().run();
        } catch (Throwable t) {
            // Normal exceptions were handled in place. A failed block must never release a queued batchDone.
            failDelivery(t);
        } finally {
            callbackThread = outerThread;
            runningTerminal = outerTerminal;
            lastCallbackEndNanos = System.nanoTime();
            if (entry.kind() == Kind.TERMINAL)
                runQuietly(() -> afterTerminal.accept(entry.ends()));
        }
    }

    private void failDelivery(Throwable failure) {
        close();
        listenerFailure.accept(failure);
    }

    /** Under the lock: the refused requests' tasks whose own size fits their part now, in order; each woken once. */
    private List<Runnable> takeRoomTasks() {
        if (roomWaits.isEmpty())
            return List.of();
        List<Runnable> woken = new ArrayList<>();
        roomWaits.removeIf(wait -> {
            if (!(wait.prefetch() ? fitsPrefetch(wait.bytes()) : fitsWindow(wait.bytes())))
                return false;
            woken.add(wait.task());
            return true;
        });
        return woken;
    }

    private static void runQuietly(Runnable task) {
        if (task == null)
            return;
        try {
            task.run();
        } catch (Throwable t) {
            log.error("A delivery queue task failed", t);
        }
    }

    private void marker(Kind kind, long bytes, Runnable callback) {
        enqueue(kind, bytes, false, callback(callback));
    }

    private void terminal(Object range, Runnable callback) {
        enqueue(Kind.TERMINAL, 0, false, range, false, callback(callback));
    }

    /** A marker's callback: its exception goes to the start's error handling (D1). */
    private Runnable callback(Runnable callback) {
        return () -> {
            try {
                callback.run();
            } catch (Exception e) {
                listenerFailure.accept(e);
            }
        };
    }

    /** A block entry: its listener exception becomes its onParsingError, with its original bytes, in its place. */
    private void enqueueBlock(Long blockNumber, byte[] original, int transactions, Runnable callback) {
        enqueue(Kind.BLOCK, charge(original, transactions), false, blockCallback(blockNumber, original, callback));
    }

    private Runnable blockCallback(Long blockNumber, byte[] original, Runnable callback) {
        return () -> {
            try {
                callback.run();
            } catch (Exception e) {
                log.error("Error in delivering block {}", blockNumber, e);
                try {
                    listener.onParsingError(new BlockParseRuntimeException(blockNumber, original, e));
                } catch (Exception again) {
                    listenerFailure.accept(again);
                }
            }
        };
    }

    /** D5: what an entry holds of the credit: its wire bytes, and K bytes of heap per transaction. */
    private long charge(byte[] bytes, int transactions) {
        return (bytes != null ? bytes.length : 0) + HEAP_BYTES_PER_TRANSACTION * transactions;
    }

    /**
     * D4c: the listener threw for a block delivered directly. Its {@code onParsingError} is part of that admitted
     * block, so it passes a stop made inside the failing callback (I-Stop's second exception), but not a halt.
     */
    void admittedBlockFailed(BlockParseRuntimeException e) {
        synchronized (this) {
            if (wasHalted)
                return;
        }
        try {
            listener.onParsingError(e);
        } catch (Exception again) {
            listenerFailure.accept(again);
        }
    }

    /**
     * A block's listener exception on D4c's direct path, thrown out of the admitted delivery: the range's publisher
     * reports it as that block's {@code onParsingError}, with its bytes ({@link #admittedBlockFailed}). Any other
     * exception was thrown before a callback was admitted, and is reported in order, as any callback.
     */
    static final class AdmittedBlockFailure extends RuntimeException {
        private final Exception listenerException;

        AdmittedBlockFailure(Exception cause) {
            super(cause);
            this.listenerException = cause;
        }

        Exception listenerException() {
            return listenerException;
        }
    }

    /** D4c's direct path and any listener without the explicit methods: at once if admitted, exceptions propagate. */
    private void direct(Runnable callback, Runnable queued) {
        boolean deliverNow;
        synchronized (this) {
            if (closure != Closure.OPEN)
                return;
            deliverNow = direct;
        }
        if (!deliverNow) {
            queued.run();
            return;
        }
        try {
            callback.run();
        } catch (Exception e) { //checked too: a listener may throw one undeclared
            throw new AdmittedBlockFailure(e);
        } catch (Error failure) {
            failDelivery(failure);
            throw failure;
        }
    }

    // ---- BlockChainDataListener: every callback is an entry ----

    @Override
    public void onBlock(Era era, Block block, List<Transaction> transactions) {
        direct(() -> listener.onBlock(era, block, transactions), () -> block(era, block, transactions,
                block.getCbor() != null ? HexUtil.decodeHexString(block.getCbor()) : null));
    }

    @Override
    public void onByronBlock(ByronMainBlock byronBlock) {
        direct(() -> listener.onByronBlock(byronBlock), () -> byronBlock(byronBlock, null));
    }

    @Override
    public void onByronEbBlock(ByronEbBlock byronEbBlock) {
        direct(() -> listener.onByronEbBlock(byronEbBlock), () -> byronEbBlock(byronEbBlock, null));
    }

    @Override
    public void onDisconnect() {
        disconnect(true, false);
    }

    @Override
    public void onParsingError(BlockParseRuntimeException e) {
        marker(Kind.MARKER, e.getBlockCbor() != null ? e.getBlockCbor().length : 0, () -> listener.onParsingError(e));
    }

    /**
     * A {@code SYNC_HALTED} report delivered directly (D4c) records the halt in the same step that admits it, before
     * the listener runs: a {@code stop()} from inside that callback then lets no close's {@code onDisconnect} through.
     */
    @Override
    public void onEndorserBlockUnavailable(EndorserBlockUnavailableEvent event) {
        boolean halt = event.getOutcome() == EndorserBlockUnavailableEvent.Outcome.SYNC_HALTED;
        enqueue(Kind.MARKER, 0, false, null, false, halt, callback(() -> listener.onEndorserBlockUnavailable(event)));
    }

    @Override
    public void onRollback(Point point) {
        marker(Kind.MARKER, 0, () -> listener.onRollback(point));
    }

    @Override
    public void batchStarted() {
        marker(Kind.MARKER, 0, listener::batchStarted);
    }

    @Override
    public void batchDone() {
        terminal(null, listener::batchDone);
    }

    @Override
    public void noBlockFound(Point from, Point to) {
        terminal(null, () -> listener.noBlockFound(from, to));
    }

    @Override
    public void intersactFound(Tip tip, Point point) {
        marker(Kind.MARKER, 0, () -> listener.intersactFound(tip, point));
    }

    @Override
    public void intersactNotFound(Tip tip) {
        marker(Kind.MARKER, 0, () -> listener.intersactNotFound(tip));
    }

    @Override
    public void rollforward(Tip tip, BlockHeader blockHeader, byte[] originalHeaderBytes) {
        marker(Kind.MARKER, originalHeaderBytes != null ? originalHeaderBytes.length : 0,
                () -> listener.rollforward(tip, blockHeader, originalHeaderBytes));
    }

    @Override
    public void rollforwardByronEra(Tip tip, ByronBlockHead byronBlockHead, byte[] originalHeaderBytes) {
        marker(Kind.MARKER, originalHeaderBytes != null ? originalHeaderBytes.length : 0,
                () -> listener.rollforwardByronEra(tip, byronBlockHead, originalHeaderBytes));
    }

    @Override
    public void rollforwardByronEra(Tip tip, ByronEbHead byronEbHead, byte[] originalHeaderBytes) {
        marker(Kind.MARKER, originalHeaderBytes != null ? originalHeaderBytes.length : 0,
                () -> listener.rollforwardByronEra(tip, byronEbHead, originalHeaderBytes));
    }

    /**
     * The gate of one application listener: which start's callback runs there now, or whose turn it is, and which
     * starts wait, first come first served. One per listener object, by identity; it goes when its listener is
     * collected.
     */
    static final class Gate {
        private static final Map<Key, Gate> GATES = new HashMap<>();
        private static final ReferenceQueue<Object> COLLECTED = new ReferenceQueue<>();

        /** The start in a callback ({@code inside}), or the one whose turn is kept for it; null: free. */
        private DeliveryQueue holder;
        private boolean inside;
        private final ArrayDeque<DeliveryQueue> waiting = new ArrayDeque<>();

        static Gate of(Object listener) {
            synchronized (GATES) {
                for (Object collected; (collected = COLLECTED.poll()) != null; )
                    GATES.remove(collected);
                return GATES.computeIfAbsent(new Key(listener, COLLECTED), key -> new Gate());
            }
        }

        /**
         * Lets {@code queue} in, if the gate is free or its turn; else registers it as waiting and ends its drain, in
         * one step under this lock, so no turn passed on by {@link #exit} or {@link #idle} can be missed.
         */
        synchronized boolean enterOrWait(DeliveryQueue queue) {
            if (holder == null || holder == queue) {
                holder = queue;
                inside = true;
                return true;
            }
            if (!waiting.contains(queue))
                waiting.add(queue);
            queue.relinquish();
            return false;
        }

        /**
         * {@code queue}'s callback returned. If a start waits, the turn is kept for the first one, and {@code queue},
         * with entries left, waits behind the others: one entry per turn while starts wait.
         *
         * @return true if {@code queue} handed over: its drain ends
         */
        boolean exit(DeliveryQueue queue) {
            DeliveryQueue next;
            boolean handOver = false;
            synchronized (this) {
                inside = false;
                next = passTurn();
                if (next != null && queue.hasEntries()) {
                    waiting.add(queue);
                    queue.relinquish();
                    handOver = true;
                }
            }
            if (next != null)
                next.schedule();
            return handOver;
        }

        /**
         * {@code queue}'s drain ended with nothing to deliver. If the turn is kept for it and it still has nothing to
         * deliver (its backlog was pruned), the turn passes on to the next waiting start. The backlog is read under
         * this lock, then the queue's (the one lock order), so a grant made after the drain ended stays with it.
         */
        void idle(DeliveryQueue queue) {
            DeliveryQueue next;
            synchronized (this) {
                if (holder != queue || inside || queue.hasEntries())
                    return; //a backlog that arrived meanwhile keeps the turn: its drain enters with it
                next = passTurn();
            }
            if (next != null)
                next.schedule();
        }

        /** The starts waiting (tests). */
        synchronized int waiting() {
            return waiting.size();
        }

        /** Under the lock: the gate goes to the first waiting start, kept for it; null if none waits. */
        private DeliveryQueue passTurn() {
            holder = waiting.poll();
            return holder;
        }

        /** A weak key equal only to a key of the same listener object. */
        private static final class Key extends WeakReference<Object> {
            private final int hash;

            Key(Object listener, ReferenceQueue<Object> queue) {
                super(listener, queue);
                this.hash = System.identityHashCode(listener);
            }

            @Override
            public int hashCode() {
                return hash;
            }

            @Override
            public boolean equals(Object other) {
                if (this == other)
                    return true;
                Object referent = get();
                return other instanceof Key key && referent != null && referent == key.get();
            }
        }
    }
}
