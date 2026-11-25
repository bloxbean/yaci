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
            List<DeliveryQueue> queues = List.of(new DeliveryQueue(listener, BUDGET),
                    new DeliveryQueue(listener, BUDGET), new DeliveryQueue(listener, BUDGET));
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
        DeliveryQueue a = new DeliveryQueue(listener, BUDGET);
        DeliveryQueue b = new DeliveryQueue(listener, BUDGET);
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
        }, BUDGET);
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
        }, BUDGET);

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
        DeliveryQueue queue = new DeliveryQueue(halting, BUDGET);
        queue.onRollback(slot(1)); //the listener is busy in this one
        assertThat(halting.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        queue.onRollback(slot(2));
        queue.onRollback(slot(3)); //the halt's report
        queue.haltAtCurrentPosition();
        queue.onRollback(slot(4)); //after the halt: does not enter
        halting.release.countDown();
        waitUntil(() -> halting.slots.size() == 3, 10_000);
        Thread.sleep(200);
        assertThat(halting.slots).containsExactly(1L, 2L, 3L);

        Slots stopping = new Slots();
        stopping.blockAt = 1;
        DeliveryQueue stopQueue = new DeliveryQueue(stopping, BUDGET);
        stopQueue.onRollback(slot(1));
        assertThat(stopping.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        stopQueue.onRollback(slot(2));
        stopQueue.close(); //stop(): no callback is admitted after it returns
        assertThat(stopQueue.reserve(BUDGET, () -> {
        })).as("the backlog's credit is back at once").isTrue();
        stopping.release.countDown();
        Thread.sleep(300);
        assertThat(stopping.slots).containsExactly(1L);
    }

    @Test
    void aStopAfterAHaltWinsAndALateHaltCannotReopenTheQueue() throws Exception {
        Slots listener = new Slots();
        listener.blockAt = 1;
        DeliveryQueue queue = new DeliveryQueue(listener, BUDGET);
        queue.onRollback(slot(1));
        assertThat(listener.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        queue.onRollback(slot(2));
        queue.onRollback(slot(3)); //the halt's report
        queue.haltAtCurrentPosition(); //2 and 3 would still be delivered...
        queue.close(); //...but stop() returned: nothing more is admitted
        queue.haltAtCurrentPosition(); //a late halt changes nothing
        queue.onRollback(slot(4));
        listener.release.countDown();
        Thread.sleep(300);

        assertThat(listener.slots).containsExactly(1L);
    }

    @Test
    void afterAStopOnlyTheCloseOnDisconnectEntersAndAnAdmittedBlockStillGetsItsOnParsingError() throws Exception {
        byte[] bytes = RangeTestBlock.babbage(7, 121, "99".repeat(32), 1000, 0).blockBytes();
        Block block = BlockSerializer.INSTANCE.deserialize(bytes);
        CountDownLatch inBlock = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> calls = new CopyOnWriteArrayList<>();
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
            @Override
            public void onBlock(Era era, Block b, List<com.bloxbean.cardano.yaci.helper.model.Transaction> txs) {
                calls.add("block");
                inBlock.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("the listener failed");
            }

            @Override
            public void onParsingError(com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException e) {
                calls.add("parsingError " + e.getBlockCbor().length);
            }

            @Override
            public void onRollback(Point point) {
                calls.add("rollback");
            }

            @Override
            public void onDisconnect() {
                calls.add("disconnect");
            }
        }, BUDGET);
        DeliveryQueue.withBlockBytes(bytes, () -> queue.onBlock(Era.Babbage, block, List.of()));
        assertThat(inBlock.await(10, TimeUnit.SECONDS)).isTrue();
        queue.close();
        queue.onRollback(slot(5)); //a producer that passed its own retirement check before stop()
        queue.onDisconnect(); //the close
        release.countDown();
        waitUntil(() -> calls.size() == 3, 10_000);
        Thread.sleep(200);

        assertThat(calls).containsExactly("block", "parsingError " + bytes.length, "disconnect");
    }

    @Test
    void aRefusedRequestIsWokenOnlyWhenItsOwnSizeFits() {
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
        }, 1_000);
        AtomicInteger woken = new AtomicInteger();
        assertThat(queue.reserve(600, woken::incrementAndGet)).isTrue();
        assertThat(queue.reserve(500, woken::incrementAndGet)).as("0 < charged < budget, and it does not fit")
                .isFalse();
        assertThat(woken.get()).as("refused: not run at once").isZero();
        queue.release(50); //550 charged: 500 still does not fit
        assertThat(woken.get()).isZero();
        queue.release(50); //500 charged: it fits
        assertThat(woken.get()).isEqualTo(1);
        assertThat(queue.reserve(500, woken::incrementAndGet)).isTrue();
        queue.release(5_000);
        assertThat(woken.get()).as("woken once").isEqualTo(1);
    }

    @Test
    void endorserBlockTransactionsAreChargedToTheirBlocksEntry() throws Exception {
        Block block = BlockSerializer.INSTANCE.deserialize(
                RangeTestBlock.babbage(7, 121, "99".repeat(32), 1000, 0).blockBytes());
        Slots busy = new Slots();
        busy.blockAt = 1;
        DeliveryQueue queue = new DeliveryQueue(busy, 10_000_000);
        queue.onRollback(slot(1)); //holds the drain: the block below stays queued
        assertThat(busy.blocked.await(10, TimeUnit.SECONDS)).isTrue();

        DeliveryQueue.withEndorserBlockBytes(6_000_000, () -> queue.onBlock(Era.Babbage, block, List.of()));

        assertThat(queue.reserve(5_000_000, () -> {
        })).as("6 MB of EB transactions are held").isFalse();
        busy.release.countDown();
    }

    @Test
    void aStartWaitingAtTheGateKeepsItsTurnFirstComeFirstServed() throws Exception {
        Slots listener = new Slots();
        listener.blockAt = 1;
        DeliveryQueue a = new DeliveryQueue(listener, BUDGET);
        DeliveryQueue b = new DeliveryQueue(listener, BUDGET);
        DeliveryQueue c = new DeliveryQueue(listener, BUDGET);
        a.onRollback(slot(1));
        assertThat(listener.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        for (int i = 2; i <= 4; i++)
            a.onRollback(slot(i));
        b.onRollback(slot(100));
        Thread.sleep(100); //b waits first
        c.onRollback(slot(200));
        c.onRollback(slot(201));
        Thread.sleep(100); //then c
        b.onRollback(slot(101));
        listener.release.countDown();
        waitUntil(() -> listener.slots.size() == 8, 10_000);

        assertThat(listener.slots).containsExactly(1L, 100L, 200L, 2L, 101L, 201L, 3L, 4L);
    }

    @Test
    void aTurnKeptForAPrunedStartPassesOn() throws Exception {
        Slots listener = new Slots();
        listener.blockAt = 1;
        DeliveryQueue a = new DeliveryQueue(listener, BUDGET);
        DeliveryQueue b = new DeliveryQueue(listener, BUDGET);
        DeliveryQueue c = new DeliveryQueue(listener, BUDGET);
        a.onRollback(slot(1));
        assertThat(listener.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        b.onRollback(slot(100));
        Thread.sleep(100);
        c.onRollback(slot(200));
        Thread.sleep(100);
        b.close(); //b's turn comes, with nothing left to deliver
        listener.release.countDown();
        waitUntil(() -> listener.slots.size() == 2, 10_000);

        assertThat(listener.slots).containsExactly(1L, 200L);
    }

    @Test
    void aBusyStartGivesUpItsPoolThreadAfterEachQuantum() throws Exception {
        Slots listener = new Slots();
        listener.blockAt = 0;
        DeliveryQueue queue = new DeliveryQueue(listener, BUDGET);
        queue.onRollback(slot(0));
        assertThat(listener.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        for (int i = 1; i < 1_000; i++)
            queue.onRollback(slot(i));
        listener.release.countDown();
        waitUntil(() -> listener.slots.size() == 1_000, 10_000);

        assertThat(queue.drainRuns()).as("a run delivers at most 64 entries, then resubmits")
                .isGreaterThanOrEqualTo(1_000 / 64);
    }

    @Test
    void creditIsReservedBeforeARequestAndNeverWaitedFor() {
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
        }, 1_000);
        AtomicInteger room = new AtomicInteger();
        assertThat(queue.reserve(5_000, room::incrementAndGet)).as("an empty queue admits one request").isTrue();
        assertThat(queue.reserve(1, room::incrementAndGet)).isFalse();
        queue.release(5_000);
        assertThat(room.get()).isEqualTo(1);
        assertThat(queue.reserve(600, room::incrementAndGet)).isTrue();
        assertThat(queue.reserve(400, room::incrementAndGet)).isTrue();
        assertThat(queue.reserve(1, room::incrementAndGet)).isFalse();
    }

    @Test
    void theAssemblerHandsACompletedBlocksEndorserBlockBytesToItsQueueEntry() throws Exception {
        Block certifying = BlockSerializer.INSTANCE.deserialize(FakeN2NPeer.fixture("block-10027.hex"));
        Slots busy = new Slots();
        busy.blockAt = 1;
        DeliveryQueue queue = new DeliveryQueue(busy, 10_000_000);
        queue.onRollback(slot(1)); //holds the drain: the block below stays queued
        assertThat(busy.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        CompleteBlockAssembler.EndorserBlockSource source = new CompleteBlockAssembler.EndorserBlockSource() {
            @Override
            public Block complete(Block block, Point knownParent, AttemptDeadline deadline) {
                return block;
            }

            @Override
            public long transactionBytes(Block complete) {
                return 6_000_000;
            }
        };
        CompleteBlockAssembler assembler = new CompleteBlockAssembler(queue, new EbAnnouncementCache(), source, false,
                new AtomicBoolean(), d -> {
        }, 1_000, 100, 0);

        assembler.onBlock(Era.Conway, certifying, List.of());

        assertThat(queue.reserve(5_000_000, () -> {
        })).as("the 6 MB the resolver received are held with the block").isFalse();
        busy.release.countDown();
    }
}
