package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.byron.ByronBlockHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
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
 *       one. Two callbacks pass: a close's {@code onDisconnect}, and an admitted block's {@code onParsingError}
 *       (part of the same entry).</li>
 *   <li><b>Listener throwables.</b> A block's exception becomes its {@code onParsingError}, in its place, with the
 *       block's original bytes; a marker's goes to the start's error handling; an {@code Error} is logged. The
 *       drain goes on.</li>
 *   <li><b>Credit</b> (D5, in its simple form). Each entry is charged the wire bytes it retains. A request reserves
 *       its credit first ({@link #reserve}): if refused, the same step registers its wake-up, run once that much
 *       credit can be had. Nothing ever waits for credit.</li>
 *   <li><b>Direct delivery</b> (D4c): once drained, D4c switches delivery to direct in the same step that checks
 *       the drain ({@link #deliverDirectlyIfDrained()}): synchronously, on the calling thread, as today's path.</li>
 * </ul>
 * <b>Hidden parameters.</b> A producer passes some facts about the callback it is making now on its thread, because
 * the listener interface has no room for them: {@link #startingOnThisThread} (a start-up notification on the
 * starting thread: delivered at once, as today), {@link #withBlockBytes} (a block's original bytes),
 * {@link #withEndorserBlockBytes} (a completed certifying block's EB transaction bytes), {@link #notAClose} (an
 * {@code onDisconnect} that is not a close), {@link #ending} (the range a {@code batchDone} or {@code noBlockFound}
 * ends), and {@code BlockfetchAgent.blockBytesOnThisThread()} (a block's bytes inside its BlockFetch callback).
 * <p>
 * In this phase entries wait only for the gate: a certifying block is still completed before it is queued
 * ({@code CompleteBlockAssembler}), so the commit rule and the front deadline of D2 come with LeiosFetch on the main
 * connection.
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

    private static final ThreadLocal<Boolean> STARTING = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<byte[]> BLOCK_BYTES = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> NOT_A_CLOSE = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<Object> ENDING = new ThreadLocal<>();
    private static final ThreadLocal<Long> EB_BYTES = new ThreadLocal<>();

    /** A drain run delivers at most this many entries, or for this long, then resubmits itself. */
    private static final int QUANTUM_ENTRIES = 64;
    private static final long QUANTUM_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    private enum Kind {BLOCK, TERMINAL, MARKER}

    private enum Closure {OPEN, HALTED, CLOSED}

    /**
     * The answer to a request for credit or for direct delivery: {@code GRANTED}; {@code WAIT}, not now (a wake-up
     * is arranged); {@code CLOSED}, never: the start is stopped, replaced or halted, so nothing is written and no
     * wait is registered.
     */
    enum Grant {GRANTED, WAIT, CLOSED}

    /**
     * One callback, in order. {@code passesRetirement}: a close's {@code onDisconnect}; {@code ends}: the range a
     * terminal callback ends.
     */
    private record Entry(long seq, Kind kind, long bytes, boolean passesRetirement, Object ends, Runnable callback) {
    }

    private final BlockChainDataListener listener;
    private final long budget;
    private final Gate gate;
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private long nextSeq;
    /** Whether entries are still admitted: {@link #haltAtCurrentPosition()} and {@link #close()} move it, once. */
    private Closure closure = Closure.OPEN;
    /** {@code HALTED}: the last entry still delivered (its {@code SYNC_HALTED} report). */
    private long haltedAfter = -1;
    /** Queued entries' bytes plus reserved credit. */
    private long charged;
    /** A request refused credit, and its size: woken when that much can be had. */
    private Runnable onRoom;
    private long roomFor;
    private boolean scheduled;
    private Runnable onDrained;
    private volatile boolean direct;
    /** The thread inside a callback of this queue, and the range its terminal callback ends, while it runs. */
    private volatile Thread callbackThread;
    private volatile Object runningTerminal;
    private volatile Consumer<Object> afterTerminal = ended -> {
    };
    private volatile Consumer<Throwable> markerFailure = e -> log.warn("A listener callback failed", e);
    private final AtomicLong drainRuns = new AtomicLong();
    /** Runs the gate's idle notification of an ended drain; tests put a barrier before it. */
    volatile Consumer<Runnable> idleHook = Runnable::run;

    /** @param budget the credit: queued and reserved bytes up to which requests are admitted (D5) */
    DeliveryQueue(BlockChainDataListener listener, long budget) {
        this.listener = listener;
        this.budget = budget;
        this.gate = Gate.of(listener);
    }

    // ---- hidden parameters ----

    /** Runs a start's {@code start()}: what it delivers on this thread meanwhile is delivered at once, ungated. */
    static void startingOnThisThread(Runnable start) {
        boolean outer = STARTING.get();
        STARTING.set(true);
        try {
            start.run();
        } finally {
            STARTING.set(outer);
        }
    }

    /** Runs {@code delivery} with {@code bytes} as the original bytes of the block it delivers. */
    static void withBlockBytes(byte[] bytes, Runnable delivery) {
        BLOCK_BYTES.set(bytes);
        try {
            delivery.run();
        } finally {
            BLOCK_BYTES.remove();
        }
    }

    /**
     * Runs {@code delivery}, which delivers a completed certifying block whose endorser block transactions were
     * {@code bytes} on the wire (D5: its entry retains them).
     */
    static void withEndorserBlockBytes(long bytes, Runnable delivery) {
        EB_BYTES.set(bytes);
        try {
            delivery.run();
        } finally {
            EB_BYTES.remove();
        }
    }

    /** Runs {@code delivery}, whose {@code onDisconnect} is not a close (a connection made, a promoted loss). */
    static void notAClose(Runnable delivery) {
        NOT_A_CLOSE.set(true);
        try {
            delivery.run();
        } finally {
            NOT_A_CLOSE.set(false);
        }
    }

    /** Runs {@code delivery}, whose {@code batchDone} or {@code noBlockFound} ends {@code range}. */
    static void ending(Object range, Runnable delivery) {
        ENDING.set(range);
        try {
            delivery.run();
        } finally {
            ENDING.remove();
        }
    }

    // ---- what the start's client uses ----

    /** Called after each terminal callback returned (or was skipped), with the range it ended. */
    void afterTerminal(Consumer<Object> hook) {
        this.afterTerminal = hook;
    }

    /** Where a marker callback's exception goes (the start's channel error handling). */
    void markerFailure(Consumer<Throwable> sink) {
        this.markerFailure = sink;
    }

    /** True if the caller is inside the {@code batchDone} or {@code noBlockFound} that ends {@code range}. */
    boolean inTerminalCallbackOf(Object range) {
        return range != null && Thread.currentThread() == callbackThread && runningTerminal == range;
    }

    /**
     * Reserves {@code bytes} of credit for a request (D5), or, in the same step, registers {@code whenRoom} to run
     * once that much credit can be had. Granted when the queue is empty with nothing reserved, or when the credit
     * stays within the budget. Never waits.
     */
    synchronized Grant reserve(long bytes, Runnable whenRoom) {
        if (closure != Closure.OPEN)
            return Grant.CLOSED;
        if (fits(bytes)) {
            charged = Math.addExact(charged, bytes);
            return Grant.GRANTED;
        }
        onRoom = whenRoom;
        roomFor = bytes;
        return Grant.WAIT;
    }

    /** Returns reserved credit: its request was answered, or abandoned. */
    void release(long bytes) {
        Runnable room;
        synchronized (this) {
            charged = Math.max(0, charged - bytes);
            room = takeRoomTask();
        }
        runQuietly(room);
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
        haltedAfter = nextSeq - 1;
        onRoom = null; //halted: no window is requested any more, and D4c does not start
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
                charged = Math.max(0, charged - entry.bytes());
                return true;
            });
            onRoom = null; //a held request is never woken: it will not be sent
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

    /** Within the budget; or nothing at all queued or reserved, which admits one request of any size. */
    private boolean fits(long bytes) {
        return charged == 0 && entries.isEmpty() || bytes <= budget && charged <= budget - bytes;
    }

    /** Under the lock: may this entry still be delivered? */
    private boolean admitted(Entry entry) {
        return entry.passesRetirement() || closure == Closure.OPEN
                || closure == Closure.HALTED && entry.seq() <= haltedAfter;
    }

    private void enqueue(Kind kind, long bytes, boolean passesRetirement, Runnable callback) {
        Object ends = kind == Kind.TERMINAL ? ENDING.get() : null;
        Entry now;
        synchronized (this) {
            if (closure != Closure.OPEN && !passesRetirement)
                return; //stopped, replaced or halted: nothing new enters (I-Stop)
            if (STARTING.get() || direct) { //a start-up notification, or D4c: at once, on this thread, as today
                now = new Entry(Long.MAX_VALUE, kind, bytes, passesRetirement, ends, callback);
            } else {
                entries.add(new Entry(nextSeq++, kind, bytes, passesRetirement, ends, callback));
                charged = Math.addExact(charged, bytes);
                now = null;
            }
        }
        if (now != null)
            deliver(now);
        else
            schedule();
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

    private synchronized boolean hasEntries() {
        return !entries.isEmpty();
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
                if (!hasEntries())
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
        synchronized (this) {
            scheduled = false;
            more = !entries.isEmpty();
            if (!more && onDrained != null) {
                drained = onDrained;
                onDrained = null;
            }
        }
        if (more)
            schedule();
        else
            idleHook.accept(() -> gate.idle(this)); //a turn kept for this queue, with nothing to deliver, passes on
        runQuietly(drained);
    }

    /** Takes the front entry, if any, and returns its bytes' credit. */
    private Entry takeFront() {
        Entry entry;
        Runnable room;
        synchronized (this) {
            entry = entries.poll();
            if (entry == null)
                return null;
            charged = Math.max(0, charged - entry.bytes());
            room = takeRoomTask();
        }
        runQuietly(room);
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
        } catch (Throwable t) { //an Error from the listener: logged; the queue goes on
            log.error("A listener callback threw", t);
        } finally {
            callbackThread = outerThread;
            runningTerminal = outerTerminal;
            if (entry.kind() == Kind.TERMINAL)
                runQuietly(() -> afterTerminal.accept(entry.ends()));
        }
    }

    /** Under the lock: the refused request's task, once credit changed enough to admit it. */
    private Runnable takeRoomTask() {
        if (onRoom == null || !fits(roomFor))
            return null;
        Runnable room = onRoom;
        onRoom = null;
        return room;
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
        enqueue(kind, bytes, false, () -> {
            try {
                callback.run();
            } catch (Exception e) {
                markerFailure.accept(e);
            }
        });
    }

    /** A block entry: its listener exception becomes its onParsingError, with its original bytes, in its place. */
    private void block(Long blockNumber, String cbor, Runnable callback) {
        byte[] bytes = BLOCK_BYTES.get();
        if (bytes == null)
            bytes = BlockfetchAgent.blockBytesOnThisThread();
        if (bytes == null && cbor != null)
            bytes = HexUtil.decodeHexString(cbor);
        byte[] original = bytes;
        Long endorserBlockBytes = EB_BYTES.get();
        long retained = (original != null ? original.length : 0)
                + (endorserBlockBytes != null ? endorserBlockBytes : 0);
        enqueue(Kind.BLOCK, retained, false, () -> {
            try {
                callback.run();
            } catch (Exception e) {
                log.error("Error in delivering block {}", blockNumber, e);
                try {
                    listener.onParsingError(new BlockParseRuntimeException(blockNumber, original, e));
                } catch (Exception again) {
                    markerFailure.accept(again);
                }
            }
        });
    }

    // ---- BlockChainDataListener: every callback is an entry ----

    @Override
    public void onBlock(Era era, Block block, List<Transaction> transactions) {
        block(block.getHeader().getHeaderBody().getBlockNumber(), block.getCbor(),
                () -> listener.onBlock(era, block, transactions));
    }

    @Override
    public void onByronBlock(ByronMainBlock byronBlock) {
        block(null, byronBlock.getCbor(), () -> listener.onByronBlock(byronBlock));
    }

    @Override
    public void onByronEbBlock(ByronEbBlock byronEbBlock) {
        block(null, byronEbBlock.getCbor(), () -> listener.onByronEbBlock(byronEbBlock));
    }

    @Override
    public void onDisconnect() {
        boolean close = !NOT_A_CLOSE.get();
        enqueue(Kind.MARKER, 0, close, () -> {
            try {
                listener.onDisconnect();
            } catch (Exception e) {
                markerFailure.accept(e);
            }
        });
    }

    @Override
    public void onParsingError(BlockParseRuntimeException e) {
        marker(Kind.MARKER, e.getBlockCbor() != null ? e.getBlockCbor().length : 0, () -> listener.onParsingError(e));
    }

    @Override
    public void onEndorserBlockUnavailable(EndorserBlockUnavailableEvent event) {
        marker(Kind.MARKER, 0, () -> listener.onEndorserBlockUnavailable(event));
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
        marker(Kind.TERMINAL, 0, listener::batchDone);
    }

    @Override
    public void noBlockFound(Point from, Point to) {
        marker(Kind.TERMINAL, 0, () -> listener.noBlockFound(from, to));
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
