package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.bloxbean.cardano.yaci.helper.EndorserBlockResolverTest.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0018 phase 3: certifying blocks wait in the delivery queue, their EBs over LeiosFetch on the main connection
 * (D2, D3), with the front's budget, its attempts and one outcome; close classification (V6) and the stall watchdog.
 * Musashi w49 blocks 31395 and 31396: 31396 certifies the EB 31395 announced. 31395 certifies too, but its parent is
 * not read here: it goes to the side connection (D4b's lookup comes with phase 4), where the fake peer's EB does not
 * match it, so in skip mode it is delivered as received after its budget, and 31396 then uses the main connection.
 */
class WaitingBlocksTest {
    private FakeRangePeer peer;
    private RangeRecorder listener;
    private BlockRangeSync sync;
    private List<RangeTestBlock> c;

    @BeforeEach
    void setUp() throws Exception {
        peer = new FakeRangePeer();
        peer.acceptV16 = true;
        listener = new RangeRecorder();
        c = List.of(RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31395.hex")),
                RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31396.hex")));
        peer.select(c);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (sync != null)
            sync.stop();
        peer.close();
    }

    private void serveTheEndorserBlock() throws Exception {
        peer.leiosBlockReply = FakeN2NPeer.fixture("msg-leios-block-d0a14566.hex");
        peer.leiosTxsReply = FakeN2NPeer.fixture("msg-leios-block-txs-d0a14566.hex");
    }

    private void start(LeiosConfig.LeiosConfigBuilder config, StartConnection.Timings timings) {
        start(config, timings, 1_500);
    }

    private void start(LeiosConfig.LeiosConfigBuilder config, StartConnection.Timings timings, long budgetMillis) {
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC, config.oneConnection(true).build(),
                NodeClientConfig.builder().initialRetryDelayMs(100).build(), budgetMillis, 200);
        sync.timings(timings);
        sync.start(listener);
    }

    private long leiosFetchMessages(int connection) {
        return peer.received.stream().filter(r -> r.connection() == connection && r.protocol() == 19).count();
    }

    @Test
    void aCertifyingBlockWaitsInTheQueueAndCompletesOverTheMainConnection() throws Exception {
        serveTheEndorserBlock();
        start(LeiosConfig.builder().skipUnavailableEndorserBlocks(true), StartConnection.Timings.DEFAULT);

        sync.fetch(c.get(0).point(), c.get(1).point()); //31395 is read first: 31396's parent announcement is known
        waitUntil(listener::ended, 20_000);

        List<String> calls = listener.withoutDisconnects();
        assertThat(calls.subList(calls.size() - 3, calls.size())).containsExactly("block " + c.get(0).hash(),
                "block " + c.get(1).hash(), "batchDone");
        assertThat(listener.blocks.get(1).getTransactionBodies()).hasSize(236);
        assertThat(leiosFetchMessages(1)).as("31396's EB and its transactions, on the main connection")
                .isEqualTo(2);
    }

    @Test
    void aPeerThatClosesOnEveryEndorserBlockRequestEndsInTodaysHaltWithinTheBudget() throws Exception {
        peer.closeOnLeiosFetch = connection -> true;
        //31395's parent is not served: its lookup searches 1,000-slot windows from slot 655205 down to 0, 1-2 s
        //here, so the budget is well above that for a first attempt to fail and be retried before the halt
        start(LeiosConfig.builder(), StartConnection.Timings.DEFAULT, 6_000);
        long began = System.nanoTime();

        sync.fetch(c.get(0).point(), c.get(1).point());
        waitUntil(() -> listener.calls.contains("unavailable SYNC_HALTED"), 20_000);
        Thread.sleep(2_000); //the halt's retirement closes the connection meanwhile

        assertThat(System.nanoTime() - began).isLessThan(TimeUnit.SECONDS.toNanos(12));
        List<String> calls = listener.calls; //raw: a halted start delivers nothing after SYNC_HALTED (F16, C25)
        int started = calls.indexOf("batchStarted");
        assertThat(started).isNotNegative();
        assertThat(calls.subList(0, started)).allMatch("disconnect"::equals); //the start-up notifications, as today
        assertThat(calls.subList(started + 1, calls.size() - 1)).isNotEmpty()
                .allMatch(call -> call.equals("unavailable RETRYING") || call.equals("disconnect"));
        assertThat(calls).last().isEqualTo("unavailable SYNC_HALTED");
        assertThat(sync.isRunning()).isFalse();
    }

    @Test
    void inSkipModeThePeerThatClosesOnEveryRequestGetsTheBlockDeliveredAsReceived() throws Exception {
        peer.closeOnLeiosFetch = connection -> true;
        start(LeiosConfig.builder().skipUnavailableEndorserBlocks(true), StartConnection.Timings.DEFAULT);

        sync.fetch(c.get(0).point(), c.get(1).point());
        waitUntil(listener::ended, 20_000);

        List<String> calls = listener.withoutDisconnects();
        int first = calls.indexOf("block " + c.get(0).hash());
        int skip = calls.lastIndexOf("unavailable DELIVERED_WITHOUT_EB_TXS");
        assertThat(first).isPositive();
        assertThat(skip).isGreaterThan(first);
        assertThat(calls.subList(first + 1, skip)).as("31396 over the main connection: each close a failed attempt")
                .isNotEmpty().allMatch("unavailable RETRYING"::equals);
        assertThat(calls.subList(skip + 1, calls.size())).containsExactly("block " + c.get(1).hash(), "batchDone");
        assertThat(listener.blocks.get(1).getLeiosEndorserBlock()).as("as received").isNull();
        assertThat(listener.count("disconnect")).as("each close with LeiosFetch outstanding is private (V6)")
                .isEqualTo(1);
    }

    @Test
    void theFrontsDeadlineExpiresWhileDisconnectedAndItsSkipIsDeliveredAtOnce() throws Exception {
        peer.closeOnLeiosFetch = connection -> true;
        for (int i = 2; i < 200; i++)
            peer.closeBeforeHandshake.add(i); //no reconnect succeeds
        start(LeiosConfig.builder().skipUnavailableEndorserBlocks(true), StartConnection.Timings.DEFAULT);

        sync.fetch(c.get(0).point(), c.get(1).point());
        waitUntil(listener::ended, 20_000);

        assertThat(listener.withoutDisconnects()).contains("unavailable DELIVERED_WITHOUT_EB_TXS",
                "block " + c.get(1).hash());
        assertThat(listener.withoutDisconnects()).last().isEqualTo("batchDone");
    }

    @Test
    void aPrivateCloseThatDoesNotReconnectWithinThePromotionTimeIsReportedOnce() throws Exception {
        serveTheEndorserBlock();
        peer.closeOnLeiosFetch = connection -> connection == 1;
        CountDownLatch handshake = new CountDownLatch(1);
        peer.holdHandshake = handshake; //the reconnect's handshake waits past the promotion
        start(LeiosConfig.builder().skipUnavailableEndorserBlocks(true), new StartConnection.Timings(300, 30_000));

        sync.fetch(c.get(0).point(), c.get(1).point());
        waitUntil(() -> leiosFetchMessages(1) >= 1, 10_000); //the main connection's EB request: it closes
        Thread.sleep(800); //past the promotion: genuine for good
        handshake.countDown();
        waitUntil(() -> listener.ended() && listener.count("disconnect") == 2, 20_000);

        assertThat(listener.count("disconnect")).as("the promoted loss, in its place in the queue").isEqualTo(2);
        assertThat(listener.blocks.get(1).getTransactionBodies()).as("completed after the reconnect").hasSize(236);
    }

    @Test
    void aStalledWindowWithHealthyKeepAlivesIsReplacedPrivately() throws Exception {
        List<RangeTestBlock> chain = WindowedRangeTest.chain(10);
        peer.select(chain);
        AtomicInteger requests = new AtomicInteger();
        peer.holdRange = r -> r.connection() == 1 && requests.incrementAndGet() == 3; //the window, never answered
        start(LeiosConfig.builder().securityParameter(3).windowBlocks(20).windowsInFlight(1),
                new StartConnection.Timings(15_000, 30_000, 1_000));

        sync.fetch(chain.get(0).point(), chain.get(9).point());
        waitUntil(listener::ended, 20_000);

        assertThat(peer.connections.get()).as("replaced by the watchdog").isEqualTo(2);
        assertThat(listener.count("disconnect")).as("its own replacement is private").isEqualTo(1);
        List<String> expected = new ArrayList<>(List.of("batchStarted"));
        chain.forEach(b -> expected.add("block " + b.hash()));
        expected.add("batchDone");
        assertThat(listener.withoutDisconnects()).isEqualTo(expected);
    }

    @Test
    void aListenerBlockingLongerThanTheStallTimeWhileAWindowIsOutstandingIsNoStall() throws Exception {
        List<RangeTestBlock> chain = WindowedRangeTest.chain(10);
        peer.select(chain);
        peer.delayRange = 3; //after the two anchors: the first window, requested while block 0's callback blocks
        peer.delayRangeMillis = 2_000;
        long[] blockedNanos = new long[2];
        listener.onCall = call -> {
            if (call.equals("block " + chain.get(0).hash())) { //`from`, published from its anchor
                blockedNanos[0] = System.nanoTime();
                try {
                    Thread.sleep(2_500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                blockedNanos[1] = System.nanoTime();
            }
        };
        start(LeiosConfig.builder().securityParameter(3).windowBlocks(4).windowsInFlight(1),
                new StartConnection.Timings(15_000, 30_000, 1_000));

        sync.fetch(chain.get(0).point(), chain.get(9).point());
        waitUntil(listener::ended, 20_000);

        long requested = peer.delayedRangeReceivedNanos;
        assertThat(requested).as("the window was requested while the listener blocked")
                .isBetween(blockedNanos[0], blockedNanos[1]);
        assertThat(peer.connections.get()).as("no false stall").isEqualTo(1);
    }

    @Test
    void aBodyArrivingInSegmentsOverLongerThanTheStallTimeIsNoStall() throws Exception {
        List<RangeTestBlock> chain = WindowedRangeTest.chain(10);
        peer.select(chain);
        peer.slowBodyRange = 2; //the `from` anchor's body: 64-byte segments over 2 s
        peer.slowBodyMillis = 2_000;
        start(LeiosConfig.builder().securityParameter(3).windowBlocks(4), new StartConnection.Timings(15_000,
                30_000, 1_000));

        sync.fetch(chain.get(0).point(), chain.get(9).point());
        waitUntil(listener::ended, 20_000);

        assertThat(peer.connections.get()).as("segments are BlockFetch progress (D3)").isEqualTo(1);
    }

    @Test
    void aConnectionPolicyThatGivesUpStillLetsTheFrontReachItsOutcome() throws Exception {
        peer.closeOnLeiosFetch = connection -> true;
        for (int i = 2; i < 200; i++)
            peer.closeBeforeHandshake.add(i); //no reconnect or side connection succeeds
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                LeiosConfig.builder().oneConnection(true).skipUnavailableEndorserBlocks(true).build(),
                NodeClientConfig.builder().initialRetryDelayMs(50).maxRetryAttempts(1).build(), 1_500, 200);
        sync.start(listener);

        sync.fetch(c.get(0).point(), c.get(1).point());
        waitUntil(() -> listener.calls.contains("block " + c.get(1).hash()), 20_000);
        waitUntil(() -> !sync.isRunning(), 10_000);
        Thread.sleep(1_000);

        List<String> calls = listener.calls; //raw
        int second = calls.indexOf("block " + c.get(1).hash());
        assertThat(calls.subList(second - 1, second + 1)).as("the second waiting block expires too (F15, C19)")
                .containsExactly("unavailable DELIVERED_WITHOUT_EB_TXS", "block " + c.get(1).hash());
        assertThat(calls.subList(second + 1, calls.size())).as("then the range's end and one disconnect")
                .containsExactly("batchDone", "disconnect");
        assertThat(listener.blocks.get(1).getLeiosEndorserBlock()).as("as received").isNull();
    }

    @Test
    void aHaltDuringSideCompletionAfterD4cEndsAtSyncHaltedAndTheFreshConnectionAsksNothing() throws Exception {
        RangeTestBlock stranger = RangeTestBlock.babbage(1, 1, "00".repeat(32), 500, 0);
        java.util.concurrent.atomic.AtomicBoolean wrong = new java.util.concurrent.atomic.AtomicBoolean();
        peer.rangeHook = (connection, number, path) -> {
            //the anchors (31396, then 31395) come first; the window [31396] gets another body: D4c from 31395
            if (number == 3 && wrong.compareAndSet(false, true))
                return new FakeRangePeer.Reply(List.of(stranger), FakeRangePeer.Ending.BATCH_DONE);
            return new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        };
        start(LeiosConfig.builder(), StartConnection.Timings.DEFAULT); //strict: 31395's side attempts fail, it halts

        sync.fetch(c.get(0).point(), c.get(1).point());
        waitUntil(() -> listener.calls.contains("unavailable SYNC_HALTED"), 20_000);
        Thread.sleep(1_500);

        assertThat(sync.d4cRanges()).as("the range went to today's path behind the retained front").isEqualTo(1);
        assertThat(listener.calls).as("raw").last().isEqualTo("unavailable SYNC_HALTED");
        assertThat(peer.received.stream().filter(r -> r.connection() > 1 && r.protocol() == 3 && r.tag() == 0)
                .filter(r -> r.points().contains(c.get(1).point())))
                .as("D4c's fresh connection asked for nothing while the front completed on the side").isEmpty();
    }

    @Test
    void aStopFromInsideD4csSyncHaltedLetsNoTrailingDisconnectThrough() throws Exception {
        RangeTestBlock stranger = RangeTestBlock.babbage(1, 1, "00".repeat(32), 500, 0);
        java.util.concurrent.atomic.AtomicBoolean wrong = new java.util.concurrent.atomic.AtomicBoolean();
        peer.rangeHook = (connection, number, path) -> number == 1 && wrong.compareAndSet(false, true)
                ? new FakeRangePeer.Reply(List.of(stranger), FakeRangePeer.Ending.BATCH_DONE) //the `to` anchor: D4c
                : new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        listener.onCall = call -> {
            if (call.equals("unavailable SYNC_HALTED"))
                sync.stop();
        };
        start(LeiosConfig.builder(), StartConnection.Timings.DEFAULT); //strict: 31395 halts on today's path

        sync.fetch(c.get(0).point(), c.get(1).point());
        waitUntil(() -> listener.calls.contains("unavailable SYNC_HALTED"), 20_000);
        Thread.sleep(1_500);

        assertThat(sync.d4cRanges()).as("halted on D4c's direct path").isEqualTo(1);
        assertThat(listener.calls).as("raw (Codex F32)").last().isEqualTo("unavailable SYNC_HALTED");
    }

    @Test
    void whenThePolicyGivesUpAfterEveryBlockThroughToWasQueuedTheRangeStillEndsWithBatchDone() throws Exception {
        List<RangeTestBlock> chain = WindowedRangeTest.chain(10);
        peer.select(chain);
        peer.rangeHook = (connection, number, path) -> number > 1 && path.contains(chain.get(9))
                ? new FakeRangePeer.Reply(path, FakeRangePeer.Ending.CLOSE) //the last window, then a close: no BatchDone
                : new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                LeiosConfig.builder().oneConnection(true).securityParameter(3).windowBlocks(4).build(),
                NodeClientConfig.builder().autoReconnect(false).build(), 1_500, 200);
        sync.start(listener);

        sync.fetch(chain.get(0).point(), chain.get(9).point());
        waitUntil(() -> !sync.isRunning(), 20_000);
        Thread.sleep(500);

        assertThat(listener.withoutDisconnects()).isEqualTo(WindowedRangeTest.batch(chain));
        assertThat(listener.calls.subList(listener.calls.size() - 2, listener.calls.size()))
                .as("the range's end before the trailing disconnect (Codex F33)").containsExactly("batchDone",
                        "disconnect");
    }

    /** The last window of chain(10)'s first nine blocks, then a close with no BatchDone. */
    private void closeAfterTheLastWindowOnce(List<RangeTestBlock> chain) {
        java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        peer.rangeHook = (connection, number, path) -> number > 1 && path.contains(chain.get(8))
                && closed.compareAndSet(false, true)
                ? new FakeRangePeer.Reply(path, FakeRangePeer.Ending.CLOSE)
                : new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
    }

    @Test
    void aFetchFromTheBatchDoneOfAPermanentLossFailsFast() throws Exception {
        List<RangeTestBlock> chain = WindowedRangeTest.chain(10);
        peer.select(chain);
        closeAfterTheLastWindowOnce(chain);
        java.util.concurrent.atomic.AtomicReference<Throwable> refused = new java.util.concurrent.atomic.AtomicReference<>();
        listener.onCall = call -> {
            if (call.equals("batchDone")) {
                try {
                    sync.fetch(chain.get(8).point(), chain.get(9).point());
                } catch (Throwable t) {
                    refused.set(t);
                }
            }
        };
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                LeiosConfig.builder().oneConnection(true).securityParameter(3).windowBlocks(4).build(),
                NodeClientConfig.builder().autoReconnect(false).build(), 1_500, 200);
        sync.start(listener);

        sync.fetch(chain.get(0).point(), chain.get(8).point());
        waitUntil(() -> !sync.isRunning(), 20_000);
        Thread.sleep(500);

        assertThat(refused.get()).as("Codex F46: no connection will come for it").isInstanceOf(
                IllegalStateException.class);
        assertThat(listener.calls.subList(listener.calls.size() - 2, listener.calls.size()))
                .containsExactly("batchDone", "disconnect");
    }

    @Test
    void aFetchHeldAtItsInstallWhileTheLossIsPublishedStillReturnsNormally() throws Exception {
        List<RangeTestBlock> chain = WindowedRangeTest.chain(10);
        peer.select(chain);
        peer.rangeHook = (connection, number, path) -> path.size() > 1 && path.contains(chain.get(9))
                ? new FakeRangePeer.Reply(path, FakeRangePeer.Ending.CLOSE) //the second range's last window, then a loss
                : new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        java.util.concurrent.CountDownLatch inFirstBatchDone = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch installed = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseCaller = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean barrierTimedOut = new java.util.concurrent.atomic.AtomicBoolean();
        listener.onCall = call -> {
            if (call.equals("batchDone") && inFirstBatchDone.getCount() > 0) { //held until B is installed
                inFirstBatchDone.countDown();
                try {
                    if (!installed.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        barrierTimedOut.set(true);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                LeiosConfig.builder().oneConnection(true).securityParameter(3).windowBlocks(4).build(),
                NodeClientConfig.builder().autoReconnect(false).build(), 1_500, 200);
        sync.start(listener);
        WindowedRangeClient client = (WindowedRangeClient) sync.client();
        java.util.concurrent.atomic.AtomicReference<Object> outcome = new java.util.concurrent.atomic.AtomicReference<>();

        sync.fetch(chain.get(0).point(), chain.get(4).point());
        assertThat(inFirstBatchDone.await(20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        client.afterInstall = () -> { //right after B's held-slot install, under the admission lock
            installed.countDown();
            try {
                if (!releaseCaller.await(20, java.util.concurrent.TimeUnit.SECONDS))
                    barrierTimedOut.set(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        Thread external = new Thread(() -> {
            try {
                sync.fetch(chain.get(5).point(), chain.get(9).point());
                outcome.set("admitted");
            } catch (Throwable t) {
                outcome.set(t);
            }
        });
        external.start();
        //A returns, B is promoted and delivers its blocks; the peer then closes, and the loss publisher waits at the
        //admission lock the caller still holds
        waitUntil(() -> listener.calls.contains("block " + chain.get(9).hash()), 20_000);
        waitUntil(WaitingBlocksTest::lossPublisherBlockedAtTheAdmissionLock, 20_000); //Codex F72
        assertThat(client.lifecycle().isEnding()).as("not published while the caller holds the lock").isFalse();
        releaseCaller.countDown();
        external.join(10_000);
        client.afterInstall = () -> {
        };
        waitUntil(() -> !sync.isRunning(), 20_000);

        assertThat(barrierTimedOut.get()).as("no barrier timed out").isFalse();
        assertThat(outcome.get()).as("Codex F59/F67: admitted, so it returns normally").isEqualTo("admitted");
        for (RangeTestBlock block : chain)
            assertThat(listener.count("block " + block.hash())).as("each block once").isEqualTo(1);
    }

    /** True while a thread waits for the admission lock inside WindowedRangeClient.endingForGood. */
    private static boolean lossPublisherBlockedAtTheAdmissionLock() {
        for (var entry : Thread.getAllStackTraces().entrySet()) {
            if (entry.getKey().getState() != Thread.State.BLOCKED)
                continue;
            for (StackTraceElement frame : entry.getValue())
                if (frame.getClassName().equals(WindowedRangeClient.class.getName())
                        && frame.getMethodName().equals("endingForGood"))
                    return true;
        }
        return false;
    }

    @Test
    void aFetchAfterTheLossIsPublishedButBeforeRetirementIsRefused() throws Exception {
        List<RangeTestBlock> chain = WindowedRangeTest.chain(10);
        peer.select(chain);
        start(LeiosConfig.builder().securityParameter(3).windowBlocks(4), StartConnection.Timings.DEFAULT);
        WindowedRangeClient client = (WindowedRangeClient) sync.client();
        java.lang.reflect.Field ending = StartConnection.class.getDeclaredField("ending");
        ending.setAccessible(true);
        client.endingForGood(() -> { //what the loop publishes on a permanent loss, under the same lock
            try {
                ending.setBoolean(client.lifecycle(), true);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        });

        assertThat(client.lifecycle().isRetired()).isFalse();
        assertThatThrownBy(() -> sync.fetch(chain.get(0).point(), chain.get(9).point()))
                .as("Codex F67: refused by `ending` alone").isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aFetchAdmittedJustBeforeTheLoopShutsDownReturnsNormally() throws Exception {
        List<RangeTestBlock> chain = WindowedRangeTest.chain(10);
        peer.select(chain);
        start(LeiosConfig.builder().securityParameter(3).windowBlocks(4), StartConnection.Timings.DEFAULT);
        WindowedRangeClient client = (WindowedRangeClient) sync.client();
        java.util.concurrent.CountDownLatch installed = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        client.afterInstall = () -> { //right after the slot CAS
            installed.countDown();
            try {
                release.await(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        java.util.concurrent.atomic.AtomicReference<Object> outcome = new java.util.concurrent.atomic.AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                sync.fetch(chain.get(0).point(), chain.get(9).point());
                outcome.set("returned");
            } catch (Throwable t) {
                outcome.set(t);
            }
        });
        caller.start();
        assertThat(installed.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        sync.stop();
        waitUntil(() -> client.lifecycle().isTerminated(), 10_000); //the loop is gone
        release.countDown();
        caller.join(10_000);

        assertThat(outcome.get()).as("F59 remainder: admitted, so no exception").isEqualTo("returned");
    }

    @Test
    void aFetchFromTheBatchDoneOfALossWithAReconnectPendingStillRuns() throws Exception {
        List<RangeTestBlock> chain = WindowedRangeTest.chain(10);
        peer.select(chain);
        closeAfterTheLastWindowOnce(chain);
        listener.onCall = call -> {
            if (call.equals("batchDone") && listener.count("batchDone") == 1)
                sync.fetch(chain.get(8).point(), chain.get(9).point()); //chained from inside it
        };
        start(LeiosConfig.builder().securityParameter(3).windowBlocks(4), StartConnection.Timings.DEFAULT);

        sync.fetch(chain.get(0).point(), chain.get(8).point());
        waitUntil(() -> listener.count("batchDone") == 2, 20_000);

        assertThat(listener.withoutDisconnects()).last().isEqualTo("batchDone");
        assertThat(listener.calls).contains("block " + chain.get(9).hash());
    }

    @Test
    void aStalledChainSyncReplyIsReplacedPrivately() throws Exception {
        List<RangeTestBlock> chain = WindowedRangeTest.chain(10);
        peer.select(chain);
        java.util.concurrent.atomic.AtomicInteger requestNext = new java.util.concurrent.atomic.AtomicInteger();
        peer.ignore = message -> message.connection() == 1 && message.protocol() == 2 && message.tag() == 0
                && requestNext.incrementAndGet() == 4; //the peer never answers one header request
        start(LeiosConfig.builder().securityParameter(3).windowBlocks(4), new StartConnection.Timings(15_000,
                30_000, 1_000));

        sync.fetch(chain.get(0).point(), chain.get(9).point());
        waitUntil(listener::ended, 20_000);

        assertThat(peer.connections.get()).as("the ChainSync stall clock replaced it (D3)").isEqualTo(2);
        assertThat(listener.withoutDisconnects()).isEqualTo(WindowedRangeTest.batch(chain));
    }

    @Test
    void aStalledLeiosFetchReplyIsReplacedPrivatelyAndTheBlockCompletes() throws Exception {
        serveTheEndorserBlock();
        peer.ignore = message -> message.connection() == 1 && message.protocol() == 19;
        start(LeiosConfig.builder().skipUnavailableEndorserBlocks(true), new StartConnection.Timings(15_000,
                30_000, 1_000));

        sync.fetch(c.get(0).point(), c.get(1).point());
        waitUntil(listener::ended, 20_000);

        assertThat(peer.connections.get()).as("the LeiosFetch stall clock replaced it (D3)").isGreaterThanOrEqualTo(2);
        assertThat(listener.blocks.get(1).getTransactionBodies()).as("completed on the next connection")
                .hasSize(236);
        assertThat(listener.withoutDisconnects()).last().isEqualTo("batchDone");
    }

    @Test
    void aBodyArrivingInOneSlowSegmentOverLongerThanTheStallTimeIsNoStall() throws Exception {
        List<RangeTestBlock> chain = WindowedRangeTest.chain(10);
        peer.select(chain);
        peer.slowBodyRange = 2;
        peer.slowBodyMillis = 2_000;
        peer.slowBodyInOneSegment = true; //no segment completes for 2 s (C29)
        start(LeiosConfig.builder().securityParameter(3).windowBlocks(4), new StartConnection.Timings(15_000,
                30_000, 1_000));

        sync.fetch(chain.get(0).point(), chain.get(9).point());
        waitUntil(listener::ended, 20_000);

        assertThat(peer.connections.get()).as("payload bytes are progress inside a segment").isEqualTo(1);
    }

    @Test
    void atAZeroShareACertifyingBlockFollowedByMoreWindowsCompletes() throws Exception {
        serveTheEndorserBlock();
        List<RangeTestBlock> chain = new java.util.ArrayList<>(c);
        RangeTestBlock last = c.get(1);
        for (int i = 1; i <= 6; i++) { //plain blocks after 31396
            last = RangeTestBlock.babbage(last.blockNo() + 1, last.point().getSlot() + 1, last.hash(), 500, 0);
            chain.add(last);
        }
        peer.select(chain);
        start(LeiosConfig.builder().skipUnavailableEndorserBlocks(true).prefetchBudgetPercent(0).windowBlocks(2)
                .securityParameter(3), StartConnection.Timings.DEFAULT);

        sync.fetch(chain.get(0).point(), last.point());
        waitUntil(listener::ended, 20_000);

        assertThat(listener.withoutDisconnects()).last().isEqualTo("batchDone");
        assertThat(listener.blocks).hasSize(chain.size());
        assertThat(listener.blocks.get(1).getTransactionBodies()).as("31396, fetched at the front").hasSize(236);
    }

    @Test
    void aLeiosFetchAbortOfOurOwnIsAGenuineClose() throws Exception {
        peer.leiosBlockReply = new byte[]{(byte) 0x81, 0x18, 0x63}; //[99]: no LeiosFetch message, undecodable
        start(LeiosConfig.builder().skipUnavailableEndorserBlocks(true), StartConnection.Timings.DEFAULT);

        sync.fetch(c.get(0).point(), c.get(1).point());
        waitUntil(listener::ended, 20_000);

        assertThat(listener.count("disconnect")).as("not V6's private close: onDisconnect delivered")
                .isGreaterThanOrEqualTo(2);
    }
}
