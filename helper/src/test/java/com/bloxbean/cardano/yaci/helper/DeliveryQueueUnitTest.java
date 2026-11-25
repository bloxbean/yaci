package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.bloxbean.cardano.yaci.helper.EndorserBlockResolverTest.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

/** {@link DeliveryQueue} on its own: the gate's turns, terminal identity, throwables, halt position, pruning. */
class DeliveryQueueUnitTest {
    private static final long BUDGET = 32L << 20;

    /** Records rollback slots; blocks on the slot {@code blockAt} until {@code release}. */
    private static final class Slots implements BlockChainDataListener {
        final List<Long> slots = new CopyOnWriteArrayList<>();
        volatile long blockAt = -1;
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public void onRollback(Point point) {
            slots.add(point.getSlot());
            if (point.getSlot() == blockAt) {
                blocked.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static Point slot(long slot) {
        return new Point(slot, "00");
    }

    @Test
    void startsSharingAListenerUnderContentionNeverStall() throws Exception {
        for (int round = 0; round < 10; round++) {
            Slots listener = new Slots();
            List<DeliveryQueue> queues = List.of(new DeliveryQueue(listener, () -> false, BUDGET),
                    new DeliveryQueue(listener, () -> false, BUDGET), new DeliveryQueue(listener, () -> false, BUDGET));
            List<Thread> producers = queues.stream().map(queue -> new Thread(() -> {
                for (int i = 0; i < 500; i++)
                    queue.onRollback(slot(i));
            })).toList();
            producers.forEach(Thread::start);
            for (Thread producer : producers)
                producer.join();
            waitUntil(() -> listener.slots.size() == 1_500, 10_000);
        }
    }

    @Test
    void aStartWaitingAtTheGateGetsTheNextTurn() throws Exception {
        Slots listener = new Slots();
        listener.blockAt = 1;
        DeliveryQueue a = new DeliveryQueue(listener, () -> false, BUDGET);
        DeliveryQueue b = new DeliveryQueue(listener, () -> false, BUDGET);
        a.onRollback(slot(1));
        assertThat(listener.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        a.onRollback(slot(2));
        a.onRollback(slot(3));
        b.onRollback(slot(1_000));
        Thread.sleep(100); //b's drain finds the gate held and waits
        listener.release.countDown();
        waitUntil(() -> listener.slots.size() == 4, 10_000);

        assertThat(listener.slots).containsExactly(1L, 1_000L, 2L, 3L);
    }

    @Test
    void aTerminalCallbackKnowsTheRangeItEnds() throws Exception {
        Object rangeA = new Object();
        Object rangeB = new Object();
        AtomicReference<DeliveryQueue> self = new AtomicReference<>();
        List<String> seen = new CopyOnWriteArrayList<>();
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
            @Override
            public void batchDone() {
                seen.add("inside A " + self.get().inTerminalCallbackOf(rangeA) + ", B "
                        + self.get().inTerminalCallbackOf(rangeB));
            }
        }, () -> false, BUDGET);
        self.set(queue);
        AtomicReference<Object> ended = new AtomicReference<>();
        queue.afterTerminal(ended::set);

        DeliveryQueue.ending(rangeA, queue::batchDone);
        waitUntil(() -> ended.get() != null, 10_000);

        assertThat(seen).containsExactly("inside A true, B false");
        assertThat(ended.get()).isSameAs(rangeA);
        assertThat(queue.inTerminalCallbackOf(rangeA)).as("outside the callback").isFalse();
    }

    @Test
    void anErrorFromTheListenerIsLoggedAndLaterEntriesAreStillDelivered() throws Exception {
        Block block = BlockSerializer.INSTANCE.deserialize(
                RangeTestBlock.babbage(7, 121, "99".repeat(32), 1000, 0).blockBytes());
        List<String> calls = new CopyOnWriteArrayList<>();
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
            @Override
            public void onBlock(Era era, Block b, List<com.bloxbean.cardano.yaci.helper.model.Transaction> txs) {
                calls.add("block");
                throw new AssertionError("an Error from the listener");
            }

            @Override
            public void batchDone() {
                calls.add("batchDone");
                throw new StackOverflowError();
            }

            @Override
            public void onRollback(Point point) {
                calls.add("rollback");
            }
        }, () -> false, BUDGET);

        queue.onBlock(Era.Babbage, block, List.of());
        queue.batchDone();
        queue.onRollback(slot(5));
        waitUntil(() -> calls.size() == 3, 10_000);

        assertThat(calls).containsExactly("block", "batchDone", "rollback");
    }

    @Test
    void aHaltDeliversWhatWasQueuedUpToItsReportAStopDeliversNothingMore() throws Exception {
        Slots halting = new Slots();
        halting.blockAt = 1;
        AtomicBoolean retired = new AtomicBoolean();
        DeliveryQueue queue = new DeliveryQueue(halting, retired::get, BUDGET);
        queue.onRollback(slot(1)); //the listener is busy in this one
        assertThat(halting.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        queue.onRollback(slot(2));
        queue.onRollback(slot(3)); //the halt's report
        queue.closeAtCurrentPosition();
        queue.onRollback(slot(4)); //after the halt
        retired.set(true);
        queue.prune();
        halting.release.countDown();
        waitUntil(() -> halting.slots.size() == 3, 10_000);
        Thread.sleep(200);
        assertThat(halting.slots).containsExactly(1L, 2L, 3L);

        Slots stopping = new Slots();
        stopping.blockAt = 1;
        AtomicBoolean stopped = new AtomicBoolean();
        DeliveryQueue stopQueue = new DeliveryQueue(stopping, stopped::get, BUDGET);
        stopQueue.onRollback(slot(1));
        assertThat(stopping.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        stopQueue.onRollback(slot(2));
        stopped.set(true); //stop(): no callback is admitted after it returns
        stopQueue.prune();
        assertThat(stopQueue.reserve(BUDGET)).as("the backlog's credit is back at once").isTrue();
        stopping.release.countDown();
        Thread.sleep(300);
        assertThat(stopping.slots).containsExactly(1L);
    }

    @Test
    void creditIsReservedBeforeARequestAndNeverWaitedFor() {
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
        }, () -> false, 1_000);
        assertThat(queue.reserve(5_000)).as("an empty queue admits one request").isTrue();
        assertThat(queue.reserve(1)).isFalse();
        AtomicInteger room = new AtomicInteger();
        queue.whenRoom(room::incrementAndGet);
        queue.release(5_000);
        assertThat(room.get()).isEqualTo(1);
        assertThat(queue.reserve(600)).isTrue();
        assertThat(queue.reserve(400)).isTrue();
        assertThat(queue.reserve(1)).isFalse();
    }
}
