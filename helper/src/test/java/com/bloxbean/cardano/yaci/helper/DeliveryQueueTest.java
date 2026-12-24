package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.network.ConnectionPolicy;
import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.helper.listener.BlockFetchAgentListenerAdapter;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.bloxbean.cardano.yaci.helper.EndorserBlockResolverTest.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The per-start delivery queue, its gate as deferral, admission, and the lifecycle fixes that go with them
 * (ADR 0018 D1, D2; review round 4).
 */
class DeliveryQueueTest {
    private FakeRangePeer peer;
    private RangeRecorder listener;
    private BlockRangeSync sync;
    private final List<AutoCloseable> closing = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        peer = new FakeRangePeer();
        listener = new RangeRecorder();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (sync != null)
            sync.stop();
        for (AutoCloseable c : closing)
            c.close();
        peer.close();
    }

    private BlockRangeSync windowed(LeiosConfig.LeiosConfigBuilder config) {
        return new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC, config.oneConnection(true).build());
    }

    private static List<String> batch(List<RangeTestBlock> blocks) {
        List<String> calls = new ArrayList<>(List.of("batchStarted"));
        blocks.forEach(b -> calls.add("block " + b.hash()));
        calls.add("batchDone");
        return calls;
    }

    @Test
    void aPreAcceptCloseDuringTheBatchDoneToStartSyncHandoffDoesNotDeadlock() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(10);
        peer.select(c);
        peer.closeBeforeHandshake.add(2); //BlockSync's first connection closes before its handshake
        BlockSync[] tip = new BlockSync[1];
        CountDownLatch handedOver = new CountDownLatch(1);
        AtomicBoolean once = new AtomicBoolean();
        listener.onCall = call -> {
            if (call.equals("batchDone") && once.compareAndSet(false, true)) {
                sync.stop();
                tip[0] = new BlockSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC, c.get(5).point(),
                        LeiosConfig.builder().oneConnection(true).build());
                tip[0].startSync(c.get(5).point(), listener); //waits here for the new handshake, holding the gate
                listener.calls.add("exit batchDone");
                handedOver.countDown();
            }
        };
        sync = windowed(LeiosConfig.builder().securityParameter(3).windowBlocks(4));
        sync.start(listener);
        closing.add(() -> {
            if (tip[0] != null)
                tip[0].stop();
        });

        sync.fetch(c.get(0).point(), c.get(9).point());

        assertThat(handedOver.await(30, TimeUnit.SECONDS)).as("startSync returned inside batchDone").isTrue();
        waitUntil(() -> listener.calls.contains("intersactFound"), 20_000); //BlockSync is today's path (until D10)
        assertThat(listener.calls).contains("intersactFound");
    }

    @Test
    void aReconnectRightAfterTheFirstHandshakeIsReportedOnTheLoopNotToTheReturnedStarter() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(5);
        peer.select(c);
        peer.closeAfterHandshake.add(1);
        sync = windowed(LeiosConfig.builder().securityParameter(3).windowBlocks(4));
        sync.start(listener);

        waitUntil(() -> peer.connections.get() == 2 && listener.count("disconnect") == 3, 20_000);
        sync.fetch(c.get(0).point(), c.get(4).point());
        waitUntil(listener::ended, 20_000);

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(listener.count("disconnect")).as("start-up, close, the reconnect's").isEqualTo(3);
    }

    @Test
    void aReplacementDuringAThrowingBlockKeepsTheBlocksParsingErrorInItsPlace() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(10);
        peer.select(c);
        RangeTestBlock failing = c.get(4);
        listener.throwOnBlock = failing.hash();
        listener.throwOnce = true;
        AtomicBoolean once = new AtomicBoolean();
        listener.onCall = call -> {
            if (call.equals("block " + failing.hash()) && once.compareAndSet(false, true))
                sync.restart(listener); //replaced from inside the block's callback, which then throws
        };
        sync = windowed(LeiosConfig.builder().securityParameter(3).windowBlocks(4));
        sync.start(listener);

        sync.fetch(c.get(0).point(), c.get(9).point());
        waitUntil(() -> listener.calls.contains("parsingError"), 20_000);

        List<String> after = listener.calls.subList(listener.calls.indexOf("block " + failing.hash()) + 1,
                listener.calls.size());
        assertThat(after.stream().filter(call -> !call.equals("disconnect")).findFirst())
                .as("the block's error comes next; only the new start's nested start-up notification may precede it")
                .contains("parsingError");
        assertThat(listener.parsingErrors.get(0).getBlockCbor()).isEqualTo(failing.blockBytes());
    }

    @Test
    void ofTwoExternalFetchesWhileBatchDoneRunsTheFirstIsHeldAndServedTheSecondRefused() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(10);
        peer.select(c);
        CountDownLatch inBatchDone = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean once = new AtomicBoolean();
        listener.onCall = call -> {
            if (call.equals("batchDone") && once.compareAndSet(false, true)) {
                inBatchDone.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        sync = windowed(LeiosConfig.builder().securityParameter(3).windowBlocks(4));
        sync.start(listener);
        sync.fetch(c.get(0).point(), c.get(9).point());
        assertThat(inBatchDone.await(20, TimeUnit.SECONDS)).isTrue();

        sync.fetch(c.get(9).point(), c.get(9).point()); //held: no exception
        assertThatThrownBy(() -> sync.fetch(c.get(8).point(), c.get(8).point()))
                .isInstanceOf(IllegalStateException.class);
        release.countDown();
        waitUntil(() -> listener.count("batchDone") == 2, 20_000);

        List<String> expected = new ArrayList<>(batch(c));
        expected.addAll(batch(List.of(c.get(9))));
        assertThat(listener.withoutDisconnects()).isEqualTo(expected);
    }

    @Test
    void aPromotedDisconnectsExceptionReachesTheConnectionsPipeline() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        AtomicBoolean wrong = new AtomicBoolean();
        peer.rangeHook = (connection, number, path) -> {
            if (path.contains(c.get(8)) && wrong.compareAndSet(false, true)) //a wrong block: D4c
                return new FakeRangePeer.Reply(List.of(c.get(9)), FakeRangePeer.Ending.BATCH_DONE);
            return new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        };
        CountDownLatch handshake = new CountDownLatch(1);
        peer.holdHandshake = handshake;
        WindowedRangeClient client = WindowedRangeLifecycleTest.windowedClient("127.0.0.1", peer.port(),
                NodeClientConfig.defaultConfig(), listener, new StartConnection.Timings(1_000, 30_000), 32L << 20);
        closing.add(client::shutdown);
        client.start();
        List<Throwable> caught = new CopyOnWriteArrayList<>();
        listener.onCall = call -> {
            if (call.equals("disconnect"))
                throw new IllegalStateException("onDisconnect failed");
        };

        client.fetch(c.get(0).point(), c.get(19).point());
        waitUntil(() -> peer.connections.get() == 2 && client.lifecycle().current() != null
                && client.lifecycle().current().isRegistered(), 10_000);
        client.lifecycle().current().channel().pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                caught.add(cause);
            }
        });
        waitUntil(() -> !caught.isEmpty(), 10_000); //the promotion, after 1 s
        handshake.countDown();
        waitUntil(listener::ended, 20_000);

        assertThat(caught.get(0)).hasMessage("onDisconnect failed");
        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
    }

    @Test
    void aLocalBindPortOutOfRangeFailsTheStartAtOnce() {
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                LeiosConfig.builder().oneConnection(true).build(),
                NodeClientConfig.builder().localBindPort(70_000).build());
        long began = System.nanoTime();

        assertThatThrownBy(() -> sync.start(listener)).isInstanceOf(IllegalArgumentException.class);
        assertThat(System.nanoTime() - began).isLessThan(TimeUnit.SECONDS.toNanos(5));
    }

    @Test
    void aRefusedHandshakeMovesOnToTheNextCandidateOfTheCycle() throws Exception {
        FakeRangePeer refusing = new FakeRangePeer();
        closing.add(refusing);
        refusing.refuseHandshake.add(1);
        peer.select(WindowedRangeTest.chain(3));
        List<SocketAddress> candidates = List.of(new InetSocketAddress("127.0.0.1", refusing.port()),
                new InetSocketAddress("127.0.0.1", peer.port()));
        DeliveryQueue queue = new DeliveryQueue(listener, 32L << 20, 50);
        WindowedRangeClient client = new WindowedRangeClient("127.0.0.1", peer.port(),
                new ConnectionPolicy(() -> candidates, NodeClientConfig.defaultConfig()), FakeRangePeer.MAGIC,
                RangeSettings.of(3, 4, 2L << 20), new BlockFetchAgentListenerAdapter(queue), queue, () -> false,
                StartConnection.Timings.DEFAULT);
        closing.add(client::shutdown);
        long began = System.nanoTime();

        client.start();

        assertThat(System.nanoTime() - began).as("no 8 s retry delay between candidates")
                .isLessThan(TimeUnit.SECONDS.toNanos(5));
        assertThat(refusing.connections.get()).isEqualTo(1);
        assertThat(peer.connections.get()).isEqualTo(1);
    }

    @Test
    void aSlowListenerStopsWindowsWhileKeepAlivesAreStillAnswered() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(400);
        peer.select(c);
        listener.onCall = call -> {
            if (call.startsWith("block")) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        sync = windowed(LeiosConfig.builder().securityParameter(3).windowBlocks(4).windowBytes(4_000)
                .headersInFlight(4).deliveryBudgetBytes(22_000).prefetchBudgetPercent(0)); //16 headers (the buffer
        //of 8 and two windows' worth) and one window of four 1 KB blocks
        sync.start(listener);

        sync.fetch(c.get(0).point(), c.get(399).point());
        Thread.sleep(1_500);
        sync.sendKeepAliveMessage(77);
        waitUntil(() -> sync.getLastKeepAliveResponseCookie() == 77, 2_000);

        assertThat(sync.getLastKeepAliveResponseCookie()).as("answered while the listener is slow").isEqualTo(77);
        long windows = peer.received(3, 0).size();
        assertThat(windows).as("windows stopped at the budget").isLessThan(20);
        assertThat(listener.calls.stream().filter(call -> call.startsWith("block")).count()).isLessThan(30);
    }

    // ---- review round 5 ----

    @Test
    void aStrictHaltBehindABlockedCallbackStillDeliversItsReportAndWhatPrecededIt() throws Exception {
        List<RangeTestBlock> c = List.of(RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31395.hex")),
                RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31396.hex")));
        peer.acceptV16 = true;
        peer.select(c); //no LeiosFetch reply: 31395's endorser block cannot be had
        CountDownLatch inRetrying = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        listener.onCall = call -> {
            if (call.equals("unavailable RETRYING") && inRetrying.getCount() > 0) {
                inRetrying.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        //the budget is well above the 1-2 s that 31395's parent search takes from slot 655205 (its parent
        //is not served), so a first attempt fails and is retried before the halt
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                LeiosConfig.builder().oneConnection(true).build(), 6_000, 200);
        sync.start(listener);

        sync.fetch(c.get(0).point(), c.get(1).point());
        assertThat(inRetrying.await(20, TimeUnit.SECONDS)).isTrue(); //the front's budget runs while it blocks
        waitUntil(() -> !sync.isRunning(), 20_000); //halted while the listener is still in the first RETRYING
        release.countDown();
        waitUntil(() -> listener.calls.contains("unavailable SYNC_HALTED"), 10_000);
        Thread.sleep(1_000);

        List<String> calls = listener.calls; //raw: nothing after SYNC_HALTED, not even the halt's close (C25)
        int started = calls.indexOf("batchStarted");
        assertThat(calls.subList(0, started)).allMatch("disconnect"::equals);
        assertThat(calls.subList(started + 1, calls.size() - 1))
                .allMatch(call -> call.equals("unavailable RETRYING") || call.equals("disconnect"));
        assertThat(calls).last().isEqualTo("unavailable SYNC_HALTED");
    }

    @Test
    void todaysPathStartsOnlyAfterTheQueueDrained() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        AtomicBoolean wrong = new AtomicBoolean();
        peer.rangeHook = (connection, number, path) -> {
            if (path.contains(c.get(8)) && wrong.compareAndSet(false, true)) { //10 in 9's place: D4c from 8
                List<RangeTestBlock> served = new ArrayList<>(path.subList(0, path.indexOf(c.get(8))));
                served.add(c.get(9));
                return new FakeRangePeer.Reply(served, FakeRangePeer.Ending.BATCH_DONE);
            }
            return new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        };
        CountDownLatch inBlock3 = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        listener.onCall = call -> {
            if (call.equals("block " + c.get(2).hash())) {
                inBlock3.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        sync = windowed(LeiosConfig.builder().securityParameter(3).windowBlocks(4));
        sync.start(listener);

        sync.fetch(c.get(0).point(), c.get(19).point());
        assertThat(inBlock3.await(20, TimeUnit.SECONDS)).isTrue();
        waitUntil(() -> peer.connections.get() == 2, 10_000); //the fresh connection of D4c is up
        Thread.sleep(500);
        assertThat(peer.received(3, 0).stream().filter(r -> r.connection() == 2))
                .as("no D4c request while blocks are still queued").isEmpty();
        release.countDown();
        waitUntil(() -> listener.ended(), 20_000);

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(sync.d4cRanges()).isEqualTo(1);
    }

    /** D4c from 7 (10 in 9's place), then the D4c request's connection closes right after block 12. */
    private FakeRangePeer.RangeHook d4cThenCloseAfter12(List<RangeTestBlock> c) {
        AtomicBoolean wrong = new AtomicBoolean();
        AtomicBoolean closed = new AtomicBoolean();
        return (connection, number, path) -> {
            if (path.contains(c.get(8)) && wrong.compareAndSet(false, true)) {
                List<RangeTestBlock> served = new ArrayList<>(path.subList(0, path.indexOf(c.get(8))));
                served.add(c.get(9));
                return new FakeRangePeer.Reply(served, FakeRangePeer.Ending.BATCH_DONE);
            }
            if (connection == 2 && path.contains(c.get(12)) && closed.compareAndSet(false, true))
                return new FakeRangePeer.Reply(path.subList(0, path.indexOf(c.get(12)) + 1),
                        FakeRangePeer.Ending.CLOSE);
            return new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        };
    }

    @Test
    void onD4cABlockWhoseListenerThrewIsNotDeliveredAgainAfterAReconnect() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        peer.rangeHook = d4cThenCloseAfter12(c);
        listener.throwOnBlock = c.get(12).hash();
        listener.throwOnce = true; //a replay would not throw again, but would show twice
        sync = windowed(LeiosConfig.builder().securityParameter(3).windowBlocks(4));
        sync.start(listener);

        sync.fetch(c.get(0).point(), c.get(19).point());
        waitUntil(listener::ended, 20_000);

        assertThat(sync.d4cRanges()).isEqualTo(1);
        assertThat(listener.count("block " + c.get(12).hash())).as("C22: not replayed").isEqualTo(1);
        List<String> calls = listener.withoutDisconnects();
        assertThat(calls.get(calls.indexOf("block " + c.get(12).hash()) + 1)).isEqualTo("parsingError");
        assertThat(calls).last().isEqualTo("batchDone");
    }

    @Test
    void onD4cAListenerThatStopsAndThrowsStillGetsItsParsingError() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        peer.rangeHook = d4cThenCloseAfter12(c);
        listener.throwOnBlock = c.get(12).hash();
        listener.onCall = call -> {
            if (call.equals("block " + c.get(12).hash()))
                sync.stop(); //then throws: the error is part of the admitted block
        };
        sync = windowed(LeiosConfig.builder().securityParameter(3).windowBlocks(4));
        sync.start(listener);

        sync.fetch(c.get(0).point(), c.get(19).point());
        waitUntil(() -> listener.calls.contains("parsingError"), 20_000);
        Thread.sleep(500);

        List<String> calls = listener.calls;
        int failed = calls.indexOf("block " + c.get(12).hash());
        assertThat(calls.subList(failed + 1, calls.size())).as("C22: after the stop, only its error and the close")
                .containsExactly("parsingError", "disconnect");
        assertThat(listener.parsingErrors.get(0).getBlockCbor()).as("with its bytes").isNotNull();
    }

    // ---- review round 6 ----

    @Test
    void aFreshD4cConnectionLostWhileTheQueueDrainsIsReplacedAndD4cGoesOnTheNextOne() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        AtomicBoolean wrong = new AtomicBoolean();
        peer.rangeHook = (connection, number, path) -> {
            if (path.contains(c.get(8)) && wrong.compareAndSet(false, true)) { //10 in 9's place: D4c from 8
                List<RangeTestBlock> served = new ArrayList<>(path.subList(0, path.indexOf(c.get(8))));
                served.add(c.get(9));
                return new FakeRangePeer.Reply(served, FakeRangePeer.Ending.BATCH_DONE);
            }
            return new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        };
        CountDownLatch inBlock3 = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        listener.onCall = call -> {
            if (call.equals("block " + c.get(2).hash())) {
                inBlock3.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                LeiosConfig.builder().oneConnection(true).securityParameter(3).windowBlocks(4).build(),
                NodeClientConfig.builder().initialRetryDelayMs(100).build(), 1_500, 200);
        sync.start(listener);

        sync.fetch(c.get(0).point(), c.get(19).point());
        assertThat(inBlock3.await(20, TimeUnit.SECONDS)).isTrue();
        waitUntil(() -> peer.connections.get() == 2, 10_000); //D4c's fresh connection is up; the queue is not drained
        Thread.sleep(300);
        CountDownLatch nextHandshake = new CountDownLatch(1);
        peer.holdHandshake = nextHandshake;
        peer.dropConnections(); //lost before the drain completes
        waitUntil(() -> peer.connections.get() == 3, 10_000); //its handshake is held: no connection is up
        release.countDown();
        waitUntil(() -> listener.calls.contains("block " + c.get(7).hash()), 10_000); //the queue drained meanwhile
        Thread.sleep(300);
        nextHandshake.countDown();
        waitUntil(() -> listener.ended(), 20_000);

        assertThat(peer.received(3, 0).stream().filter(r -> r.connection() == 2)).as("nothing sent on the lost link")
                .isEmpty();
        assertThat(peer.received(3, 0).stream().filter(r -> r.connection() == 3)).hasSize(1);
        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
    }

    @Test
    void aStopAfterAHaltWasReportedDeliversNothingMore() throws Exception {
        List<RangeTestBlock> c = List.of(RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31395.hex")),
                RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31396.hex")));
        peer.acceptV16 = true;
        peer.select(c); //no LeiosFetch reply: 31395's endorser block cannot be had
        CountDownLatch inRetrying = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        listener.onCall = call -> {
            if (call.equals("unavailable RETRYING") && inRetrying.getCount() > 0) {
                inRetrying.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        //a budget well above 31395's parent search (as in the test above), for a first attempt to be retried
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                LeiosConfig.builder().oneConnection(true).build(), 6_000, 200);
        sync.start(listener);
        sync.fetch(c.get(0).point(), c.get(1).point());
        assertThat(inRetrying.await(20, TimeUnit.SECONDS)).isTrue();
        waitUntil(() -> !sync.isRunning(), 20_000); //halted: its report is queued behind the blocked callback

        sync.stop(); //explicit: wins over the halt's position
        release.countDown();
        Thread.sleep(500);

        assertThat(listener.withoutDisconnects()).containsExactly("batchStarted", "unavailable RETRYING");
    }

    @Test
    void eachRangeSetsItsOwnDeliveryModeOnceAQueuedRangeFollowsADirectD4c() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(30);
        peer.select(c);
        AtomicBoolean wrong = new AtomicBoolean();
        peer.rangeHook = (connection, number, path) -> {
            if (path.contains(c.get(8)) && wrong.compareAndSet(false, true)) { //range A: D4c from 8
                List<RangeTestBlock> served = new ArrayList<>(path.subList(0, path.indexOf(c.get(8))));
                served.add(c.get(9));
                return new FakeRangePeer.Reply(served, FakeRangePeer.Ending.BATCH_DONE);
            }
            return new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        };
        java.util.Map<String, String> threadOf = new java.util.concurrent.ConcurrentHashMap<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        listener.onCall = call -> {
            threadOf.put(call, Thread.currentThread().getName());
            if (call.equals("batchDone") && listener.count("batchDone") == 1) {
                try {
                    sync.fetch(c.get(14).point(), c.get(29).point()); //B, from inside A's direct batchDone
                } catch (Throwable t) {
                    failure.set(t);
                }
            }
        };
        sync = windowed(LeiosConfig.builder().securityParameter(3).windowBlocks(4));
        sync.start(listener);

        sync.fetch(c.get(0).point(), c.get(14).point());
        waitUntil(() -> listener.count("batchDone") == 2, 20_000);

        assertThat(failure.get()).isNull();
        assertThat(sync.d4cRanges()).isEqualTo(1);
        assertThat(threadOf.get("block " + c.get(2).hash())).as("A before the seam: queued")
                .startsWith("yaci-delivery");
        assertThat(threadOf.get("block " + c.get(12).hash())).as("A's D4c: direct, on the loop").doesNotStartWith(
                "yaci-delivery");
        assertThat(threadOf.get("block " + c.get(20).hash())).as("B: queued again").startsWith("yaci-delivery");
        assertThat(threadOf.get("block " + c.get(29).hash())).startsWith("yaci-delivery");
    }

    // ---- review round 10 ----

    @Test
    void aFetchAfterASecondConcurrentStopReturnedWritesNothing() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(6);
        peer.select(c);
        sync = windowed(LeiosConfig.builder().securityParameter(3).windowBlocks(4));
        sync.start(listener);
        sync.fetch(c.get(0).point(), c.get(2).point());
        waitUntil(listener::ended, 20_000);
        CountDownLatch paused = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean();
        ClientRetirement.beforeShutdown = client -> {
            if (client instanceof WindowedRangeClient && first.compareAndSet(false, true)) {
                paused.countDown(); //stop A claimed the shutdown, and pauses before running it
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        Thread stopA = new Thread(sync::stop);
        try {
            stopA.start();
            assertThat(paused.await(10, TimeUnit.SECONDS)).isTrue();
            sync.stop(); //stop B sees A's claim and returns
            long chainSyncBefore = peer.received.stream().filter(r -> r.protocol() == 2).count();

            try {
                sync.fetch(c.get(2).point(), c.get(5).point());
            } catch (IllegalStateException expected) { //refused: the start is retired
            }
            Thread.sleep(500);

            assertThat(peer.received.stream().filter(r -> r.protocol() == 2).count())
                    .as("no FindIntersect after stop() returned").isEqualTo(chainSyncBefore);
        } finally {
            release.countDown();
            ClientRetirement.beforeShutdown = client -> {
            };
            stopA.join(10_000);
        }
    }
}
