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
import static com.bloxbean.cardano.yaci.helper.DeliveryQueue.Grant.CLOSED;
import static com.bloxbean.cardano.yaci.helper.DeliveryQueue.Grant.GRANTED;
import static com.bloxbean.cardano.yaci.helper.DeliveryQueue.Grant.TOO_LARGE;
import static com.bloxbean.cardano.yaci.helper.DeliveryQueue.Grant.WAIT;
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
            List<DeliveryQueue> queues = List.of(new DeliveryQueue(listener, BUDGET, 50),
                    new DeliveryQueue(listener, BUDGET, 50), new DeliveryQueue(listener, BUDGET, 50));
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
        DeliveryQueue a = new DeliveryQueue(listener, BUDGET, 50);
        DeliveryQueue b = new DeliveryQueue(listener, BUDGET, 50);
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
        }, BUDGET, 50);
        self.set(queue);
        AtomicReference<Object> ended = new AtomicReference<>();
        queue.afterTerminal(ended::set);

        queue.batchDone(rangeA);
        waitUntil(() -> ended.get() != null, 10_000);

        assertThat(seen).containsExactly("inside A true, B false");
        assertThat(ended.get()).isSameAs(rangeA);
        assertThat(queue.inTerminalCallbackOf(rangeA)).as("outside the callback").isFalse();
    }

    @Test
    void anErrorFromTheListenerClosesDeliveryAndReportsTheOriginalFailure() throws Exception {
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
            }

            @Override
            public void onRollback(Point point) {
                calls.add("rollback");
            }
        }, BUDGET, 50);

        AtomicReference<Throwable> failure = new AtomicReference<>();
        queue.listenerFailure(failure::set);
        queue.onBlock(Era.Babbage, block, List.of());
        queue.batchDone();
        queue.onRollback(slot(5));
        waitUntil(() -> failure.get() != null, 5000);
        assertThat(failure.get()).isInstanceOf(AssertionError.class).hasMessage("an Error from the listener");
        assertThat(calls).containsExactly("block");
    }

    @Test
    void aHaltDeliversWhatWasQueuedUpToItsReportAStopDeliversNothingMore() throws Exception {
        Slots halting = new Slots();
        halting.blockAt = 1;
        DeliveryQueue queue = new DeliveryQueue(halting, BUDGET, 50);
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
        DeliveryQueue stopQueue = new DeliveryQueue(stopping, BUDGET, 50);
        stopQueue.onRollback(slot(1));
        assertThat(stopping.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        stopQueue.onRollback(slot(2));
        stopQueue.close(); //stop(): no callback is admitted after it returns
        assertThat(stopQueue.reserve(1, new Object(), () -> {
        })).as("a closed queue grants nothing").isEqualTo(CLOSED);
        stopping.release.countDown();
        Thread.sleep(300);
        assertThat(stopping.slots).containsExactly(1L);
    }

    @Test
    void aStopAfterAHaltWinsAndALateHaltCannotReopenTheQueue() throws Exception {
        Slots listener = new Slots();
        listener.blockAt = 1;
        DeliveryQueue queue = new DeliveryQueue(listener, BUDGET, 50);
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
        }, BUDGET, 50);
        queue.block(Era.Babbage, block, List.of(), bytes);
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
        }, 1_000, 0);
        AtomicInteger woken = new AtomicInteger();
        assertThat(queue.reserve(600, new Object(), woken::incrementAndGet)).isEqualTo(GRANTED);
        assertThat(queue.reserve(500, new Object(), woken::incrementAndGet)).as("0 < charged < budget, and it does not fit")
                .isEqualTo(WAIT);
        assertThat(woken.get()).as("refused: not run at once").isZero();
        queue.release(50); //550 charged: 500 still does not fit
        assertThat(woken.get()).isZero();
        queue.release(50); //500 charged: it fits
        assertThat(woken.get()).isEqualTo(1);
        assertThat(queue.reserve(500, new Object(), woken::incrementAndGet)).isEqualTo(GRANTED);
        queue.release(5_000);
        assertThat(woken.get()).as("woken once").isEqualTo(1);
    }

    @Test
    void anEntryIsChargedItsBytesAndKForEachTransaction() throws Exception {
        Block block = BlockSerializer.INSTANCE.deserialize(
                RangeTestBlock.babbage(7, 121, "99".repeat(32), 1000, 0).blockBytes());
        Slots busy = new Slots();
        busy.blockAt = 1;
        DeliveryQueue queue = new DeliveryQueue(busy, 10_000_000, 50);
        queue.onRollback(slot(1)); //holds the drain: the block below stays queued
        assertThat(busy.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        List<com.bloxbean.cardano.yaci.helper.model.Transaction> twoThousand = java.util.Collections.nCopies(2_000,
                com.bloxbean.cardano.yaci.helper.model.Transaction.builder().build());

        queue.block(Era.Babbage, block, twoThousand, new byte[1_000]); //1 kB on the wire, 2,000 transactions

        assertThat(queue.reserve(5_000_000, new Object(), () -> {
        })).as("6 MB of heap estimated for the queued block").isEqualTo(WAIT);
        busy.release.countDown();
    }

    @Test
    void aStartWaitingAtTheGateKeepsItsTurnFirstComeFirstServed() throws Exception {
        Slots listener = new Slots();
        listener.blockAt = 1;
        DeliveryQueue a = new DeliveryQueue(listener, BUDGET, 50);
        DeliveryQueue b = new DeliveryQueue(listener, BUDGET, 50);
        DeliveryQueue c = new DeliveryQueue(listener, BUDGET, 50);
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
        DeliveryQueue a = new DeliveryQueue(listener, BUDGET, 50);
        DeliveryQueue b = new DeliveryQueue(listener, BUDGET, 50);
        DeliveryQueue c = new DeliveryQueue(listener, BUDGET, 50);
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
        DeliveryQueue queue = new DeliveryQueue(listener, BUDGET, 50);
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
        }, 1_000, 0); //windows only: the whole budget is the window part
        AtomicInteger room = new AtomicInteger();
        assertThat(queue.reserve(5_000, new Object(), room::incrementAndGet)).as("an empty queue admits one request")
                .isEqualTo(GRANTED);
        assertThat(queue.reserve(1, new Object(), room::incrementAndGet)).isEqualTo(WAIT);
        queue.release(5_000);
        assertThat(room.get()).isEqualTo(1);
        assertThat(queue.reserve(600, new Object(), room::incrementAndGet)).isEqualTo(GRANTED);
        assertThat(queue.reserve(400, new Object(), room::incrementAndGet)).isEqualTo(GRANTED);
        assertThat(queue.reserve(1, new Object(), room::incrementAndGet)).isEqualTo(WAIT);
    }


    // ---- review round 7 ----

    @Test
    void anOversizedRequestWaitsForQueuedMarkersAndIsWokenByTheLastOnesRemoval() throws Exception {
        Slots listener = new Slots();
        listener.blockAt = 1;
        DeliveryQueue queue = new DeliveryQueue(listener, 1_000, 50);
        queue.onRollback(slot(1)); //being delivered: blocked
        assertThat(listener.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        queue.onRollback(slot(2)); //a marker still queued: nothing charged, but the queue is not empty
        AtomicInteger woken = new AtomicInteger();

        assertThat(queue.reserve(5_000, new Object(), woken::incrementAndGet)).as("larger than the budget, markers queued")
                .isEqualTo(WAIT);
        listener.release.countDown();
        waitUntil(() -> woken.get() == 1, 10_000);
        assertThat(queue.reserve(5_000, new Object(), woken::incrementAndGet)).as("the queue is empty now").isEqualTo(GRANTED);
    }

    @Test
    void aClosedQueueGrantsNeitherCreditNorDirectDeliveryAndWakesNoHeldRequest() {
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
        }, 1_000, 50);
        AtomicInteger woken = new AtomicInteger();
        assertThat(queue.reserve(900, new Object(), woken::incrementAndGet)).isEqualTo(GRANTED);
        assertThat(queue.reserve(900, new Object(), woken::incrementAndGet)).isEqualTo(WAIT);

        queue.close();
        queue.release(900);

        assertThat(woken.get()).as("the held request is not woken").isZero();
        assertThat(queue.reserve(1, new Object(), woken::incrementAndGet)).isEqualTo(CLOSED);
        assertThat(queue.deliverDirectlyIfDrained()).isEqualTo(CLOSED);
        AtomicInteger drained = new AtomicInteger();
        queue.whenDrained(drained::incrementAndGet);
        assertThat(drained.get()).as("no wait registered or run").isZero();
    }

    @Test
    void aGrantMadeAfterADrainEndedStaysWithThatStart() throws Exception {
        Slots listener = new Slots();
        DeliveryQueue a = new DeliveryQueue(listener, BUDGET, 50);
        DeliveryQueue c = new DeliveryQueue(listener, BUDGET, 50);
        DeliveryQueue x = new DeliveryQueue(listener, BUDGET, 50); //holds the gate, from the test, with no entries
        DeliveryQueue.Gate gate = DeliveryQueue.Gate.of(listener);
        CountDownLatch done = new CountDownLatch(1);
        a.idleHook = idle -> { //a's drain ended empty; its idle notification has not run yet
            a.idleHook = Runnable::run;
            assertThat(gate.enterOrWait(x)).isTrue();
            a.onRollback(slot(11)); //a's backlog, and a new drain that waits at the gate
            waitUntilQuietly(() -> gate.waiting() == 1);
            c.onRollback(slot(21));
            waitUntilQuietly(() -> gate.waiting() == 2);
            synchronized (gate) { //a's new drain cannot enter before the stale notification has run
                gate.exit(x); //the turn is kept for a, first in line
                idle.run(); //stale: a has a backlog now
            }
            done.countDown();
        };
        a.onRollback(slot(10));
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        waitUntil(() -> listener.slots.size() == 3, 10_000);

        assertThat(listener.slots).containsExactly(10L, 11L, 21L);
    }

    @Test
    void aHaltDropsARegisteredDrainWait() throws Exception {
        Slots listener = new Slots();
        listener.blockAt = 1;
        DeliveryQueue queue = new DeliveryQueue(listener, BUDGET, 50);
        queue.onRollback(slot(1));
        assertThat(listener.blocked.await(10, TimeUnit.SECONDS)).isTrue();
        AtomicInteger drained = new AtomicInteger();
        queue.whenDrained(drained::incrementAndGet); //D4c waiting for the drain
        AtomicInteger room = new AtomicInteger();
        queue.reserve(BUDGET + 1, room, room::incrementAndGet); //a window waiting for credit

        queue.haltAtCurrentPosition();
        listener.release.countDown();
        waitUntil(() -> queue.deliverDirectlyIfDrained() == CLOSED, 10_000);
        Thread.sleep(200);

        assertThat(drained.get()).as("D4c does not start after a halt").isZero();
        assertThat(room.get()).isZero();
    }

    // ---- phase 3: waiting certifying blocks (D2 commit rule) and staged credit (D5) ----

    private static final class Outcomes implements BlockChainDataListener {
        final List<String> calls = new CopyOnWriteArrayList<>();

        @Override
        public void onBlock(Era era, Block block, List<com.bloxbean.cardano.yaci.helper.model.Transaction> txs) {
            calls.add(block.getLeiosEndorserBlock() != null ? "complete" : "as received");
        }

        @Override
        public void onEndorserBlockUnavailable(
                com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent event) {
            calls.add(event.getOutcome().name());
        }

        @Override
        public void onRollback(Point point) {
            calls.add("rollback");
        }
    }

    private static WaitingBlock waiting(long budgetMillis) throws Exception {
        byte[] bytes = RangeTestBlock.babbage(7, 121, "99".repeat(32), 1000, 0).blockBytes();
        Block block = BlockSerializer.INSTANCE.deserialize(bytes);
        return new WaitingBlock(Era.Babbage, block, List.of(), TimeUnit.MILLISECONDS.toNanos(budgetMillis));
    }

    private static Block completed(WaitingBlock waiting) {
        return waiting.block.toBuilder().leiosEndorserBlock(
                com.bloxbean.cardano.yaci.core.model.LeiosEndorserBlockRef.builder().ebHash("00").build()).build();
    }

    private static com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent event(String outcome) {
        return com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent.builder()
                .outcome(com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent.Outcome
                        .valueOf(outcome)).build();
    }

    /** A queue whose front is {@code waiting}, once it got there (its budget then runs). */
    private static DeliveryQueue queueWithFront(BlockChainDataListener listener, WaitingBlock waiting)
            throws Exception {
        DeliveryQueue queue = new DeliveryQueue(listener, BUDGET, 50);
        CountDownLatch atFront = new CountDownLatch(1);
        queue.onFrontReached(reached -> atFront.countDown());
        queue.waitFor(waiting, new byte[100]);
        assertThat(atFront.await(10, TimeUnit.SECONDS)).isTrue();
        return queue;
    }

    @Test
    void aSuccessAfterTheFrontsDeadlineLosesToIt() throws Exception {
        Outcomes listener = new Outcomes();
        WaitingBlock waiting = waiting(20);
        DeliveryQueue queue = queueWithFront(listener, waiting);
        Thread.sleep(50); //the deadline passed; its timer has not run yet

        assertThat(queue.commit(waiting, completed(waiting), List.of(), 100, 0)).as("late").isFalse();
        assertThat(queue.expire(waiting, true, event("DELIVERED_WITHOUT_EB_TXS"))).isTrue();
        waitUntil(() -> listener.calls.size() == 2, 10_000);

        assertThat(listener.calls).containsExactly("DELIVERED_WITHOUT_EB_TXS", "as received");
    }

    @Test
    void theDeadlineLosesToASuccessCommittedFirst() throws Exception {
        Outcomes listener = new Outcomes();
        WaitingBlock waiting = waiting(10_000);
        DeliveryQueue queue = queueWithFront(listener, waiting);

        assertThat(queue.commit(waiting, completed(waiting), List.of(), 100, 0)).isTrue();
        assertThat(queue.expire(waiting, false, event("SYNC_HALTED"))).isFalse();
        assertThat(queue.retrying(waiting, event("RETRYING"))).isFalse();
        waitUntil(() -> listener.calls.size() == 1, 10_000);

        assertThat(listener.calls).containsExactly("complete");
    }

    @Test
    void aStopWinsOverAResultThatArrivesAfterIt() throws Exception {
        Outcomes listener = new Outcomes();
        WaitingBlock waiting = waiting(10_000);
        DeliveryQueue queue = queueWithFront(listener, waiting);

        queue.close();

        assertThat(queue.commit(waiting, completed(waiting), List.of(), 100, 0)).isFalse();
        assertThat(waiting.state).isEqualTo(WaitingBlock.State.CANCELLED);
        Thread.sleep(200);
        assertThat(listener.calls).isEmpty();
    }

    @Test
    void aHaltAtTheFrontKeepsTheReportsBeforeItAndDropsEverythingBehind() throws Exception {
        Outcomes listener = new Outcomes();
        WaitingBlock waiting = waiting(10_000);
        DeliveryQueue queue = queueWithFront(listener, waiting);
        queue.onRollback(slot(5)); //behind the waiting block

        assertThat(queue.retrying(waiting, event("RETRYING"))).isTrue();
        assertThat(queue.retrying(waiting, event("RETRYING"))).isTrue();
        assertThat(queue.expire(waiting, false, event("SYNC_HALTED"))).isTrue();
        queue.onRollback(slot(6)); //after the halt: does not enter
        waitUntil(() -> listener.calls.size() == 3, 10_000);
        Thread.sleep(200);

        assertThat(listener.calls).containsExactly("RETRYING", "RETRYING", "SYNC_HALTED");
        assertThat(queue.reserve(1, new Object(), () -> {
        })).isEqualTo(CLOSED);
    }

    @Test
    void anAbandonedRequestsCreditIsReleasedOnlyOnceItHasSettled() {
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
        }, 1_000, 50);
        assertThat(queue.reserveFront(900)).isEqualTo(GRANTED);
        LeiosFetchEndorserBlocks.Credit credit = new LeiosFetchEndorserBlocks.Credit(queue, 900);
        credit.requests(2);
        AtomicInteger woken = new AtomicInteger();
        assertThat(queue.reservePrefetch(500, new Object(), woken::incrementAndGet)).isEqualTo(WAIT);

        credit.used(); //the attempt was given up: two requests are still written
        credit.settled();
        assertThat(woken.get()).as("one request still holds it").isZero();
        credit.settled(); //its reply was drained
        assertThat(woken.get()).isEqualTo(1);
        credit.settled();
        credit.used();
        assertThat(queue.reservePrefetch(500, new Object(), () -> {
        })).as("released once").isEqualTo(GRANTED);
        assertThat(queue.reservePrefetch(1, new Object(), () -> {
        })).as("and not twice").isEqualTo(WAIT);
    }

    @Test
    void theFrontsFetchIsAlwaysAdmittedAndFetchesAheadKeepToTheirPart() {
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
        }, 1_000, 50);
        assertThat(queue.reservePrefetch(400, this, () -> {
        })).isEqualTo(GRANTED);
        assertThat(queue.reservePrefetch(200, this, () -> {
        })).as("beyond the prefetch half").isEqualTo(WAIT);
        assertThat(queue.reserveFront(5_000)).as("the front, over the budget").isEqualTo(GRANTED);
        queue.releasePrefetch(400);
        queue.releasePrefetch(5_000);
        assertThat(queue.reservePrefetch(450, this, () -> {
        })).isEqualTo(GRANTED);
        assertThat(queue.reservePrefetch(501, new Object(), () -> {
        })).as("larger than the whole part: never ahead, and no wait").isEqualTo(TOO_LARGE);
    }

    @Test
    void neitherPartTakesTheOthersRoom() {
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
        }, 1_000, 40);
        List<String> woken = new CopyOnWriteArrayList<>();
        assertThat(queue.reservePrefetch(400, this, () -> {
        })).isEqualTo(GRANTED); //the whole prefetch part
        assertThat(queue.reservePrefetch(100, this, () -> woken.add("EB stage"))).isEqualTo(WAIT);
        assertThat(queue.reserve(600, new Object(), () -> {
        })).as("a window: its part is untouched by the waiting EB stage").isEqualTo(GRANTED);
        assertThat(queue.reserve(1, new Object(), () -> woken.add("window"))).isEqualTo(WAIT);

        queue.release(600);
        assertThat(woken).as("a window's room wakes windows only").containsExactly("window");
        queue.releasePrefetch(400);
        assertThat(woken).containsExactly("window", "EB stage");
    }

    @Test
    void aTransactionStageThatCannotFitBesideItsOwnEbRequestIsTooLargeNotAWait() {
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
        }, 1_000, 50);
        assertThat(queue.reservePrefetch(300, this, () -> {
        })).isEqualTo(GRANTED); //the EB request, held until its attempt ends
        assertThat(queue.reservePrefetch(250, 300, new Object(), () -> {
        })).as("300 + 250 > 500: no release could admit it (Codex F41)").isEqualTo(TOO_LARGE);
        assertThat(queue.reservePrefetch(200, 300, new Object(), () -> {
        })).isEqualTo(GRANTED);
    }

    @Test
    void aDirectHaltReportRacingAStopThatWonIsDroppedAndNothingHangs() {
        List<String> calls = new CopyOnWriteArrayList<>();
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
            @Override
            public void onEndorserBlockUnavailable(
                    com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent event) {
                calls.add(event.getOutcome().name());
            }

            @Override
            public void onDisconnect() {
                calls.add("disconnect");
            }
        }, 1_000, 50);
        assertThat(queue.deliverDirectlyIfDrained()).isEqualTo(GRANTED); //D4c's direct path
        queue.close(); //a stop() from another thread wins the race (Codex F45: the chosen behaviour, I-Stop)

        queue.onEndorserBlockUnavailable(event("SYNC_HALTED"));
        queue.disconnect(true, false); //the retired start's close

        assertThat(calls).as("the report is not admitted; the close passes as after any stop")
                .containsExactly("disconnect");
    }

    @Test
    void aStopLandingBetweenADirectHaltsAdmissionAndItsDeliveryDropsTheReportAndTheClose() throws Exception {
        List<String> calls = new CopyOnWriteArrayList<>();
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
            @Override
            public void onEndorserBlockUnavailable(
                    com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent event) {
                calls.add(event.getOutcome().name());
            }

            @Override
            public void onDisconnect() {
                calls.add("disconnect");
            }
        }, 1_000, 50);
        assertThat(queue.deliverDirectlyIfDrained()).isEqualTo(GRANTED);
        CountDownLatch admitted = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        queue.afterDirectAdmission = () -> { //the halt is recorded; delivery has not begun
            admitted.countDown();
            try {
                stopped.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        Thread protocol = new Thread(() -> queue.onEndorserBlockUnavailable(event("SYNC_HALTED")));
        protocol.start();
        assertThat(admitted.await(10, TimeUnit.SECONDS)).isTrue();

        Thread stopper = new Thread(() -> {
            queue.close(); //stop() from another thread, between the halt's admission and its delivery
            queue.disconnect(true, false); //the retired start's close
            stopped.countDown();
        });
        stopper.start();
        stopper.join(5_000);
        protocol.join(5_000);

        assertThat(protocol.isAlive() || stopper.isAlive()).as("both threads complete").isFalse();
        assertThat(calls).as("Codex F45/F57: the stop won; nothing after it, not even the close").isEmpty();
    }

    @Test
    void thePartIsRoundedDownOnceNotBeforeMultiplying() {
        assertThat(DeliveryQueue.prefetchPart(10_099, 50)).as("Codex F44").isEqualTo(5_049);
        assertThat(DeliveryQueue.prefetchPart(Long.MAX_VALUE, 100)).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void atAZeroShareNothingGoesAheadAndNoWaitIsLeft() {
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
        }, 1_000, 0);
        assertThat(queue.reservePrefetch(1, this, () -> {
        })).isEqualTo(TOO_LARGE);
        assertThat(queue.reserve(1_000, new Object(), () -> {
        })).as("windows keep the whole budget").isEqualTo(GRANTED);
        assertThat(queue.reserveFront(700)).as("the front is still fetched").isEqualTo(GRANTED);
    }

    @Test
    void theHeaderReservationNeverHoldsBackARangesOneOversizedWindow() {
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
        }, 4_324, 50);
        assertThat(queue.reserveFixed(3_300)).isEqualTo(GRANTED); //k = 1: three headers
        assertThat(queue.reserve(2_048, new Object(), () -> {
        })).as("a legal one-block window beyond what is left").isEqualTo(GRANTED);
        queue.release(2_048);
        queue.releaseFixed(3_300);
        assertThat(queue.reserve(4_324, new Object(), () -> {
        })).isEqualTo(GRANTED);
    }

    @Test
    void anIsolatedAttemptFailingAfterItsFirstBatchReleasesItsWholeReservation() {
        DeliveryQueue queue = new DeliveryQueue(new BlockChainDataListener() {
        }, 1_000, 50);
        assertThat(queue.reserveFront(900)).isEqualTo(GRANTED); //the transaction stage, three batches
        LeiosFetchEndorserBlocks.Credit credit = new LeiosFetchEndorserBlocks.Credit(queue, 900);
        credit.requests(1); //one at a time: only the first batch was submitted
        credit.settled(); //the connection closed under it
        credit.used(); //the attempt failed: the other two were never submitted

        assertThat(queue.reservePrefetch(500, new Object(), () -> {
        })).as("nothing left charged in the prefetch part").isEqualTo(GRANTED);
    }

    private static void waitUntilQuietly(java.util.function.BooleanSupplier condition) {
        try {
            waitUntil(condition, 10_000);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
