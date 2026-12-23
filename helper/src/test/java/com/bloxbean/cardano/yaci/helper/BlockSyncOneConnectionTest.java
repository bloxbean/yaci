package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.bloxbean.cardano.yaci.helper.EndorserBlockResolverTest.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link BlockSync} on one connection (ADR 0018 D10), against {@link FakeRangePeer}: the endorser block comes over
 * LeiosFetch on the sync's own connection, callbacks run on its delivery thread, and ChainSync is paced by delivery.
 */
class BlockSyncOneConnectionTest {
    private FakeRangePeer peer;
    private RangeRecorder listener;
    private BlockSync sync;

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

    /** Musashi w49 blocks 31395, 31396 and 31397: 31396 certifies the EB 31395 announced. */
    private List<RangeTestBlock> certifyingChain() throws Exception {
        peer.acceptV16 = true;
        List<RangeTestBlock> c = List.of(RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31395.hex")),
                RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31396.hex")),
                RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31397.hex")));
        peer.select(c);
        return c;
    }

    private void serveEndorserBlock() throws Exception {
        peer.leiosBlockReply = FakeN2NPeer.fixture("msg-leios-block-d0a14566.hex");
        peer.leiosTxsReply = FakeN2NPeer.fixture("msg-leios-block-txs-d0a14566.hex");
    }

    private void start(RangeTestBlock from, LeiosConfig config, long budgetMillis) {
        sync = new BlockSync("127.0.0.1", peer.port(), from.point(),
                N2NVersionTableConstant.v4AndAbove(FakeRangePeer.MAGIC), config, budgetMillis, 200);
        sync.startSync(from.point(), listener);
    }

    private void start(RangeTestBlock from) {
        start(from, LeiosConfig.defaultConfig(), CompleteBlockAssembler.BUDGET_MILLIS);
    }

    private static List<String> blocks(List<RangeTestBlock> blocks) {
        List<String> calls = new ArrayList<>();
        for (RangeTestBlock block : blocks) {
            calls.add("rollforward");
            calls.add("batchStarted");
            calls.add("block " + block.hash());
            calls.add("batchDone");
        }
        return calls;
    }

    /** startSync intersects twice (the second time at the point found), as today; then the peer rolls back to it. */
    private static List<String> following(List<RangeTestBlock> blocks) {
        List<String> calls = new ArrayList<>(List.of("intersactFound", "intersactFound", "onRollback"));
        calls.addAll(blocks(blocks));
        return calls;
    }

    private long requestNexts(int connection) {
        return peer.received(2, 0).stream().filter(r -> r.connection() == connection).count();
    }

    @Test
    void oneConnectionIsTheDefault() {
        assertThat(LeiosConfig.defaultConfig().isOneConnection()).isTrue();
    }

    @Test
    void aStartWhoseFirstBlockIsCertifyingIsCompletedOnTheSameConnection() throws Exception {
        List<RangeTestBlock> c = certifyingChain();
        serveEndorserBlock();
        start(c.get(0));

        waitUntil(() -> listener.calls.contains("block " + c.get(2).hash()), 20_000);

        //the parent (the intersection) is fetched privately: no callback for it
        assertThat(listener.withoutDisconnects()).isEqualTo(following(c.subList(1, 3)));
        assertThat(listener.blocks.get(0).getTransactionBodies()).hasSize(236);
        assertThat(listener.blocks.get(0).getLeiosEndorserBlock().getEbHash()).isEqualTo(EndorserBlockResolverTest.EB);
        assertThat(peer.connections.get()).isEqualTo(1);
        assertThat(peer.rangesRequested()).contains(List.of(c.get(0).point(), c.get(0).point()));
        assertThat(peer.received(19, 1)).hasSize(1); //one EB request
        assertThat(listener.unavailable).isEmpty();
    }

    @Test
    void callbacksRunOnTheDeliveryThreadNotTheEventLoop() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(5);
        peer.select(c);
        List<String> threads = new java.util.concurrent.CopyOnWriteArrayList<>();
        listener.onCall = call -> threads.add(call + " on " + Thread.currentThread().getName());
        start(c.get(0));

        waitUntil(() -> listener.calls.contains("block " + c.get(4).hash()), 20_000);

        //the connection start's onDisconnect is delivered on the starting thread, as today (D1)
        assertThat(threads).filteredOn(call -> !call.startsWith("disconnect"))
                .isNotEmpty().allMatch(call -> call.endsWith(" on yaci-blocksync-delivery"));
        assertThat(threads).filteredOn(call -> call.startsWith("disconnect"))
                .allMatch(call -> call.equals("disconnect on " + Thread.currentThread().getName()));
        assertThat(listener.withoutDisconnects()).isEqualTo(following(c.subList(1, 5)));
    }

    @Test
    void theNextBlockIsAskedForOnlyOnceTheBlockWasDelivered() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(6);
        peer.select(c);
        CountDownLatch release = new CountDownLatch(1);
        String held = "block " + c.get(3).hash();
        listener.onCall = call -> {
            if (call.equals(held)) {
                try {
                    release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        start(c.get(0));

        waitUntil(() -> listener.calls.contains(held), 20_000);
        long asked = requestNexts(1);
        Thread.sleep(700); //today the next RequestNext would go out while onBlock still runs
        assertThat(requestNexts(1)).isEqualTo(asked);
        assertThat(listener.calls).doesNotContain("block " + c.get(4).hash());

        release.countDown();
        waitUntil(() -> listener.calls.contains("block " + c.get(5).hash()), 20_000);
        assertThat(listener.withoutDisconnects()).isEqualTo(following(c.subList(1, 6)));
    }

    @Test
    void fatalListenerErrorStopsBeforeTheNextBlockOrBatchDone() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(5);
        peer.select(c);
        String failed = "block " + c.get(1).hash();
        listener.onCall = call -> {
            if (call.equals(failed))
                throw new AssertionError("listener failed");
        };
        start(c.get(0));

        waitUntil(() -> listener.calls.contains(failed) && !sync.isRunning(), 5000);
        assertThat(listener.withoutDisconnects()).last().isEqualTo(failed);
        assertThat(listener.parsingErrors).isEmpty();
    }

    @Test
    void v15CertificateHaltsBeforeParentLookupOrLeiosFetch() throws Exception {
        List<RangeTestBlock> c = certifyingChain();
        peer.acceptV16 = false;
        start(c.get(0));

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
    void aListenerExceptionIsTheBlocksParsingErrorAndTheSyncGoesOn() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(5);
        peer.select(c);
        listener.throwOnBlock = c.get(2).hash();
        start(c.get(0));

        waitUntil(() -> listener.calls.contains("block " + c.get(4).hash()), 20_000);

        List<String> expected = new ArrayList<>(following(c.subList(1, 5)));
        expected.add(expected.indexOf("block " + c.get(2).hash()) + 1, "parsingError");
        assertThat(listener.withoutDisconnects()).isEqualTo(expected);
        assertThat(listener.parsingErrors.get(0).getCause()).isInstanceOf(IllegalStateException.class);
        //C8: yaci-store publishes these bytes in its ErrorEvent
        assertThat(listener.parsingErrors.get(0).getBlockCbor()).isEqualTo(c.get(2).blockBytes());
    }

    @Test
    void aFailedRollbackStallsTheSyncAsToday() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(5);
        peer.select(c);
        listener.throwOnRollback = true; //the peer rolls back to the intersection first
        start(c.get(0));

        waitUntil(() -> listener.calls.contains("onRollback"), 20_000);
        Thread.sleep(1_000);

        //no block of the new fork lands on state that was not rolled back (C4)
        assertThat(listener.withoutDisconnects()).noneMatch(call -> call.startsWith("block"));
    }

    @Test
    void noQueuedBlockIsDeliveredOnceStopReturned() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(4);
        peer.select(c);
        CountDownLatch inRollforward = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        listener.onCall = call -> {
            if (call.equals("rollforward") && inRollforward.getCount() > 0) {
                inRollforward.countDown();
                try {
                    release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        start(c.get(0));
        assertThat(inRollforward.await(20, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(500); //the block and its markers are queued behind the held rollforward

        sync.stop();
        release.countDown();
        Thread.sleep(700);

        assertThat(listener.withoutDisconnects()).noneMatch(call -> call.startsWith("block")
                || call.equals("batchStarted") || call.equals("batchDone"));
    }

    // ---- yaci-store's use (ADR 0018 C3, C5, C9, C11) ----

    /** C5/C3: yaci-store restarts from inside a callback, holding its own monitor. */
    @Test
    void aStartSyncFromInsideOnBlockRestartsWithoutDeadlockAndTheOldStartGoesQuiet() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(6);
        peer.select(c);
        Object storeMonitor = new Object();
        java.util.concurrent.atomic.AtomicLong callbackMillis = new java.util.concurrent.atomic.AtomicLong(-1);
        java.util.concurrent.atomic.AtomicBoolean restarted = new java.util.concurrent.atomic.AtomicBoolean();
        listener.onCall = call -> {
            if (call.equals("block " + c.get(3).hash()) && restarted.compareAndSet(false, true)) {
                long began = System.nanoTime();
                synchronized (storeMonitor) {
                    sync.startSync(c.get(1).point(), listener); //back to block 1, as a restart from the cursor
                }
                callbackMillis.set((System.nanoTime() - began) / 1_000_000);
            }
        };
        start(c.get(0));

        waitUntil(() -> listener.count("block " + c.get(5).hash()) >= 1 && restarted.get()
                && listener.calls.lastIndexOf("block " + c.get(5).hash())
                        > listener.calls.lastIndexOf("block " + c.get(3).hash()), 30_000);
        Thread.sleep(500);

        assertThat(callbackMillis.get()).isBetween(0L, 5_000L);
        List<String> calls = listener.withoutDisconnects();
        List<String> afterRestart = calls.subList(calls.indexOf("block " + c.get(3).hash()) + 1, calls.size());
        //the new start: intersections and the rollback to block 1, then blocks 2..5 once each
        assertThat(afterRestart.stream().filter(x -> x.startsWith("block")).toList()).containsExactly(
                "block " + c.get(2).hash(), "block " + c.get(3).hash(), "block " + c.get(4).hash(),
                "block " + c.get(5).hash());
        assertThat(afterRestart).contains("intersactFound", "onRollback").doesNotContain("intersactNotFound");
        assertThat(sync.isRunning()).isTrue();
    }

    /** C5/C11: a stop from inside onBlock returns at once; isRunning is false when it returns; nothing follows. */
    @Test
    void aStopFromInsideOnBlockReturnsAtOnceAndNothingFollows() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(5);
        peer.select(c);
        java.util.concurrent.atomic.AtomicLong stopMillis = new java.util.concurrent.atomic.AtomicLong(-1);
        java.util.concurrent.atomic.AtomicBoolean runningAfterStop = new java.util.concurrent.atomic.AtomicBoolean(true);
        listener.onCall = call -> {
            if (call.equals("block " + c.get(2).hash())) {
                long began = System.nanoTime();
                sync.stop();
                stopMillis.set((System.nanoTime() - began) / 1_000_000);
                runningAfterStop.set(sync.isRunning());
            }
        };
        start(c.get(0));

        waitUntil(() -> stopMillis.get() >= 0, 20_000);
        Thread.sleep(1_000);

        assertThat(stopMillis.get()).isLessThan(2_000L);
        assertThat(runningAfterStop.get()).isFalse();
        List<String> calls = listener.withoutDisconnects();
        assertThat(calls.subList(calls.indexOf("block " + c.get(2).hash()) + 1, calls.size()))
                .noneMatch(x -> x.startsWith("block") || x.equals("rollforward") || x.equals("onRollback"));
    }

    /** C9: BlockFinder waits for the intersection even when no block follows it. */
    @Test
    void theIntersectionIsReportedWhenNoBlockFollows() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(3);
        peer.select(c);
        start(c.get(2)); //the tip: nothing follows

        waitUntil(() -> listener.calls.contains("intersactFound"), 20_000);
        Thread.sleep(500);

        assertThat(listener.withoutDisconnects()).noneMatch(x -> x.startsWith("block"));
    }

    @Test
    void aCallersOwnV16EntryIsKeptAndATableWithoutV15GetsNone() {
        com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable table =
                N2NVersionTableConstant.v4AndAbove(FakeRangePeer.MAGIC);
        assertThat(BlockSync.oneConnectionVersions(table).getVersionDataMap())
                .containsKey(N2NVersionTableConstant.PROTOCOL_V16);
        assertThat(table.getVersionDataMap()).doesNotContainKey(N2NVersionTableConstant.PROTOCOL_V16); //copied

        var own = new java.util.HashMap<>(table.getVersionDataMap());
        var v16 = new com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2NVersionData(FakeRangePeer.MAGIC,
                false);
        own.put(N2NVersionTableConstant.PROTOCOL_V16, v16);
        assertThat(BlockSync.oneConnectionVersions(
                new com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable(own))
                .getVersionDataMap().get(N2NVersionTableConstant.PROTOCOL_V16)).isSameAs(v16);

        var noV15 = new java.util.HashMap<>(table.getVersionDataMap());
        noV15.remove(N2NVersionTableConstant.PROTOCOL_V15);
        assertThat(BlockSync.oneConnectionVersions(
                new com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable(noV15))
                .getVersionDataMap()).doesNotContainKey(N2NVersionTableConstant.PROTOCOL_V16);
    }

    @Test
    void anUnavailableEndorserBlockIsSkippedWhenConfiguredAndTheSyncGoesOn() throws Exception {
        List<RangeTestBlock> c = certifyingChain(); //no LeiosFetch reply
        start(c.get(0), LeiosConfig.builder().skipUnavailableEndorserBlocks(true).build(), 1_500);

        waitUntil(() -> listener.calls.contains("block " + c.get(2).hash()), 20_000);

        List<String> calls = listener.withoutDisconnects();
        assertThat(calls).contains("unavailable DELIVERED_WITHOUT_EB_TXS");
        assertThat(calls.indexOf("unavailable DELIVERED_WITHOUT_EB_TXS"))
                .isLessThan(calls.indexOf("block " + c.get(1).hash()));
        assertThat(listener.blocks.get(0).getLeiosEndorserBlock()).isNull();
        assertThat(sync.isRunning()).isTrue();
    }

    @Test
    void anUnavailableEndorserBlockHaltsAndNothingMoreIsAskedFor() throws Exception {
        List<RangeTestBlock> c = certifyingChain(); //no LeiosFetch reply
        start(c.get(0), LeiosConfig.defaultConfig(), 1_500);

        waitUntil(() -> listener.calls.contains("unavailable SYNC_HALTED"), 20_000);
        long asked = peer.received(2, 0).size();
        Thread.sleep(700);

        assertThat(listener.withoutDisconnects()).noneMatch(call -> call.startsWith("block"));
        assertThat(peer.received(2, 0)).hasSize((int) asked);
        waitUntil(() -> !sync.isRunning(), 5_000);
    }

    @Test
    void aConnectionLostWhileTheBlockWaitsResumesAfterItAndDeliversItOnce() throws Exception {
        List<RangeTestBlock> c = certifyingChain();
        serveEndorserBlock();
        peer.closeOnLeiosFetch = connection -> connection == 1; //a peer that drops the first connection
        start(c.get(0));

        waitUntil(() -> listener.calls.contains("block " + c.get(2).hash()), 30_000);

        assertThat(listener.count("block " + c.get(1).hash())).isEqualTo(1);
        assertThat(listener.blocks.get(0).getTransactionBodies()).hasSize(236);
        //the new connection's ChainSync started only after the block was delivered: from it
        List<FakeRangePeer.Received> intersects = peer.received(2, 4).stream()
                .filter(r -> r.connection() == 2).toList();
        assertThat(intersects).isNotEmpty();
        assertThat(intersects.get(0).points()).containsExactly(c.get(1).point(), c.get(0).point()); //newest first
    }

    /** Seen on Musashi: the peer switched to a sibling while the certifying block waited across a reconnect. */
    @Test
    void aWaitingBlockOrphanedAcrossAReconnectIsRolledBackAndTheSiblingFollowed() throws Exception {
        List<RangeTestBlock> c = certifyingChain();
        serveEndorserBlock();
        RangeTestBlock a = c.get(0), b = c.get(1);
        RangeTestBlock sibling = RangeTestBlock.babbage(b.blockNo(), b.point().getSlot() + 1, a.hash(), 1_000, 1);
        peer.closeOnLeiosFetch = connection -> {
            if (connection != 1)
                return false;
            peer.select(List.of(a, sibling)); //b stays held: its EB is still served, as Musashi did
            return true;
        };
        start(a);

        waitUntil(() -> listener.calls.contains("block " + sibling.hash()), 30_000);

        List<String> calls = listener.withoutDisconnects();
        int delivered = calls.indexOf("block " + b.hash());
        int rolledBack = calls.lastIndexOf("onRollback");
        assertThat(delivered).isGreaterThan(-1);
        assertThat(rolledBack).isGreaterThan(delivered); //b is undone before its sibling arrives
        assertThat(calls.indexOf("block " + sibling.hash())).isGreaterThan(rolledBack);
        assertThat(listener.count("block " + b.hash())).isEqualTo(1);
        assertThat(calls).doesNotContain("intersactNotFound");
    }

    @Test
    void aPeerThatCannotDecodeV16StillSyncsOrdinaryBlocksAtV15() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(3);
        peer.select(c);
        peer.undecodableV16 = true;
        start(c.get(0));

        waitUntil(() -> listener.calls.contains("block " + c.get(2).hash()), 10_000);
        assertThat(listener.blocks).hasSize(2);
        assertThat(peer.connections.get()).isEqualTo(2);
        assertThat(peer.received(19, 1)).isEmpty();
    }

    @Test
    void aStopWhileTheBlockWaitsDeliversNothingMore() throws Exception {
        List<RangeTestBlock> c = certifyingChain(); //no LeiosFetch reply: the block waits
        start(c.get(0));
        waitUntil(() -> peer.received(19, 1).size() == 1, 20_000);

        sync.stop();
        int calls = listener.withoutDisconnects().size();
        Thread.sleep(700);

        assertThat(listener.withoutDisconnects()).hasSize(calls);
        assertThat(listener.withoutDisconnects()).noneMatch(call -> call.startsWith("block"));
        assertThat(sync.isRunning()).isFalse();
    }

    @Test
    void withTheFeatureOffBlockSyncUsesTodaysPath() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(4);
        peer.select(c);
        List<String> threads = new java.util.concurrent.CopyOnWriteArrayList<>();
        listener.onCall = call -> threads.add(Thread.currentThread().getName());
        start(c.get(0), LeiosConfig.builder().oneConnection(false).build(), CompleteBlockAssembler.BUDGET_MILLIS);

        waitUntil(() -> listener.calls.contains("block " + c.get(3).hash()), 20_000);

        assertThat(threads).noneMatch(name -> name.equals("yaci-blocksync-delivery"));
        assertThat(listener.withoutDisconnects()).isEqualTo(following(c.subList(1, 4)));
    }
}
