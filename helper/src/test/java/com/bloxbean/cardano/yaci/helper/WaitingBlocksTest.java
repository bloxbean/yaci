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

/**
 * ADR 0018 phase 3: certifying blocks wait in the delivery queue, their EBs over LeiosFetch on the main connection
 * (D2, D3), with the front's budget, its attempts and one outcome; close classification (V6) and the stall watchdog.
 * Musashi w42 blocks 10026 and 10027: 10027 certifies the EB 10026 announced. 10026 certifies too, but its parent is
 * not read here: it goes to the side connection (D4b's lookup comes with phase 4), where the fake peer's EB does not
 * match it, so in skip mode it is delivered as received after its budget, and 10027 then uses the main connection.
 */
class WaitingBlocksTest {
    private FakeRangePeer peer;
    private RangeRecorder listener;
    private BlockRangeSync sync;
    private List<RangeTestBlock> c;

    @BeforeEach
    void setUp() throws Exception {
        peer = new FakeRangePeer();
        listener = new RangeRecorder();
        c = List.of(RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-10026.hex")),
                RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-10027.hex")));
        peer.select(c);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (sync != null)
            sync.stop();
        peer.close();
    }

    private void serveTheEndorserBlock() throws Exception {
        peer.leiosBlockReply = FakeN2NPeer.fixture("msg-leios-block-f951f865.hex");
        peer.leiosTxsReply = FakeN2NPeer.fixture("msg-leios-block-txs-f951f865.hex");
    }

    private void start(LeiosConfig.LeiosConfigBuilder config, StartConnection.Timings timings) {
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC, config.oneConnection(true).build(),
                NodeClientConfig.builder().initialRetryDelayMs(100).build(), 1_500, 200);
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

        sync.fetch(c.get(0).point(), c.get(1).point()); //10026 is read first: 10027's parent announcement is known
        waitUntil(listener::ended, 20_000);

        List<String> calls = listener.withoutDisconnects();
        assertThat(calls.subList(calls.size() - 3, calls.size())).containsExactly("block " + c.get(0).hash(),
                "block " + c.get(1).hash(), "batchDone");
        assertThat(listener.blocks.get(1).getTransactionBodies()).hasSize(237);
        assertThat(leiosFetchMessages(1)).as("10027's EB and its transactions, on the main connection")
                .isEqualTo(2);
    }

    @Test
    void aPeerThatClosesOnEveryEndorserBlockRequestEndsInTodaysHaltWithinTheBudget() throws Exception {
        peer.closeOnLeiosFetch = connection -> true;
        start(LeiosConfig.builder(), StartConnection.Timings.DEFAULT);
        long began = System.nanoTime();

        sync.fetch(c.get(0).point(), c.get(1).point());
        waitUntil(() -> listener.calls.contains("unavailable SYNC_HALTED"), 20_000);
        Thread.sleep(300);

        assertThat(System.nanoTime() - began).isLessThan(TimeUnit.SECONDS.toNanos(10));
        List<String> calls = listener.withoutDisconnects();
        assertThat(calls).first().isEqualTo("batchStarted");
        assertThat(calls.subList(1, calls.size() - 1)).isNotEmpty().allMatch("unavailable RETRYING"::equals);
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
        assertThat(calls.subList(first + 1, skip)).as("10027 over the main connection: each close a failed attempt")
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
        assertThat(listener.blocks.get(1).getTransactionBodies()).as("completed after the reconnect").hasSize(237);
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
        waitUntil(() -> listener.calls.contains("block " + c.get(0).hash()), 20_000);
        waitUntil(() -> !sync.isRunning(), 10_000);

        List<String> calls = listener.withoutDisconnects();
        assertThat(calls).contains("unavailable DELIVERED_WITHOUT_EB_TXS");
        assertThat(calls.indexOf("block " + c.get(0).hash()))
                .isGreaterThan(calls.indexOf("unavailable DELIVERED_WITHOUT_EB_TXS"));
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
