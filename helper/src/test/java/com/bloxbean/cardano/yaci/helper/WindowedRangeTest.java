package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static com.bloxbean.cardano.yaci.helper.EndorserBlockResolverTest.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link BlockRangeSync} with {@link LeiosConfig#isOneConnection()} on, end to end against {@link FakeRangePeer}
 * (ADR 0018 D4, phase 2): classification, anchoring, the two zones, faults and D4c, Byron, callbacks and I-Suppress.
 * Every test checks the listener's whole callback sequence.
 */
class WindowedRangeTest {
    private FakeRangePeer peer;
    private BlockRangeSync sync;
    private RangeRecorder listener;

    @BeforeEach
    void setUp() throws Exception {
        peer = new FakeRangePeer();
        listener = new RangeRecorder();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (sync != null)
            sync.stop();
        peer.close();
    }

    // ---- chains ----

    /** Babbage blocks numbered {@code first..first+n-1}, slot 100 + 3 × number, each body {@code 1,000} bytes. */
    static List<RangeTestBlock> chain(int n) {
        return extend(null, 1, n, 0, 0);
    }

    /** {@code n} blocks after {@code parent} (null: a first block), as sibling {@code variant}, slots shifted. */
    static List<RangeTestBlock> extend(RangeTestBlock parent, long first, int n, int variant, long slotShift) {
        List<RangeTestBlock> blocks = new ArrayList<>();
        String prev = parent != null ? parent.hash() : "99".repeat(32);
        for (long number = first; number < first + n; number++) {
            RangeTestBlock block = RangeTestBlock.babbage(number, 100 + 3 * number + slotShift, prev, 1_000, variant);
            blocks.add(block);
            prev = block.hash();
        }
        return blocks;
    }

    private static List<RangeTestBlock> concat(List<RangeTestBlock> a, List<RangeTestBlock> b) {
        return Stream.concat(a.stream(), b.stream()).toList();
    }

    private static List<String> blocks(List<RangeTestBlock> blocks) {
        return blocks.stream().map(b -> (b.byron() ? (isBoundary(b) ? "boundary " : "byron ") : "block ") + b.hash())
                .toList();
    }

    private static boolean isBoundary(RangeTestBlock block) {
        return (block.blockBytes()[1] & 0xFF) == 0x00;
    }

    /** A batch: batchStarted, the blocks, batchDone. */
    static List<String> batch(List<RangeTestBlock> blocks) {
        List<String> calls = new ArrayList<>();
        calls.add("batchStarted");
        calls.addAll(blocks(blocks));
        calls.add("batchDone");
        return calls;
    }

    private void start(int k, int windowBlocks) {
        start(LeiosConfig.builder().securityParameter(k).windowBlocks(windowBlocks));
    }

    private void start(LeiosConfig.LeiosConfigBuilder config) {
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC, config.oneConnection(true).build());
        sync.start(listener);
    }

    private void fetch(RangeTestBlock from, RangeTestBlock to) {
        sync.fetch(from.point(), to.point());
    }

    private void awaitEnd() throws InterruptedException {
        waitUntil(listener::ended, 20_000);
        Thread.sleep(200); //anything wrongly delivered after the end shows up
    }

    /**
     * The first request holding {@code target} (a window: the anchors are the range's endpoints) gets the reply
     * {@code fault} makes from the blocks before {@code target} and the whole path; every other request is served.
     */
    private void faultAt(RangeTestBlock target,
                         java.util.function.BiFunction<List<RangeTestBlock>, List<RangeTestBlock>,
                                 FakeRangePeer.Reply> fault) {
        AtomicBoolean done = new AtomicBoolean();
        peer.rangeHook = (connection, number, path) -> {
            int i = path.indexOf(target);
            if (i >= 0 && done.compareAndSet(false, true))
                return fault.apply(path.subList(0, i), path);
            return new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        };
    }

    /** The ranges of this start that went to D4c. */
    private long d4c() {
        return sync.d4cRanges();
    }

    static WindowedRangeClient client(BlockRangeSync sync) {
        try {
            java.lang.reflect.Field control = BlockRangeSync.class.getDeclaredField("control");
            control.setAccessible(true);
            return (WindowedRangeClient) ((SyncControl<?>) control.get(sync)).client();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    static String noBlockFound(Point from, Point to) {
        return "noBlockFound " + from + " " + to;
    }

    /** The windows requested on a connection, after its anchors: [from, to] points. */
    private List<List<Point>> ranges(int connection) {
        return peer.received(3, 0).stream().filter(r -> r.connection() == connection)
                .map(FakeRangePeer.Received::points).toList();
    }

    // ---- classification (step 1) ----

    @Test
    void bothEndpointsOnTheSelectedChainAreFetchedInWindowsOnOneConnection() throws Exception {
        List<RangeTestBlock> c = chain(30);
        peer.select(c);
        start(5, 4);

        fetch(c.get(0), c.get(29));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(d4c()).isZero();
        assertThat(peer.connections.get()).isEqualTo(1);
        //step 1: to, then from; step 2: [to, to], then [from, from]; then windows of at most W from block 2
        assertThat(peer.received(2, 4).stream().map(FakeRangePeer.Received::points).toList())
                .containsExactly(List.of(c.get(29).point()), List.of(c.get(0).point()));
        List<List<Point>> ranges = ranges(1);
        assertThat(ranges.subList(0, 2)).containsExactly(List.of(c.get(29).point(), c.get(29).point()),
                List.of(c.get(0).point(), c.get(0).point()));
        List<Point> windowed = new ArrayList<>();
        for (List<Point> window : ranges.subList(2, ranges.size())) {
            int first = indexOf(c, window.get(0));
            int last = indexOf(c, window.get(1));
            assertThat(last - first + 1).isBetween(1, 4);
            for (int i = first; i <= last; i++)
                windowed.add(c.get(i).point());
        }
        assertThat(windowed).isEqualTo(c.subList(1, 30).stream().map(RangeTestBlock::point).toList());
    }

    @Test
    void aPeerThatCannotDecodeV16IsReconnectedAtOnceWithoutItAndNeverOfferedItAgain() throws Exception {
        List<RangeTestBlock> c = chain(12);
        peer.select(c);
        peer.undecodableV16 = true; //cardano-node 11.2.0
        long started = System.nanoTime();
        start(3, 4);

        fetch(c.get(0), c.get(11));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        //the retry is immediate: not after the policy's retry delay (8 s by default)
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(5_000);
        assertThat(peer.connections.get()).isEqualTo(2);
        assertThat(peer.proposals().get(0)).contains(16L, 15L);
        assertThat(peer.proposals().get(1)).doesNotContain(16L).contains(15L);
        assertThat(client(sync).getAcceptedVersion().getVersionNumber()).isEqualTo(15);

        //a later reconnect of the same start does not offer V16 again
        peer.dropConnections();
        waitUntil(() -> peer.proposals().size() == 3, 10_000);
        assertThat(peer.proposals().get(2)).doesNotContain(16L).contains(15L);
        assertThat(peer.connections.get()).isEqualTo(3);
    }

    @Test
    void theMutableZoneIsFetchedOnlyAfterItsHeadersReachTo() throws Exception {
        List<RangeTestBlock> c = chain(30);
        peer.select(c);
        start(5, 4); //F = 25

        fetch(c.get(0), c.get(29));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        //the peer answers in order: the 30th RequestNext (one roll back, then headers 2..30) brings to's header
        int requestNexts = 0;
        for (FakeRangePeer.Received message : peer.received) {
            if (message.protocol() == 2 && message.tag() == 0)
                requestNexts++;
            if (message.protocol() == 3 && message.tag() == 0) {
                int first = indexOf(c, message.points().get(0));
                if (message.points().get(0).equals(message.points().get(1)) && requestNexts == 0)
                    continue; //an anchor
                if (c.get(first).blockNo() > 25)
                    assertThat(requestNexts).as("window from block %d", c.get(first).blockNo())
                            .isGreaterThanOrEqualTo(30);
            }
        }
    }

    @Test
    void aFromInTheMutableZoneIsKeptAsTheRangesFirstBlockUntilTheZoneIsVerified() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        start(5, 10);

        fetch(c.get(7), c.get(9)); //F = 5: from (8) is in the mutable zone
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c.subList(7, 10)));
        //from is fetched once, by its anchor; the zone's window starts at its successor
        assertThat(ranges(1)).containsExactly(List.of(c.get(9).point(), c.get(9).point()),
                List.of(c.get(7).point(), c.get(7).point()), List.of(c.get(8).point(), c.get(9).point()));
        assertThat(d4c()).isZero();
    }

    @Test
    void fetchOfOnePointDeliversItOnce() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        start(5, 4);

        fetch(c.get(4), c.get(4));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(List.of(c.get(4))));
        assertThat(ranges(1)).containsExactly(List.of(c.get(4).point(), c.get(4).point())); //one internal fetch
        assertThat(peer.received(2, 0)).as("no RequestNext").isEmpty();
    }

    @Test
    void aPublicFetchOfAPointAfterAnInternalFetchOfIt() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        start(5, 4);
        AtomicReference<Throwable> failed = new AtomicReference<>();
        AtomicBoolean again = new AtomicBoolean();
        listener.onCall = call -> {
            if (call.equals("batchDone") && again.compareAndSet(false, true)) {
                try {
                    fetch(c.get(9), c.get(9)); //from inside batchDone, after the range's internal [to, to]
                } catch (Throwable e) {
                    failed.set(e);
                }
            }
        };

        fetch(c.get(0), c.get(9));
        waitUntil(() -> listener.count("batchDone") == 2, 20_000);

        assertThat(failed.get()).isNull();
        List<String> expected = new ArrayList<>(batch(c));
        expected.addAll(batch(List.of(c.get(9))));
        assertThat(listener.withoutDisconnects()).isEqualTo(expected);
    }

    @Test
    void anUnknownToGivesNoBlockFoundAloneOverTodaysPath() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        start(5, 4);
        Point unknown = new Point(c.get(9).point().getSlot() + 3, RangeTestBlock.unknownHash());

        sync.fetch(c.get(0).point(), unknown);
        awaitEnd();

        assertThat(listener.withoutDisconnects()).containsExactly(
                noBlockFound(c.get(0).point(), unknown));
        assertThat(d4c()).isEqualTo(1);
        assertThat(peer.connections.get()).as("D4c starts on a fresh connection").isEqualTo(2);
        assertThat(listener.count("disconnect")).as("its replacement is private").isEqualTo(1);
        assertThat(ranges(2)).containsExactly(List.of(c.get(0).point(), unknown));
    }

    @Test
    void aToOnARetainedForkIsServedAsToday() throws Exception {
        List<RangeTestBlock> a = chain(10);
        List<RangeTestBlock> fork = extend(a.get(5), 7, 2, 1, 1); //7', 8' after block 6
        peer.select(a);
        fork.forEach(peer::hold);
        start(5, 4);

        fetch(a.get(0), fork.get(1));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(concat(a.subList(0, 6), fork)));
        assertThat(d4c()).isEqualTo(1);
    }

    @Test
    void aForkWhoseOlderPredecessorWasCollectedGivesTodaysNoBlocks() throws Exception {
        List<RangeTestBlock> a = chain(10);
        List<RangeTestBlock> fork = extend(a.get(5), 7, 3, 1, 1); //7', 8', 9' after block 6
        peer.select(a);
        fork.subList(1, 3).forEach(peer::hold); //7' was collected: 8' no longer leads back to the chain
        start(5, 4);

        fetch(a.get(0), fork.get(2));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).containsExactly(
                noBlockFound(a.get(0).point(), fork.get(2).point()));
        assertThat(d4c()).isEqualTo(1);
    }

    @Test
    void reversedBoundsGiveTodaysNoBlocks() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        start(5, 4);

        fetch(c.get(9), c.get(4));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).containsExactly(
                noBlockFound(c.get(9).point(), c.get(4).point()));
        assertThat(d4c()).isEqualTo(1);
    }

    @Test
    void theNextWindowIsRequestedBeforeTheLastIsAnswered() throws Exception {
        List<RangeTestBlock> c = chain(30);
        peer.select(c);
        java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        peer.holdRange = r -> requests.incrementAndGet() == 3; //the first window, after the two anchors
        start(5, 4);

        fetch(c.get(0), c.get(29));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(peer.pipelined.get()).as("a second window went out while the first was held").isEqualTo(1);
        assertThat(d4c()).isZero();
        assertThat(peer.connections.get()).isEqualTo(1);
    }

    @Test
    void withOneWindowInFlightNothingMoreIsRequestedWhileAWindowIsUnanswered() throws Exception {
        List<RangeTestBlock> c = chain(30);
        peer.select(c);
        java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        peer.holdRange = r -> requests.incrementAndGet() == 3; //the first window, held for ever
        start(LeiosConfig.builder().securityParameter(5).windowBlocks(4).windowsInFlight(1));

        fetch(c.get(0), c.get(29));
        waitUntil(() -> requests.get() == 3, 20_000);
        Thread.sleep(1_000);

        assertThat(peer.rangesRequested()).hasSize(3);
        assertThat(peer.pipelined.get()).isZero();
        assertThat(listener.withoutDisconnects()).containsExactly("batchStarted", "block " + c.get(0).hash());
    }

    // ---- faults ----

    @Test
    void aMissingBodyInTheSecondWindowFreezesTheRangeBeforeIt() throws Exception {
        List<RangeTestBlock> c = chain(40);
        peer.select(c);
        peer.missingBodies.add(c.get(8).hash()); //block 9: a peer that checks the range exists answers NoBlocks
        start(3, 5);

        fetch(c.get(0), c.get(39));
        awaitEnd();

        //the window holding 9 gets NoBlocks: the range froze at the end of the window before it, whose last block
        //is the m-th; D4c from there gets NoBlocks too (V7), reported with its own points
        List<String> calls = listener.withoutDisconnects();
        int m = calls.size() - 2;
        assertThat(m).isBetween(1, 8);
        List<String> expected = new ArrayList<>(List.of("batchStarted"));
        expected.addAll(blocks(c.subList(0, m)));
        expected.add(noBlockFound(c.get(m - 1).point(), c.get(39).point()));
        assertThat(calls).isEqualTo(expected);
        assertThat(d4c()).isEqualTo(1);
        long requestNexts = peer.received.stream().filter(r -> r.connection() == 1 && r.protocol() == 2
                && r.tag() == 0).count();
        assertThat(requestNexts).as("later headers were already buffered").isGreaterThan(12);
    }

    @Test
    void anEarlyBatchDoneGoesToTodaysPathWithoutADuplicate() throws Exception {
        List<RangeTestBlock> c = chain(20);
        peer.select(c);
        //the window holding 9 ends with BatchDone right before it
        faultAt(c.get(8), (before, path) -> new FakeRangePeer.Reply(before, FakeRangePeer.Ending.BATCH_DONE));
        start(3, 5);

        fetch(c.get(0), c.get(19));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(d4c()).isEqualTo(1);
        assertThat(ranges(2)).as("D4c from the last delivered block").containsExactly(
                List.of(c.get(7).point(), c.get(19).point()));
    }

    @Test
    void aWindowWithAWrongPointGoesToTodaysPath() throws Exception {
        List<RangeTestBlock> c = chain(20);
        peer.select(c);
        faultAt(c.get(8), (before, path) -> { //10 comes in 9's place
            List<RangeTestBlock> wrong = new ArrayList<>(before);
            wrong.add(c.get(9));
            return new FakeRangePeer.Reply(wrong, FakeRangePeer.Ending.BATCH_DONE);
        });
        start(3, 5);

        fetch(c.get(0), c.get(19));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(d4c()).isEqualTo(1);
        assertThat(ranges(2)).containsExactly(List.of(c.get(7).point(), c.get(19).point()));
    }

    @Test
    void aDisconnectInsideTodaysPathContinuesItWithoutADuplicateThenTheNextRangeIsWindowedAgain() throws Exception {
        List<RangeTestBlock> c = chain(20);
        peer.select(c);
        AtomicBoolean wrong = new AtomicBoolean();
        AtomicBoolean cut = new AtomicBoolean();
        peer.rangeHook = (connection, number, path) -> {
            if (path.contains(c.get(8)) && wrong.compareAndSet(false, true)) //a wrong block in place of 9: D4c
                return new FakeRangePeer.Reply(List.of(c.get(9)), FakeRangePeer.Ending.BATCH_DONE);
            if (connection == 2 && cut.compareAndSet(false, true)) //D4c's request: 3 blocks, then a close
                return new FakeRangePeer.Reply(path.subList(0, 3), FakeRangePeer.Ending.CLOSE);
            return new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        };
        start(3, 5);

        fetch(c.get(0), c.get(19));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(d4c()).isEqualTo(1);
        assertThat(peer.connections.get()).isEqualTo(3);
        List<List<Point>> continued = ranges(3);
        assertThat(continued).as("still today's path, from the last delivered block").hasSize(1);
        assertThat(continued.get(0).get(1)).isEqualTo(c.get(19).point());

        //the next range on the same client: classified and windowed again
        listener.calls.clear();
        fetch(c.get(0), c.get(4));
        awaitEnd();
        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c.subList(0, 5)));
        assertThat(d4c()).isEqualTo(1);
        assertThat(peer.received(2, 4).stream().filter(r -> r.connection() == 3)).hasSize(2);
    }

    @Test
    void aStopFromInsideACallbackEndsTheRange() throws Exception {
        List<RangeTestBlock> c = chain(30);
        peer.select(c);
        listener.onCall = call -> {
            if (call.equals("block " + c.get(9).hash()))
                sync.stop();
        };
        start(3, 4);

        fetch(c.get(0), c.get(29));
        waitUntil(() -> listener.calls.contains("block " + c.get(9).hash()), 20_000);
        Thread.sleep(500);

        List<String> expected = new ArrayList<>(List.of("batchStarted"));
        expected.addAll(blocks(c.subList(0, 10)));
        assertThat(listener.withoutDisconnects()).isEqualTo(expected);
        assertThat(sync.isRunning()).isFalse();
    }

    @Test
    void aConnectionLossMidRangeReclassifiesAndContinuesWindowedFromTheResumePosition() throws Exception {
        List<RangeTestBlock> c = chain(20);
        peer.select(c);
        //the window holding 9 delivers the blocks before it, then the peer closes the connection
        faultAt(c.get(8), (before, path) -> new FakeRangePeer.Reply(before, FakeRangePeer.Ending.CLOSE));
        start(3, 5);

        fetch(c.get(0), c.get(19));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).as("every block once, one batch").isEqualTo(batch(c));
        assertThat(listener.count("disconnect")).as("a genuine loss shows, as today").isGreaterThan(1);
        assertThat(d4c()).isZero();
        assertThat(peer.connections.get()).isEqualTo(2);
        //classified again from R = 8; only [to, to] is fetched again, then windows after R
        assertThat(peer.received(2, 4).stream().filter(r -> r.connection() == 2)
                .map(FakeRangePeer.Received::points).toList())
                .containsExactly(List.of(c.get(19).point()), List.of(c.get(7).point()));
        List<List<Point>> second = ranges(2);
        assertThat(second.get(0)).containsExactly(c.get(19).point(), c.get(19).point());
        assertThat(second.get(1).get(0)).isEqualTo(c.get(8).point());
        assertThat(second).noneMatch(r -> r.get(0).equals(c.get(7).point()));
    }

    @Test
    void aConnectionLossAfterTheLastBlockBeforeBatchDoneEndsTheRange() throws Exception {
        List<RangeTestBlock> c = chain(6);
        peer.select(c);
        //k = 10: the whole range is the mutable zone, one window [1..6]; it arrives whole, then the connection
        //closes before BatchDone
        peer.rangeHook = (connection, number, path) -> number == 3
                ? new FakeRangePeer.Reply(path, FakeRangePeer.Ending.CLOSE)
                : new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        start(10, 10);

        fetch(c.get(0), c.get(5));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        waitUntil(() -> peer.connections.get() == 2, 10_000);
        Thread.sleep(300);
        assertThat(ranges(2)).as("nothing is fetched again").isEmpty();
    }

    @Test
    void aParseErrorInAnInternalFetchSendsTheWholeRangeToTodaysPath() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        RangeTestBlock garbage = new RangeTestBlock(c.get(0).point(), 1, null, new byte[]{(byte) 0x82, 0x06, 0x01},
                null, false);
        peer.rangeHook = (connection, number, path) -> number == 2
                ? new FakeRangePeer.Reply(List.of(garbage), FakeRangePeer.Ending.BATCH_DONE)
                : new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        start(3, 4);

        fetch(c.get(0), c.get(9));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c)); //today's request, served whole
        assertThat(d4c()).isEqualTo(1);
        assertThat(ranges(2)).containsExactly(List.of(c.get(0).point(), c.get(9).point()));
    }

    @Test
    void fatalListenerErrorStopsBeforeTheNextBlockOrBatchDone() throws Exception {
        List<RangeTestBlock> c = chain(5);
        peer.select(c);
        String failed = "block " + c.get(1).hash();
        listener.onCall = call -> {
            if (call.equals(failed))
                throw new AssertionError("listener failed");
        };
        start(3, 4);
        fetch(c.get(0), c.get(4));

        waitUntil(() -> listener.calls.contains(failed) && !sync.isRunning(), 5000);
        assertThat(listener.withoutDisconnects()).last().isEqualTo(failed);
        assertThat(listener.parsingErrors).isEmpty();
    }

    @Test
    void v15CertificateHaltsBeforeParentLookupOrLeiosFetch() throws Exception {
        List<RangeTestBlock> c = certifyingChain();
        peer.acceptV16 = false;
        start(3, 4);
        fetch(c.get(1), c.get(1));

        waitUntil(() -> listener.calls.contains("unavailable SYNC_HALTED"), 5000);
        assertThat(listener.unavailable).hasSize(1);
        assertThat(listener.unavailable.get(0).getReason()).contains("V15", "V16");
        assertThat(listener.blocks).isEmpty();
        assertThat(listener.calls).doesNotContain("batchDone");
        assertThat(peer.connections.get()).isOne();
        assertThat(peer.received(19, 1)).isEmpty();
        assertThat(sync.isRunning()).isFalse();
    }

    @Test
    void aListenerExceptionIsReportedInPlaceAndTheRangeGoesOn() throws Exception {
        List<RangeTestBlock> c = chain(12);
        peer.select(c);
        listener.throwOnBlock = c.get(4).hash();
        start(3, 4);

        fetch(c.get(0), c.get(11));
        awaitEnd();

        List<String> expected = new ArrayList<>(batch(c));
        expected.add(expected.indexOf("block " + c.get(4).hash()) + 1, "parsingError");
        assertThat(listener.withoutDisconnects()).isEqualTo(expected);
        assertThat(d4c()).isZero();
    }

    // ---- the mutable zone ----

    @Test
    void aChainSwitchBetweenTheIntersectionsPublishesNoBlockOfTheNewBranch() throws Exception {
        aChainSwitchInTheMutableZone(message -> message.tag() == 4 && peer.received(2, 4).size() == 2);
    }

    @Test
    void aChainSwitchBeforeTheFirstRequestNextPublishesNoBlockOfTheNewBranch() throws Exception {
        aChainSwitchInTheMutableZone(message -> message.tag() == 0);
    }

    /** k = 4, to = 12 (F = 8): when {@code when} first holds for a ChainSync message, the peer forks at 9. */
    private void aChainSwitchInTheMutableZone(java.util.function.Predicate<FakeRangePeer.Received> when)
            throws Exception {
        List<RangeTestBlock> a = chain(12);
        List<RangeTestBlock> b = concat(a.subList(0, 9), extend(a.get(8), 10, 4, 1, 50));
        peer.select(a);
        AtomicBoolean switched = new AtomicBoolean();
        peer.onMessage = message -> {
            if (message.protocol() == 2 && when.test(message) && switched.compareAndSet(false, true))
                peer.select(b); //a's 10..12 stay held: a retained fork
        };
        start(4, 3);

        fetch(a.get(0), a.get(11));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(a));
        assertThat(d4c()).isEqualTo(1);
        assertThat(listener.calls).noneMatch(call -> b.subList(9, 13).stream().anyMatch(x -> call.contains(x.hash())));
    }

    @Test
    void aHeaderStreamThatParksBeforeToGoesToTodaysPath() throws Exception {
        List<RangeTestBlock> a = chain(12);
        peer.select(a);
        peer.onMessage = message -> { //after classification the peer rolls back to 9: to (12) stays held
            if (message.protocol() == 2 && message.tag() == 0 && peer.received(2, 0).size() == 1)
                peer.select(a.subList(0, 9));
        };
        start(4, 3);

        fetch(a.get(0), a.get(11));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(a));
        assertThat(d4c()).isEqualTo(1);
    }

    @Test
    void withKAt2160AndToAtTheTipTheMutableZoneVerifiesAndCompletes() throws Exception {
        List<RangeTestBlock> c = chain(2_300);
        peer.select(c);
        start(2_160, 100);

        fetch(c.get(0), c.get(2_299));
        waitUntil(listener::ended, 60_000);

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(d4c()).isZero();
    }

    @Test
    void aConnectionLossBeforeTheFirstBlockDeliversFromOnceWithOneBatchStarted() throws Exception {
        List<RangeTestBlock> c = chain(12);
        peer.select(c);
        //the internal [from, from] is cut before its block: nothing was delivered, so the range starts over
        peer.rangeHook = (connection, number, path) -> number == 2
                ? new FakeRangePeer.Reply(List.of(), FakeRangePeer.Ending.CLOSE)
                : new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        start(3, 4);

        fetch(c.get(0), c.get(11));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(d4c()).isZero();
        assertThat(ranges(2).get(1)).containsExactly(c.get(0).point(), c.get(0).point()); //from, anchored again
    }

    // ---- Byron ----

    /** Epoch 0: regular blocks at difficulty 1..6; epoch 1: its boundary block (difficulty 6), then 7..12. */
    private static List<RangeTestBlock> byronChain() {
        List<RangeTestBlock> chain = new ArrayList<>();
        String prev = "5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940ebb";
        for (int d = 1; d <= 6; d++) {
            RangeTestBlock block = RangeTestBlock.byronMain(0, 21_590 + d, d, prev);
            chain.add(block);
            prev = block.hash();
        }
        RangeTestBlock boundary = RangeTestBlock.byronBoundary(1, 6, prev);
        chain.add(boundary);
        prev = boundary.hash();
        for (int d = 7; d <= 12; d++) {
            RangeTestBlock block = RangeTestBlock.byronMain(1, d - 7, d, prev);
            chain.add(block);
            prev = block.hash();
        }
        return chain;
    }

    @Test
    void byronWindowsAreBoundedByCountAcrossAnEpochBoundary() throws Exception {
        List<RangeTestBlock> c = byronChain();
        peer.select(c);
        start(4, 3);

        fetch(c.get(0), c.get(12));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(d4c()).isZero();
        for (List<Point> window : ranges(1))
            assertThat(indexOf(c, window.get(1)) - indexOf(c, window.get(0)) + 1).isBetween(1, 3);
    }

    @Test
    void byronWindowsAreBoundedByTheAverageSizeOfTheByronBlocksReceived() throws Exception {
        List<RangeTestBlock> c = byronChain();
        peer.select(c);
        int size = c.get(0).blockBytes().length; //the anchors, from and to, are regular blocks of this size
        start(LeiosConfig.builder().securityParameter(4).windowBlocks(100).windowBytes(size * 5L / 2));

        fetch(c.get(0), c.get(12));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(d4c()).isZero();
        List<Integer> sizes = ranges(1).subList(2, ranges(1).size()).stream() //after the two anchors
                .map(w -> indexOf(c, w.get(1)) - indexOf(c, w.get(0)) + 1).toList();
        assertThat(sizes).allMatch(n -> n <= 2).contains(2);
    }

    @Test
    void theTwoBlockRangeOfARegularBlockAndItsBoundarySuccessorIsWindowed() throws Exception {
        List<RangeTestBlock> c = byronChain();
        peer.select(c);
        start(2160, 100);

        fetch(c.get(5), c.get(6)); //difficulty 6, then the boundary block at difficulty 6
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c.subList(5, 7)));
        assertThat(d4c()).isZero();
        assertThat(peer.received(2, 0)).as("the roll back, then one header at equal height").hasSize(2);
    }

    @Test
    void aBoundaryBlockAndTheBlockSharingItsSlotGoToTodaysPath() throws Exception {
        List<RangeTestBlock> c = byronChain();
        peer.select(c);
        start(2160, 100);

        fetch(c.get(6), c.get(7)); //equal slots, different hashes
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c.subList(6, 8)));
        assertThat(d4c()).isEqualTo(1);
    }

    // ---- opt-in ----

    @Test
    void withTheFeatureOffTheRangeIsTodaysSingleRequest() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                LeiosConfig.builder().oneConnection(false).build());
        sync.start(listener);

        fetch(c.get(0), c.get(9));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(peer.received(2, 4)).as("no ChainSync").isEmpty();
        assertThat(ranges(1)).containsExactly(List.of(c.get(0).point(), c.get(9).point()));
    }

    @Test
    void oneConnectionIsOnUnlessTheSystemPropertySaysFalse() {
        String old = System.getProperty(LeiosConfig.ONE_CONNECTION_PROPERTY);
        try {
            System.clearProperty(LeiosConfig.ONE_CONNECTION_PROPERTY);
            assertThat(LeiosConfig.defaultConfig().isOneConnection()).isTrue();
            System.setProperty(LeiosConfig.ONE_CONNECTION_PROPERTY, "false");
            assertThat(LeiosConfig.defaultConfig().isOneConnection()).isFalse();
            System.setProperty(LeiosConfig.ONE_CONNECTION_PROPERTY, "true");
            assertThat(LeiosConfig.defaultConfig().isOneConnection()).isTrue();
            assertThat(LeiosConfig.builder().oneConnection(false).build().isOneConnection()).isFalse();
        } finally {
            if (old == null)
                System.clearProperty(LeiosConfig.ONE_CONNECTION_PROPERTY);
            else
                System.setProperty(LeiosConfig.ONE_CONNECTION_PROPERTY, old);
        }
    }

    // ---- review round 1 ----

    @Test
    void aListenerThatStopsAndRethrowsGetsItsParsingErrorOnceWithTheFeatureOn() throws Exception {
        aListenerThatStopsAndRethrows(true);
    }

    @Test
    void aListenerThatStopsAndRethrowsGetsItsParsingErrorOnceWithTheFeatureOff() throws Exception {
        aListenerThatStopsAndRethrows(false);
    }

    /** yaci-store's path: onBlock throws, stopSyncOnError stops the sync, the exception is rethrown (I-Stop, C8). */
    private void aListenerThatStopsAndRethrows(boolean oneConnection) throws Exception {
        List<RangeTestBlock> c = chain(12);
        peer.select(c);
        RangeTestBlock failing = c.get(4);
        listener.throwOnBlock = failing.hash();
        listener.onCall = call -> {
            if (call.equals("block " + failing.hash()))
                sync.stop();
        };
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC, LeiosConfig.builder()
                .oneConnection(oneConnection).securityParameter(3).windowBlocks(4).build());
        sync.start(listener);

        fetch(c.get(0), c.get(11));
        waitUntil(() -> listener.calls.contains("parsingError") && listener.count("disconnect") == 2, 20_000);
        Thread.sleep(300);

        //today's stop closes synchronously, inside onBlock; with the feature on the close is asynchronous (D1)
        List<String> expected = new ArrayList<>(List.of("disconnect", "batchStarted"));
        expected.addAll(blocks(c.subList(0, 5)));
        expected.addAll(oneConnection ? List.of("parsingError", "disconnect") : List.of("disconnect", "parsingError"));
        assertThat(listener.calls).isEqualTo(expected);
        assertThat(listener.parsingErrors).hasSize(1);
        assertThat(listener.parsingErrors.get(0).getBlockCbor()).isEqualTo(failing.blockBytes());
        assertThat(listener.parsingErrors.get(0).getBlockNumber()).isEqualTo(5L);
        assertThat(sync.isRunning()).isFalse();
    }

    @Test
    void endorserBlockReadAheadIsIgnoredWithTheFeatureOn() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        start(LeiosConfig.builder().securityParameter(3).windowBlocks(4).endorserBlockReadAhead(8));

        fetch(c.get(0), c.get(9));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        java.lang.reflect.Field control = BlockRangeSync.class.getDeclaredField("control");
        control.setAccessible(true);
        Object source = ((SyncControl<?>) control.get(sync)).current().source;
        assertThat(source).as("today's synchronous source, no read-ahead pool")
                .isNotInstanceOf(PooledEndorserBlockSource.class);
    }

    @Test
    void anUnreadableChainSyncReplyGoesToTodaysPath() throws Exception {
        List<RangeTestBlock> c = chain(20);
        peer.select(c);
        peer.unreadableChainSync = message -> message.connection() == 1 && message.tag() == 0
                && peer.received(2, 0).size() == 4;
        start(3, 4);

        fetch(c.get(0), c.get(19));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(d4c()).isEqualTo(1);
    }

    @Test
    void aStopInsideBatchStartedDeliversNoBlock() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        listener.onCall = call -> {
            if (call.equals("batchStarted"))
                sync.stop();
        };
        start(3, 4);

        fetch(c.get(0), c.get(9));
        waitUntil(() -> listener.calls.contains("batchStarted"), 20_000);
        Thread.sleep(500);

        assertThat(listener.withoutDisconnects()).containsExactly("batchStarted");
    }

    @Test
    void anExceptionFromBatchStartedNeverBecomesABlocksParsingError() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        listener.throwOnBatchStarted = true;
        start(3, 4);

        fetch(c.get(0), c.get(9));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
    }

    /** Epoch 0: regular blocks 1..6; epochs 1, 2, 3 empty (their boundary blocks only); then block 7 in epoch 3. */
    private static List<RangeTestBlock> byronChainWithEmptyEpochs() {
        List<RangeTestBlock> chain = new ArrayList<>();
        String prev = "5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940ebb";
        for (int d = 1; d <= 6; d++) {
            RangeTestBlock block = RangeTestBlock.byronMain(0, 21_590 + d, d, prev);
            chain.add(block);
            prev = block.hash();
        }
        for (int epoch = 1; epoch <= 3; epoch++) {
            RangeTestBlock boundary = RangeTestBlock.byronBoundary(epoch, 6, prev);
            chain.add(boundary);
            prev = boundary.hash();
        }
        chain.add(RangeTestBlock.byronMain(3, 0, 7, prev));
        return chain;
    }

    @Test
    void aMutableZoneThatNeedsMoreThanKPlusTwoHeadersGoesToTodaysPathThroughTheRealRequestLimit()
            throws Exception {
        List<RangeTestBlock> c = byronChainWithEmptyEpochs();
        peer.select(c);
        //k = 2: the zone holds 6, three boundary blocks and 7, one more than k + 2; with one header in flight and
        //windows of one block the buffer is exactly k + 2, so a zone that waited for room would wait for ever
        start(LeiosConfig.builder().securityParameter(2).windowBlocks(1).windowsInFlight(1).headersInFlight(1));

        fetch(c.get(0), c.get(9));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(d4c()).isEqualTo(1);
    }

    @Test
    void anExtraBodyInAnInternalFetchPublishesNothingBeforeTodaysPath() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        //[from, from] answered with from, then another block: nothing of it may be published
        peer.rangeHook = (connection, number, path) -> number == 2
                ? new FakeRangePeer.Reply(List.of(c.get(0), c.get(1)), FakeRangePeer.Ending.BATCH_DONE)
                : new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        start(3, 4);

        fetch(c.get(0), c.get(9));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(d4c()).isEqualTo(1);
        assertThat(ranges(2)).containsExactly(List.of(c.get(0).point(), c.get(9).point()));
    }

    @Test
    void anExtraBodyInTheFetchOfOnePointPublishesItOnceOverTodaysPath() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        peer.rangeHook = (connection, number, path) -> number == 1
                ? new FakeRangePeer.Reply(List.of(c.get(4), c.get(5)), FakeRangePeer.Ending.BATCH_DONE)
                : new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        start(3, 4);

        fetch(c.get(4), c.get(4));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(List.of(c.get(4))));
        assertThat(d4c()).isEqualTo(1);
    }

    @Test
    void aConnectionLossInsideTheMutableZoneResumesWindowedFromThere() throws Exception {
        List<RangeTestBlock> c = chain(12);
        peer.select(c);
        //k = 6: F = 6; the zone's window delivers 7..9, then the peer closes the connection
        faultAt(c.get(9), (before, path) -> new FakeRangePeer.Reply(before, FakeRangePeer.Ending.CLOSE));
        start(6, 100);

        fetch(c.get(0), c.get(11));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(d4c()).isZero();
        assertThat(peer.received(2, 4).stream().filter(r -> r.connection() == 2)
                .map(FakeRangePeer.Received::points).toList())
                .containsExactly(List.of(c.get(11).point()), List.of(c.get(8).point()));
    }

    @Test
    void aListenerExceptionOnFromThenAConnectionLossDoesNotDeliverItAgain() throws Exception {
        List<RangeTestBlock> c = chain(12);
        peer.select(c);
        listener.throwOnBlock = c.get(0).hash();
        listener.throwOnce = true;
        //the first window is cut before its first block: from's delivery ended in onParsingError, so it is not a
        //resume position, and the range starts over (today's cursor did not advance either)
        peer.rangeHook = (connection, number, path) -> number == 3
                ? new FakeRangePeer.Reply(List.of(), FakeRangePeer.Ending.CLOSE)
                : new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        start(3, 4);

        fetch(c.get(0), c.get(11));
        awaitEnd();

        //from was queued before the loss: it is not fetched or delivered again (the resume position is the last
        //queued block); its listener exception is its onParsingError, in its place
        List<String> expected = new ArrayList<>(List.of("batchStarted", "block " + c.get(0).hash(), "parsingError"));
        expected.addAll(blocks(c.subList(1, c.size())));
        expected.add("batchDone");
        assertThat(listener.withoutDisconnects()).isEqualTo(expected);
        assertThat(d4c()).isZero();
    }

    /** Musashi w49 blocks 31395 and 31396: 31396 certifies the EB 31395 announced. */
    private List<RangeTestBlock> certifyingChain() throws Exception {
        peer.acceptV16 = true;
        List<RangeTestBlock> c = List.of(RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31395.hex")),
                RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31396.hex")));
        peer.select(c);
        return c;
    }

    @Test
    void aCertifyingBlockIsDeliveredCompleteOnTheWindowedPath() throws Exception {
        List<RangeTestBlock> c = certifyingChain();
        peer.leiosBlockReply = FakeN2NPeer.fixture("msg-leios-block-d0a14566.hex");
        peer.leiosTxsReply = FakeN2NPeer.fixture("msg-leios-block-txs-d0a14566.hex");
        start(LeiosConfig.builder());

        fetch(c.get(1), c.get(1));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(List.of(c.get(1))));
        assertThat(listener.blocks.get(0).getTransactionBodies()).hasSize(236);
        assertThat(listener.blocks.get(0).getLeiosEndorserBlock().getEbHash()).isEqualTo(EndorserBlockResolverTest.EB);
        assertThat(d4c()).isZero();
        //D4b: from's parent, never read, was found and fetched on the range's own connection
        assertThat(peer.connections.get()).isEqualTo(1);
        assertThat(peer.rangesRequested()).contains(List.of(c.get(0).point(), c.get(0).point()));
    }

    @Test
    void aParentThatCannotBeFoundOnTheConnectionIsLeftToTheSideConnection() throws Exception {
        List<RangeTestBlock> c = certifyingChain();
        peer.leiosBlockReply = FakeN2NPeer.fixture("msg-leios-block-d0a14566.hex");
        peer.leiosTxsReply = FakeN2NPeer.fixture("msg-leios-block-txs-d0a14566.hex");
        //the main connection's search finds nothing below from; a side connection's does
        peer.hiddenFromIntersect = (connection, point) -> connection == 1 && point.getHash().equals(c.get(0).hash());
        start(LeiosConfig.builder());

        fetch(c.get(1), c.get(1));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(List.of(c.get(1))));
        assertThat(listener.blocks.get(0).getTransactionBodies()).hasSize(236);
        assertThat(peer.connections.get()).isGreaterThan(1); //the side connection searched
    }

    @Test
    void aHaltOnTheWindowedPathStopsTheRange() throws Exception {
        List<RangeTestBlock> c = certifyingChain(); //no LeiosFetch reply: the EB cannot be had
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                LeiosConfig.builder().oneConnection(true).build(), 1_500, 200);
        sync.start(listener);

        fetch(c.get(1), c.get(1));
        waitUntil(() -> listener.calls.stream().anyMatch(call -> call.contains("SYNC_HALTED")), 20_000);
        Thread.sleep(500);

        assertThat(listener.withoutDisconnects()).first().isEqualTo("batchStarted");
        assertThat(listener.withoutDisconnects()).noneMatch(call -> call.startsWith("block")
                || call.equals("batchDone"));
        assertThat(sync.isRunning()).isFalse();
    }

    // ---- review round 2 ----

    @Test
    void aCheckedExceptionFromTheListenerIsTheBlocksParsingErrorAndTheRangeGoesOn() throws Exception {
        List<RangeTestBlock> c = chain(12);
        peer.select(c);
        listener.throwOnBlock = c.get(4).hash();
        listener.throwChecked = true;
        start(3, 4);

        fetch(c.get(0), c.get(11));
        awaitEnd();

        List<String> expected = new ArrayList<>(batch(c));
        expected.add(expected.indexOf("block " + c.get(4).hash()) + 1, "parsingError");
        assertThat(listener.withoutDisconnects()).isEqualTo(expected);
        assertThat(listener.parsingErrors.get(0).getCause()).isInstanceOf(java.io.IOException.class);
        assertThat(d4c()).isZero();
    }

    @Test
    void aStopInsideOnBlockEndsTheRangeNothingNewIsWrittenOrDelivered() throws Exception {
        List<RangeTestBlock> c = chain(400);
        peer.select(c);
        stopOnBlock(c.get(9));
        start(3, 4);

        fetch(c.get(0), c.get(399));
        waitUntil(() -> listener.calls.contains("block " + c.get(9).hash()), 20_000);
        Thread.sleep(300); //requests the loop wrote before it saw the stop may still be on the wire
        long written = peer.received.stream().filter(r -> r.protocol() == 2 || r.protocol() == 3).count();
        Thread.sleep(700);

        assertThat(peer.received.stream().filter(r -> r.protocol() == 2 || r.protocol() == 3).count())
                .as("nothing written after the stop").isEqualTo(written);
        assertThat(listener.withoutDisconnects()).last().isEqualTo("block " + c.get(9).hash());
        assertThat(sync.isRunning()).isFalse();
    }

    private void stopOnBlock(RangeTestBlock block) {
        listener.onCall = call -> {
            if (call.equals("block " + block.hash()))
                sync.stop();
        };
    }

    @Test
    void whileBatchDoneRunsTheDeliveringListenersOwnFetchWinsOverAHeldOne() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        AtomicReference<Throwable> other = new AtomicReference<>();
        AtomicReference<Throwable> own = new AtomicReference<>();
        AtomicBoolean once = new AtomicBoolean();
        listener.onCall = call -> {
            if (call.equals("batchDone") && once.compareAndSet(false, true)) {
                Thread caller = new Thread(() -> { //another thread, while batchDone runs: held, without waiting
                    try {
                        fetch(c.get(9), c.get(9));
                    } catch (Throwable e) {
                        other.set(e);
                    }
                });
                caller.start();
                try {
                    caller.join(5_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                try {
                    fetch(c.get(9), c.get(9)); //the delivering listener's own fetch: admitted
                } catch (Throwable e) {
                    own.set(e);
                }
            }
        };
        start(3, 4);

        fetch(c.get(0), c.get(9));
        waitUntil(() -> listener.count("batchDone") == 2, 20_000);

        Thread.sleep(300);
        assertThat(other.get()).isNull();
        assertThat(own.get()).isNull();
        List<String> expected = new ArrayList<>(batch(c));
        expected.addAll(batch(List.of(c.get(9)))); //the listener's own: the held one is dropped
        assertThat(listener.withoutDisconnects()).isEqualTo(expected);
    }

    @Test
    void aSlowThrowingBatchDoneAtReconnectKeepsTheNewConnection() throws Exception {
        List<RangeTestBlock> c = chain(6);
        peer.select(c);
        //the last window arrives whole, then the connection closes before BatchDone: batchDone comes from the
        //reconnect's handshake, and it is slow and throws
        peer.rangeHook = (connection, number, path) -> number == 3
                ? new FakeRangePeer.Reply(path, FakeRangePeer.Ending.CLOSE)
                : new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        AtomicBoolean once = new AtomicBoolean();
        listener.onCall = call -> {
            if (call.equals("batchDone") && once.compareAndSet(false, true)) {
                try {
                    Thread.sleep(1_500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("batchDone failed");
            }
        };
        start(10, 10);

        fetch(c.get(0), c.get(5));
        AtomicBoolean fetched = new AtomicBoolean();
        waitUntil(() -> { //admitted once that batchDone has returned (thrown)
            if (!fetched.get()) {
                try {
                    fetch(c.get(2), c.get(2));
                    fetched.set(true);
                } catch (IllegalStateException inProgress) {
                    //not yet
                }
            }
            return fetched.get();
        }, 20_000);
        waitUntil(() -> listener.count("batchDone") == 2, 20_000);

        assertThat(peer.connections.get()).as("the reconnect's connection stays up").isEqualTo(2);
        assertThat(sync.isRunning()).isTrue();
    }

    @Test
    void aThrowingOnDisconnectNeitherStopsTheReconnectNorTheRange() throws Exception {
        List<RangeTestBlock> c = chain(20);
        peer.select(c);
        faultAt(c.get(8), (before, path) -> new FakeRangePeer.Reply(before, FakeRangePeer.Ending.CLOSE));
        start(3, 5);
        listener.onCall = call -> {
            if (call.equals("disconnect"))
                throw new IllegalStateException("onDisconnect failed");
        };

        fetch(c.get(0), c.get(19));
        awaitEnd();

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(peer.connections.get()).isEqualTo(2);
    }

    // ---- review round 3 ----

    @Test
    void aFetchFromAnotherThreadWokenByBatchDoneIsServedAfterIt() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        CountDownLatch inBatchDone = new CountDownLatch(1);
        AtomicBoolean once = new AtomicBoolean();
        listener.onCall = call -> {
            if (call.equals("batchDone") && once.compareAndSet(false, true)) {
                inBatchDone.countDown();
                try {
                    Thread.sleep(300); //batchDone goes on while the other thread fetches
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        start(3, 4);
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread probe = new Thread(() -> {
            try {
                inBatchDone.await(20, TimeUnit.SECONDS);
                fetch(c.get(9), c.get(9));
            } catch (Throwable e) {
                failed.set(e);
            }
        });
        probe.start();

        fetch(c.get(0), c.get(9));
        waitUntil(() -> listener.count("batchDone") == 2, 20_000);

        assertThat(failed.get()).isNull();
        List<String> expected = new ArrayList<>(batch(c));
        expected.addAll(batch(List.of(c.get(9))));
        assertThat(listener.withoutDisconnects()).isEqualTo(expected);
    }

    @Test
    void aStartSharingTheListenerWaitsForTheBatchDoneThatStartedIt() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        BlockRangeSync[] next = new BlockRangeSync[1];
        AtomicBoolean once = new AtomicBoolean();
        listener.onCall = call -> {
            if (call.equals("batchDone") && once.compareAndSet(false, true)) {
                next[0] = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC, LeiosConfig.builder()
                        .oneConnection(true).securityParameter(3).windowBlocks(4).build());
                next[0].start(listener); //its start-up onDisconnect comes here, nested, as today
                next[0].fetch(c.get(9).point(), c.get(9).point());
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                listener.calls.add("exit batchDone");
            }
        };
        start(3, 4);
        try {
            fetch(c.get(0), c.get(9));
            waitUntil(() -> listener.count("batchDone") == 2, 20_000);

            int exit = listener.calls.indexOf("exit batchDone");
            assertThat(listener.calls.subList(exit + 1, listener.calls.size()))
                    .as("the second start's callbacks come after the first one's batchDone returned")
                    .containsSubsequence("batchStarted", "block " + c.get(9).hash(), "batchDone");
            assertThat(listener.calls.subList(0, exit)).filteredOn("batchStarted"::equals).hasSize(1);
        } finally {
            if (next[0] != null)
                next[0].stop();
        }
    }

    @Test
    void blockSyncWithTheFeatureOnHasTodaysCallbacksOnItsDeliveryThread() throws Exception {
        List<RangeTestBlock> c = chain(10);
        peer.select(c);
        List<String> off = tipSync(c, false);
        List<String> on = tipSync(c, true);

        //ADR 0018 D10: the same callbacks in the same order, delivered on the start's own thread
        assertThat(on.stream().map(call -> call.replace(" on yaci-blocksync-delivery", " on the connection's loop"))
                .toList()).isEqualTo(off);
        //the connection start's onDisconnect stays on the starting thread (D1's start-up exception)
        String starting = "disconnect on " + Thread.currentThread().getName().replaceAll("-\\d+$", "");
        assertThat(on).filteredOn(call -> !call.equals(starting))
                .isNotEmpty().allMatch(call -> call.endsWith(" on yaci-blocksync-delivery"));
    }

    /** BlockSync from block 6 to the tip; each callback with the kind of thread it ran on. */
    private List<String> tipSync(List<RangeTestBlock> c, boolean oneConnection) throws Exception {
        List<String> calls = new CopyOnWriteArrayList<>();
        RangeRecorder recorder = new RangeRecorder();
        recorder.onCall = call -> calls.add(call + " on " + (Thread.currentThread().getName().startsWith("nio")
                ? "the connection's loop" : Thread.currentThread().getName().replaceAll("-\\d+$", "")));
        BlockSync tip = new BlockSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC, c.get(5).point(),
                LeiosConfig.builder().oneConnection(oneConnection).build());
        try {
            tip.startSync(c.get(5).point(), recorder);
            waitUntil(() -> calls.stream().filter(call -> call.startsWith("batchDone on ")).count() == 4, 20_000);
            assertThat(recorder.blocks).hasSize(4);
        } finally {
            tip.stop();
        }
        // ChainSync and BlockFetch each notify at start and again on close. Paced delivery posts both
        // close callbacks asynchronously, so wait on the actual list being compared before taking a snapshot.
        waitUntil(() -> calls.stream().filter(call -> call.startsWith("disconnect on ")).count() == 4, 5000);
        return List.copyOf(calls);
    }

    private static int indexOf(List<RangeTestBlock> chain, Point point) {
        for (int i = 0; i < chain.size(); i++)
            if (chain.get(i).point().equals(point))
                return i;
        return -1;
    }
}
