package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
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
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The in-order delivery queue of one windowed range start (ADR 0018 D2), at the application listener's end
 * ({@link SyncControl} puts it there for {@link BlockRangeSync} with {@link LeiosConfig#isOneConnection()} on).
 * Protocol threads only enqueue, and never wait here; the queue's one drain calls the listener.
 * <ul>
 *   <li><b>Queue.</b> Every callback is an entry, in the order received: blocks, and every other callback as a
 *       marker. One drain at a time delivers from the front, on a delivery thread, never on a protocol loop. With
 *       nothing waiting an entry is delivered at once (the fast path).</li>
 *   <li><b>The gate</b> (D1, "across starts that share a listener"; C1, V5). Windowed starts that share an
 *       application listener (by identity) take turns: a drain enters only while no other start's callback runs
 *       there; otherwise it is rescheduled when that callback returns. A drain that has a waiter behind it hands
 *       over after one entry. Nothing waits on the gate.</li>
 *   <li><b>Admission</b> (I-Stop) at dispatch: no callback is admitted after {@code stop()} returns; the
 *       retirement prunes the backlog at once. Two exceptions pass: a close's {@code onDisconnect}, and an admitted
 *       block's {@code onParsingError} (part of the same entry). A halt closes delivery at a position instead: what
 *       was queued up to and including its report is still delivered ({@link #closeAtCurrentPosition}).</li>
 *   <li><b>Listener throwables.</b> A block's exception becomes its {@code onParsingError}, in its place, with the
 *       block's original bytes; a marker's goes to the start's error handling; an {@code Error} is logged. The
 *       drain goes on.</li>
 *   <li><b>Credit</b> (D5, in its simple form). Each entry is charged the wire bytes it retains. A producer that can
 *       ask reserves credit before it requests ({@link #reserve}): an empty queue always admits one request. Nothing
 *       ever waits for credit.</li>
 *   <li><b>Direct delivery</b> (D4c): once {@link #whenDrained drained}, D4c delivers through here synchronously, on
 *       the calling thread, as today's path does ({@link #direct}).</li>
 * </ul>
 * <b>Hidden parameters.</b> A producer passes some facts about the callback it is making now on its thread, because
 * the listener interface has no room for them: {@link #startingOnThisThread} (a start-up notification on the
 * starting thread: delivered at once, as today), {@link #withBlockBytes} (a block's original bytes),
 * {@link #notAClose} (an {@code onDisconnect} that is not a close), {@link #ending} (the range a {@code batchDone}
 * or {@code noBlockFound} ends), and {@code BlockfetchAgent.blockBytesOnThisThread()} (a block's bytes inside its
 * BlockFetch callback).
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

    private enum Kind {BLOCK, TERMINAL, MARKER}

    /**
     * One callback, in order. {@code passesRetirement}: a close's {@code onDisconnect}; {@code ends}: the range a
     * terminal callback ends.
     */
    private record Entry(long seq, Kind kind, long bytes, boolean passesRetirement, Object ends, Runnable callback) {
    }

    private final BlockChainDataListener listener;
    private final BooleanSupplier retired;
    private final long budget;
    private final Gate gate;
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private long nextSeq;
    /** After a halt: the last entry still delivered. */
    private long deliverUpTo = -1;
    /** Queued entries' bytes plus reserved credit. */
    private long charged;
    private boolean scheduled;
    private Runnable onRoom;
    private Runnable onDrained;
    private volatile boolean direct;
    /** The thread inside a callback of this queue, and the range its terminal callback ends, while it runs. */
    private volatile Thread callbackThread;
    private volatile Object runningTerminal;
    private volatile Consumer<Object> afterTerminal = ended -> {
    };
    private volatile Consumer<Throwable> markerFailure = e -> log.warn("A listener callback failed", e);

    /**
     * @param retired true once the start is retired (user stop, replacement or halt)
     * @param budget  the credit: queued and reserved bytes up to which requests are admitted
     */
    DeliveryQueue(BlockChainDataListener listener, BooleanSupplier retired, long budget) {
        this.listener = listener;
        this.retired = retired;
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
     * Reserves {@code bytes} of credit before a request goes out: granted when the queue is empty, or the credit
     * stays within the budget. Never waits.
     */
    synchronized boolean reserve(long bytes) {
        if (charged > 0 && (bytes > budget || charged > budget - bytes))
            return false;
        charged = Math.addExact(charged, bytes);
        return true;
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

    /** Runs {@code task} once credit may be had again (on the delivery thread, or now). */
    void whenRoom(Runnable task) {
        synchronized (this) {
            if (charged >= budget) {
                onRoom = task;
                return;
            }
        }
        runQuietly(task);
    }

    /** Runs {@code task} once every queued entry was delivered and no callback runs (now, or on the drain). */
    void whenDrained(Runnable task) {
        synchronized (this) {
            if (!entries.isEmpty() || scheduled) {
                onDrained = task;
                return;
            }
        }
        runQuietly(task);
    }

    /** D4c: deliver at once on the calling thread, as today's path does; off: queue again. */
    void direct(boolean on) {
        this.direct = on;
    }

    /** A halt: what was queued up to now is still delivered after the retirement; nothing later. */
    synchronized void closeAtCurrentPosition() {
        deliverUpTo = nextSeq - 1;
    }

    /** The start was retired: drop at once every entry it may no longer deliver. */
    void prune() {
        Runnable room;
        synchronized (this) {
            entries.removeIf(entry -> {
                if (admitted(entry))
                    return false;
                charged = Math.max(0, charged - entry.bytes());
                return true;
            });
            room = takeRoomTask();
        }
        runQuietly(room);
    }

    // ---- the queue ----

    private boolean admitted(Entry entry) {
        return entry.passesRetirement() || entry.seq() <= deliverUpTo || !retired.getAsBoolean();
    }

    private void enqueue(Kind kind, long bytes, boolean passesRetirement, Runnable callback) {
        Object ends = kind == Kind.TERMINAL ? ENDING.get() : null;
        if (STARTING.get() || direct) { //a start-up notification, or D4c: at once, on this thread, as today
            deliver(new Entry(Long.MAX_VALUE, kind, bytes, passesRetirement, ends, callback));
            return;
        }
        synchronized (this) {
            entries.add(new Entry(nextSeq++, kind, bytes, passesRetirement, ends, callback));
            charged = Math.addExact(charged, bytes);
        }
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

    /** The one drain: from the front, while the gate lets this start in. */
    private void drain() {
        boolean owned = true; //false once the gate took the drain over: this queue waits there to be rescheduled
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
            gate.idle(); //woken with nothing to deliver: those still waiting must not wait for this queue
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

    /** Delivers one admitted entry; nothing it throws stops the drain. */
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

    private Runnable takeRoomTask() {
        if (onRoom == null || charged >= budget)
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
    private void block(Long blockNumber, String cbor, long extraBytes, Runnable callback) {
        byte[] bytes = BLOCK_BYTES.get();
        if (bytes == null)
            bytes = BlockfetchAgent.blockBytesOnThisThread();
        if (bytes == null && cbor != null)
            bytes = HexUtil.decodeHexString(cbor);
        byte[] original = bytes;
        long retained = (original != null ? original.length : 0) + extraBytes;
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

    /** The endorser block transactions a completed certifying block carries beyond its own bytes. */
    private static long endorserBlockBytes(Block block) {
        if (block.getLeiosEndorserBlock() == null || block.getTransactionBodies() == null)
            return 0;
        long bytes = 0;
        List<TransactionBody> bodies = block.getTransactionBodies();
        int count = Math.min(block.getLeiosEndorserBlock().getTxCount(), bodies.size());
        for (int i = 0; i < count; i++) {
            String cbor = bodies.get(i).getCbor();
            bytes += cbor != null ? cbor.length() / 2 : 0;
        }
        return bytes;
    }

    // ---- BlockChainDataListener: every callback is an entry ----

    @Override
    public void onBlock(Era era, Block block, List<Transaction> transactions) {
        block(block.getHeader().getHeaderBody().getBlockNumber(), block.getCbor(), endorserBlockBytes(block),
                () -> listener.onBlock(era, block, transactions));
    }

    @Override
    public void onByronBlock(ByronMainBlock byronBlock) {
        block(null, byronBlock.getCbor(), 0, () -> listener.onByronBlock(byronBlock));
    }

    @Override
    public void onByronEbBlock(ByronEbBlock byronEbBlock) {
        block(null, byronEbBlock.getCbor(), 0, () -> listener.onByronEbBlock(byronEbBlock));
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
     * The gate of one application listener: which start's callback runs there now, and which starts' drains wait to
     * run again. One per listener object, by identity; it goes when its listener is collected.
     */
    static final class Gate {
        private static final Map<Key, Gate> GATES = new HashMap<>();
        private static final ReferenceQueue<Object> COLLECTED = new ReferenceQueue<>();

        private DeliveryQueue holder;
        private final List<DeliveryQueue> waiting = new ArrayList<>();

        static Gate of(Object listener) {
            synchronized (GATES) {
                for (Object collected; (collected = COLLECTED.poll()) != null; )
                    GATES.remove(collected);
                return GATES.computeIfAbsent(new Key(listener, COLLECTED), key -> new Gate());
            }
        }

        /**
         * Lets {@code queue} in, or registers it as waiting and ends its drain, in one step under this lock: the
         * wake-up of {@link #exit} can then never fall between the two.
         */
        synchronized boolean enterOrWait(DeliveryQueue queue) {
            if (holder == null || holder == queue) {
                holder = queue;
                return true;
            }
            if (!waiting.contains(queue))
                waiting.add(queue);
            queue.relinquish();
            return false;
        }

        /**
         * {@code queue}'s callback returned: every waiting start is rescheduled. If there was one, {@code queue}
         * hands over: with entries left it waits behind them and its drain ends (one entry per turn while others
         * wait).
         *
         * @return true if {@code queue} handed over
         */
        boolean exit(DeliveryQueue queue) {
            List<DeliveryQueue> wake;
            boolean handOver;
            synchronized (this) {
                if (holder == queue)
                    holder = null;
                wake = new ArrayList<>(waiting);
                waiting.clear();
                handOver = !wake.isEmpty() && queue.hasEntries();
                if (handOver) {
                    waiting.add(queue);
                    queue.relinquish();
                }
            }
            wake.forEach(DeliveryQueue::schedule);
            return handOver;
        }

        /** A drain ended without holding the gate: if nobody holds it, the waiting starts are rescheduled. */
        void idle() {
            List<DeliveryQueue> wake;
            synchronized (this) {
                if (holder != null || waiting.isEmpty())
                    return;
                wake = new ArrayList<>(waiting);
                waiting.clear();
            }
            wake.forEach(DeliveryQueue::schedule);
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
