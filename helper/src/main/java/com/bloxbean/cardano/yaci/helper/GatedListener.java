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
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The last step before an application listener, for one start, with {@link LeiosConfig#isOneConnection()} on
 * (ADR 0018 D1). {@link SyncControl} puts it in front of the listener of every start of both helpers.
 * <ul>
 *   <li><b>The gate.</b> Callbacks of starts that share an application listener never overlap (C1, V5): each holds
 *       the listener's gate, by identity, while it runs. A callback of another start waits for the running one to
 *       return; one nested on the same thread passes. A start's start-up notifications, on the thread that starts
 *       it ({@link #startingOnThisThread}), are not gated, as today, so nothing waits for them. Phase 2 delivers
 *       synchronously, so the waiting start's thread waits; the delivery queue of phase 3 turns that into deferral
 *       on its loop.</li>
 *   <li><b>Admission.</b> A callback begins only while the start is not retired: once {@code stop()} returned,
 *       nothing new begins (I-Stop). The two kept exceptions pass: {@code onDisconnect}, and the
 *       {@code onParsingError} of a block whose callback was admitted and threw.</li>
 * </ul>
 */
final class GatedListener implements BlockChainDataListener {
    /** True on a thread inside a start's {@code start()}: its notifications are the start's start-up ones. */
    private static final ThreadLocal<Boolean> STARTING = ThreadLocal.withInitial(() -> false);

    private final BlockChainDataListener listener;
    private final AtomicBoolean retired;
    private final ReentrantLock gate;
    /** The last admitted block callback threw: its onParsingError follows, even after retirement. */
    private volatile boolean blockThrew;

    GatedListener(BlockChainDataListener listener, AtomicBoolean retired) {
        this.listener = listener;
        this.retired = retired;
        this.gate = Gates.of(listener);
    }

    /** Runs a start's {@code start()}: what it delivers on this thread meanwhile is not gated. */
    static void startingOnThisThread(Runnable start) {
        boolean outer = STARTING.get();
        STARTING.set(true);
        try {
            start.run();
        } finally {
            STARTING.set(outer);
        }
    }

    /** Runs {@code callback} under the gate if the start may still deliver it. */
    private void deliver(boolean evenRetired, Runnable callback) {
        if (STARTING.get()) {
            if (evenRetired || !retired.get())
                callback.run();
            return;
        }
        gate.lock();
        try {
            if (!evenRetired && retired.get())
                return;
            callback.run();
        } finally {
            gate.unlock();
        }
    }

    private void deliverBlock(Runnable callback) {
        deliver(false, () -> {
            blockThrew = true;
            callback.run();
            blockThrew = false;
        });
    }

    @Override
    public void onBlock(Era era, Block block, List<Transaction> transactions) {
        deliverBlock(() -> listener.onBlock(era, block, transactions));
    }

    @Override
    public void onByronBlock(ByronMainBlock byronBlock) {
        deliverBlock(() -> listener.onByronBlock(byronBlock));
    }

    @Override
    public void onByronEbBlock(ByronEbBlock byronEbBlock) {
        deliverBlock(() -> listener.onByronEbBlock(byronEbBlock));
    }

    @Override
    public void onParsingError(BlockParseRuntimeException e) {
        boolean admittedBlock = blockThrew;
        blockThrew = false;
        deliver(admittedBlock, () -> listener.onParsingError(e));
    }

    @Override
    public void onDisconnect() {
        deliver(true, listener::onDisconnect);
    }

    @Override
    public void onEndorserBlockUnavailable(EndorserBlockUnavailableEvent event) {
        deliver(false, () -> listener.onEndorserBlockUnavailable(event));
    }

    @Override
    public void onRollback(Point point) {
        deliver(false, () -> listener.onRollback(point));
    }

    @Override
    public void batchStarted() {
        deliver(false, listener::batchStarted);
    }

    @Override
    public void batchDone() {
        deliver(false, listener::batchDone);
    }

    @Override
    public void noBlockFound(Point from, Point to) {
        deliver(false, () -> listener.noBlockFound(from, to));
    }

    @Override
    public void intersactFound(Tip tip, Point point) {
        deliver(false, () -> listener.intersactFound(tip, point));
    }

    @Override
    public void intersactNotFound(Tip tip) {
        deliver(false, () -> listener.intersactNotFound(tip));
    }

    @Override
    public void rollforward(Tip tip, BlockHeader blockHeader, byte[] originalHeaderBytes) {
        deliver(false, () -> listener.rollforward(tip, blockHeader, originalHeaderBytes));
    }

    @Override
    public void rollforwardByronEra(Tip tip, ByronBlockHead byronBlockHead, byte[] originalHeaderBytes) {
        deliver(false, () -> listener.rollforwardByronEra(tip, byronBlockHead, originalHeaderBytes));
    }

    @Override
    public void rollforwardByronEra(Tip tip, ByronEbHead byronEbHead, byte[] originalHeaderBytes) {
        deliver(false, () -> listener.rollforwardByronEra(tip, byronEbHead, originalHeaderBytes));
    }

    /** One gate per application listener, by identity; a gate goes when its listener is collected. */
    static final class Gates {
        private static final Map<Key, ReentrantLock> GATES = new HashMap<>();
        private static final ReferenceQueue<Object> COLLECTED = new ReferenceQueue<>();

        private Gates() {
        }

        static synchronized ReentrantLock of(Object listener) {
            for (Object collected; (collected = COLLECTED.poll()) != null; )
                GATES.remove(collected);
            return GATES.computeIfAbsent(new Key(listener, COLLECTED), key -> new ReentrantLock());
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
