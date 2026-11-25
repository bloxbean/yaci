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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The in-order delivery queue of one start (ADR 0018 D2), at the application listener's end, with
 * {@link LeiosConfig#isOneConnection()} on, in both helpers ({@link SyncControl} puts it there). Protocol threads only
 * enqueue; the queue's one drain calls the listener.
 * <ul>
 *   <li><b>Queue.</b> Every callback is an entry, in the order received: blocks, and every other callback as a
 *       marker. One drain at a time delivers from the front, on a delivery thread, never on a protocol loop, so a
 *       slow listener never stops keep-alive, handshakes, timers or closes. With nothing waiting an entry is
 *       delivered at once (the fast path).</li>
 *   <li><b>The gate</b> (D1, "across starts that share a listener"; C1, V5). Starts that share an application
 *       listener (by identity) share a gate: a drain enters the listener only while no other start's callback runs
 *       there. Otherwise it leaves its entries queued and runs again when that callback returns. Nothing waits on
 *       it. A start's start-up notifications on the starting thread pass at once, as today
 *       ({@link #startingOnThisThread}).</li>
 *   <li><b>Admission</b> (I-Stop) is decided at dispatch: once the start is retired, ordinary entries are discarded.
 *       A close's {@code onDisconnect} still passes; a block admitted before keeps its {@code onParsingError}, which
 *       belongs to the same entry.</li>
 *   <li><b>Listener exceptions.</b> A block's becomes its {@code onParsingError}, in its place, with the block's
 *       original bytes, kept with the entry; a marker's goes to the start's error handling, never to a block.</li>
 *   <li><b>Backpressure</b> (C6, D5 in its simple form). Queued block bytes are counted. Below the budget the queue
 *       {@link #hasRoom() has room}; a producer that does not ask (today's path, D4c, BlockSync) is held on its own
 *       thread above twice the budget, as today's synchronous delivery holds it.</li>
 * </ul>
 * In this phase entries wait only for the gate: a certifying block is still completed before it is queued
 * ({@code CompleteBlockAssembler}), so the commit rule and the front deadline of D2 come with LeiosFetch on the main
 * connection.
 */
@Slf4j
final class DeliveryQueue implements BlockChainDataListener {
    /** Runs drains: one at a time per queue, never on a protocol loop. Threads go when idle. */
    private static final ExecutorService DRAINS = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "yaci-delivery");
        thread.setDaemon(true);
        return thread;
    });
    /** True on a thread inside a start's {@code start()}: its notifications are the start's start-up ones. */
    private static final ThreadLocal<Boolean> STARTING = ThreadLocal.withInitial(() -> false);
    /** The original bytes of the block a producer is delivering now, when it is not inside its BlockFetch callback. */
    private static final ThreadLocal<byte[]> BLOCK_BYTES = new ThreadLocal<>();
    /** Set by a producer whose {@code onDisconnect} now is not a close: it does not pass retirement. */
    private static final ThreadLocal<Boolean> NOT_A_CLOSE = ThreadLocal.withInitial(() -> false);

    private enum Kind {BLOCK, TERMINAL, MARKER}

    /** One callback, waiting in order; {@code passesRetirement} for a close's {@code onDisconnect}. */
    private record Entry(Kind kind, long bytes, boolean passesRetirement, Runnable callback) {
    }

    private final BlockChainDataListener listener;
    private final BooleanSupplier retired;
    private final long budget;
    private final Gate gate;
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private long queuedBytes;
    private boolean scheduled;
    private Runnable onRoom;
    private volatile Thread drainingThread;
    private volatile Kind running;
    private volatile Runnable afterTerminal = () -> {
    };
    private volatile Consumer<Exception> markerFailure = e -> log.warn("A listener callback failed", e);

    /**
     * @param retired true once the start is retired
     * @param budget  queued block bytes below which the queue has room
     */
    DeliveryQueue(BlockChainDataListener listener, BooleanSupplier retired, long budget) {
        this.listener = listener;
        this.retired = retired;
        this.budget = budget;
        this.gate = Gate.of(listener);
    }

    // ---- what producers and the start's client use ----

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

    /** Called on the delivery thread after each {@code batchDone} or {@code noBlockFound} returned. */
    void afterTerminal(Runnable hook) {
        this.afterTerminal = hook;
    }

    /** Where a marker callback's exception goes (the start's channel error handling). */
    void markerFailure(Consumer<Exception> sink) {
        this.markerFailure = sink;
    }

    /** True if the caller is inside this start's {@code batchDone} or {@code noBlockFound}. */
    boolean inTerminalCallback() {
        return Thread.currentThread() == drainingThread && running == Kind.TERMINAL;
    }

    /** True while the queued block bytes are below the budget. */
    synchronized boolean hasRoom() {
        return queuedBytes < budget;
    }

    /** Runs {@code task} once there is room: now, or on the delivery thread when the queue drained below budget. */
    void whenRoom(Runnable task) {
        synchronized (this) {
            if (queuedBytes >= budget) {
                onRoom = task;
                return;
            }
        }
        task.run();
    }

    // ---- the queue ----

    private void enqueue(Kind kind, long bytes, boolean passesRetirement, Runnable callback) {
        if (STARTING.get()) { //a start-up notification on the starting thread: at once, ungated, as today
            if (passesRetirement || !retired.getAsBoolean())
                callback.run();
            return;
        }
        synchronized (this) {
            entries.add(new Entry(kind, bytes, passesRetirement, callback));
            queuedBytes += bytes;
        }
        schedule();
        holdProducerWhileFull();
    }

    /** Holds a producer that did not ask for room while the queue holds twice its budget (today's backpressure). */
    private void holdProducerWhileFull() {
        if (Thread.currentThread() == drainingThread)
            return;
        synchronized (this) {
            while (queuedBytes >= 2 * budget && !retired.getAsBoolean()) {
                try {
                    wait(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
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

    /** The one drain: from the front, while the gate lets this start in. */
    private void drain() {
        drainingThread = Thread.currentThread();
        try {
            while (true) {
                Entry entry;
                synchronized (this) {
                    entry = entries.peek();
                    if (entry == null) {
                        scheduled = false;
                        return;
                    }
                }
                if (!gate.tryEnter(this)) {
                    synchronized (this) {
                        scheduled = false;
                    }
                    if (gate.isFreeFor(this)) //it was released meanwhile
                        schedule();
                    return; //the gate schedules this drain again when the running callback returns
                }
                try {
                    removeFront(entry);
                    if (entry.passesRetirement() || !retired.getAsBoolean()) { //admission, at dispatch (I-Stop)
                        running = entry.kind();
                        entry.callback().run();
                        if (entry.kind() == Kind.TERMINAL)
                            afterTerminal.run();
                    }
                } finally {
                    running = null;
                    gate.exit(this);
                }
            }
        } finally {
            drainingThread = null;
        }
    }

    private void removeFront(Entry entry) {
        Runnable room = null;
        synchronized (this) {
            entries.poll();
            queuedBytes -= entry.bytes();
            if (queuedBytes < budget && onRoom != null) {
                room = onRoom;
                onRoom = null;
            }
            notifyAll(); //a held producer
        }
        if (room != null)
            room.run();
    }

    private void marker(Runnable callback) {
        enqueue(Kind.MARKER, 0, false, () -> {
            try {
                callback.run();
            } catch (Exception e) {
                markerFailure.accept(e);
            }
        });
    }

    private void terminal(Runnable callback) {
        enqueue(Kind.TERMINAL, 0, false, () -> {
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
        enqueue(Kind.BLOCK, original != null ? original.length : 0, false, () -> {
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
        marker(() -> listener.onParsingError(e));
    }

    @Override
    public void onEndorserBlockUnavailable(EndorserBlockUnavailableEvent event) {
        marker(() -> listener.onEndorserBlockUnavailable(event));
    }

    @Override
    public void onRollback(Point point) {
        marker(() -> listener.onRollback(point));
    }

    @Override
    public void batchStarted() {
        marker(listener::batchStarted);
    }

    @Override
    public void batchDone() {
        terminal(listener::batchDone);
    }

    @Override
    public void noBlockFound(Point from, Point to) {
        terminal(() -> listener.noBlockFound(from, to));
    }

    @Override
    public void intersactFound(Tip tip, Point point) {
        marker(() -> listener.intersactFound(tip, point));
    }

    @Override
    public void intersactNotFound(Tip tip) {
        marker(() -> listener.intersactNotFound(tip));
    }

    @Override
    public void rollforward(Tip tip, BlockHeader blockHeader, byte[] originalHeaderBytes) {
        marker(() -> listener.rollforward(tip, blockHeader, originalHeaderBytes));
    }

    @Override
    public void rollforwardByronEra(Tip tip, ByronBlockHead byronBlockHead, byte[] originalHeaderBytes) {
        marker(() -> listener.rollforwardByronEra(tip, byronBlockHead, originalHeaderBytes));
    }

    @Override
    public void rollforwardByronEra(Tip tip, ByronEbHead byronEbHead, byte[] originalHeaderBytes) {
        marker(() -> listener.rollforwardByronEra(tip, byronEbHead, originalHeaderBytes));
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

        synchronized boolean tryEnter(DeliveryQueue queue) {
            if (holder == null || holder == queue) {
                holder = queue;
                return true;
            }
            if (!waiting.contains(queue))
                waiting.add(queue);
            return false;
        }

        synchronized boolean isFreeFor(DeliveryQueue queue) {
            return holder == null || holder == queue;
        }

        void exit(DeliveryQueue queue) {
            List<DeliveryQueue> wake;
            synchronized (this) {
                if (holder == queue)
                    holder = null;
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
