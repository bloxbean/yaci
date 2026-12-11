package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.EbAnnouncement;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.LeiosEndorserBlockRef;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static com.bloxbean.cardano.yaci.helper.EndorserBlockResolverTest.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link WaitingBlocks} on a real single-thread loop, its main connection scripted: which fetches start, which
 * outcome each block gets, and what is sent after an attempt is given up (ADR 0018 D2, D3, D5).
 */
class WaitingBlocksUnitTest {
    private final ScheduledExecutorService loopThread = Executors.newSingleThreadScheduledExecutor();
    private final WaitingBlocks.Loop loop = new WaitingBlocks.Loop() {
        @Override
        public boolean execute(Runnable task) {
            try {
                loopThread.execute(task);
                return true;
            } catch (RejectedExecutionException e) {
                return false;
            }
        }

        @Override
        public Runnable schedule(Runnable task, long millis) {
            java.util.function.LongPredicate held = heldTimers;
            if (held != null && held.test(millis)) { //held by the test: never runs; its cancellation is recorded
                java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
                heldTimerCancels.add(cancelled);
                return () -> cancelled.set(true);
            }
            ScheduledFuture<?> timer = loopThread.schedule(task, millis, TimeUnit.MILLISECONDS);
            return () -> timer.cancel(false);
        }
    };
    /** Timers of these delays are held: they never fire, and their cancellation is recorded. */
    private volatile java.util.function.LongPredicate heldTimers;
    private final List<java.util.concurrent.atomic.AtomicBoolean> heldTimerCancels = new CopyOnWriteArrayList<>();
    private final Calls listener = new Calls();
    private final Scripted main = new Scripted();
    private final AtomicInteger sideAttempts = new AtomicInteger();
    /** If set, the side connection's attempts run this instead of completing at once. */
    private volatile CompleteBlockAssembler.EndorserBlockSource sideSource;
    private EbAnnouncementCache cache;
    private DeliveryQueue queue;
    private WaitingBlocks waiting;

    @AfterEach
    void tearDown() {
        loopThread.shutdownNow();
    }

    /** Records what the application sees; blocks in its first block until {@link #release}. */
    private static final class Calls implements BlockChainDataListener {
        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile boolean blockFirst;
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public void onBlock(Era era, Block block, List<com.bloxbean.cardano.yaci.helper.model.Transaction> txs) {
            calls.add((block.getLeiosEndorserBlock() != null ? "complete " : "as received ")
                    + block.getHeader().getHeaderBody().getBlockNumber());
            if (blockFirst && calls.size() == 1) {
                try {
                    release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        final List<Integer> attempts = new CopyOnWriteArrayList<>();
        final List<String> reports = new CopyOnWriteArrayList<>();

        @Override
        public void onEndorserBlockUnavailable(EndorserBlockUnavailableEvent event) {
            calls.add(event.getOutcome().name());
            attempts.add(event.getAttempt());
            reports.add(event.getAttempt() + " " + event.getReason());
        }

        @Override
        public void onDisconnect() {
            calls.add("disconnect");
        }

        long count(String call) {
            return calls.stream().filter(call::equals).count();
        }
    }

    /** One fetch the start asked for: the test completes it. */
    private record Fetch(Block block, LeiosFetchEndorserBlocks.Credit ebCredit,
                         LeiosFetchEndorserBlocks.Credits txsCredits, boolean oneAtATime, BooleanSupplier mayWrite,
                         CompletableFuture<LeiosFetchEndorserBlocks.Resolved> result) {
        void succeed() {
            Block complete = block.toBuilder().leiosEndorserBlock(LeiosEndorserBlockRef.builder().ebHash("00")
                    .build()).build();
            result.complete(new LeiosFetchEndorserBlocks.Resolved(complete, List.of(), 100, 1, null));
        }
    }

    private static final class Scripted implements WaitingBlocks.MainConnection {
        volatile WaitingBlocks.Main state = WaitingBlocks.Main.READY;
        final List<Fetch> fetches = new CopyOnWriteArrayList<>();

        @Override
        public WaitingBlocks.Main state() {
            return state;
        }

        @Override
        public String noLeiosFetch() {
            return "N2N V14";
        }

        @Override
        public CompletableFuture<LeiosFetchEndorserBlocks.Resolved> fetch(
                Block certifying, EbAnnouncementCache.Announced parent, LeiosFetchEndorserBlocks.Credit ebCredit,
                LeiosFetchEndorserBlocks.Credits txsCredits, boolean oneAtATime, BooleanSupplier mayWrite) {
            Fetch fetch = new Fetch(certifying, ebCredit, txsCredits, oneAtATime, mayWrite, new CompletableFuture<>());
            fetches.add(fetch);
            return fetch.result();
        }
    }

    private void start(boolean skip, long budgetMillis, long pauseMillis, int prefetchPercent) {
        cache = new EbAnnouncementCache();
        queue = new DeliveryQueue(listener, 32L << 20, prefetchPercent);
        CompleteBlockAssembler.EndorserBlockSource side = (block, parent, deadline) -> {
            sideAttempts.incrementAndGet();
            CompleteBlockAssembler.EndorserBlockSource scripted = sideSource;
            if (scripted != null)
                return scripted.complete(block, parent, deadline);
            return block.toBuilder().leiosEndorserBlock(LeiosEndorserBlockRef.builder().ebHash("11").build())
                    .build();
        };
        CompleteBlockAssembler assembler = new CompleteBlockAssembler(queue, cache, side, skip, new AtomicBoolean(),
                halted -> {
                }, budgetMillis, pauseMillis, 0);
        waiting = new WaitingBlocks(queue, assembler, loop, main);
    }

    /** Certifying blocks 1..count, each parent's EB announced. */
    private List<Block> chain(int count) throws Exception {
        List<Block> blocks = new ArrayList<>();
        String parent = "00".repeat(32);
        for (int i = 1; i <= count; i++) {
            byte[] bytes = RangeTestBlock.babbage(i, i * 10L, parent, 1_000, 0).blockBytes();
            Block block = BlockSerializer.INSTANCE.deserialize(bytes);
            cache.put(parent, i * 10L - 5, EbAnnouncement.builder().hash("ab".repeat(32)).size(100).build());
            parent = block.getHeader().getHeaderBody().getBlockHash();
            blocks.add(block);
        }
        return blocks;
    }

    /** Reads the blocks in order; each, once read (which indexes its own announcement), announces its child's EB. */
    private void read(List<Block> blocks) throws Exception {
        onLoop(() -> blocks.forEach(b -> {
            waiting.read(Era.Babbage, b, List.of(), new byte[1_000]);
            var header = b.getHeader().getHeaderBody();
            cache.put(header.getBlockHash(), header.getSlot(),
                    EbAnnouncement.builder().hash("ab".repeat(32)).size(100).build());
        }));
    }

    private void onLoop(Runnable task) throws Exception {
        loopThread.submit(task).get(10, TimeUnit.SECONDS);
    }

    @Test
    void manyCertifyingBlocksBehindASlowListenerAllKeepBeingFetchedAhead() throws Exception {
        start(false, 45_000, 1_000, 50);
        listener.blockFirst = true;
        List<Block> blocks = chain(100);
        read(blocks);
        waitUntil(() -> main.fetches.size() == 100, 10_000); //the front's and 99 ahead: no count limit
        main.fetches.forEach(Fetch::succeed);
        waitUntil(() -> listener.calls.size() == 1, 10_000);
        listener.release.countDown();
        waitUntil(() -> listener.calls.size() == 100, 10_000);

        assertThat(listener.calls).allMatch(call -> call.startsWith("complete "));
        assertThat(listener.calls.get(99)).isEqualTo("complete 100");
    }

    @Test
    void aResultAfterTheDeadlineButBeforeItsTimerStillEndsInTheFrontsOutcome() throws Exception {
        start(true, 100, 1_000, 50);
        read(chain(1));
        waitUntil(() -> main.fetches.size() == 1, 10_000);
        loopThread.execute(() -> sleep(300)); //the loop is busy across the deadline
        main.fetches.get(0).succeed(); //its result is posted before the timer: it runs first, and loses

        waitUntil(() -> listener.calls.size() == 2, 10_000);
        assertThat(listener.calls).containsExactly("DELIVERED_WITHOUT_EB_TXS", "as received 1");
        assertThat(main.fetches.get(0).mayWrite().getAsBoolean()).as("given up: nothing more is sent").isFalse();
    }

    @Test
    void aConnectionWithoutLeiosFetchFailsEachAttemptOnceWithItsPauseAndNoRecursion() throws Exception {
        start(true, 600, 100, 50);
        main.state = WaitingBlocks.Main.NO_LEIOS_FETCH;
        read(chain(1));

        waitUntil(() -> listener.calls.contains("as received 1"), 10_000);
        assertThat(listener.count("RETRYING")).isBetween(3L, 7L);
        assertThat(listener.calls.get(listener.calls.size() - 2)).isEqualTo("DELIVERED_WITHOUT_EB_TXS");
        assertThat(main.fetches).isEmpty();
    }

    @Test
    void withNoPrefetchShareOnlyTheFrontIsFetched() throws Exception {
        start(false, 45_000, 1_000, 0);
        read(chain(5));
        waitUntil(() -> main.fetches.size() == 1, 10_000);
        Thread.sleep(200);

        assertThat(main.fetches).hasSize(1);
    }

    @Test
    void aFailedFetchAheadIsFetchedAgainInQueueOrder() throws Exception {
        start(false, 45_000, 1_000, 50);
        List<Block> blocks = chain(2);
        read(blocks);
        waitUntil(() -> main.fetches.size() == 2, 10_000);
        main.fetches.get(1).result().completeExceptionally(new IllegalStateException("an internal failure"));
        Thread.sleep(100);
        main.fetches.get(0).succeed(); //the front: its outcome starts fetching ahead again

        waitUntil(() -> main.fetches.size() == 3, 10_000);
        assertThat(main.fetches.get(2).block()).isSameAs(blocks.get(1));
        main.fetches.get(2).succeed();
        waitUntil(() -> listener.calls.size() == 2, 10_000);
        assertThat(listener.calls).containsExactly("complete 1", "complete 2");
        assertThat(listener.count("RETRYING")).as("internal: no callback").isZero();
    }

    @Test
    void retirementDropsTheBacklogAndStartsNothingMore() throws Exception {
        start(false, 45_000, 1_000, 50);
        List<Block> blocks = chain(3);
        read(blocks);
        waitUntil(() -> main.fetches.size() == 3, 10_000);

        onLoop(waiting::retire);

        assertThat(waiting.frontPending()).isFalse();
        assertThat(main.fetches).allMatch(fetch -> !fetch.mayWrite().getAsBoolean());
        read(chain(2));
        Thread.sleep(100);
        assertThat(main.fetches).hasSize(3);
    }

    @Test
    void d4cHandsTheFrontToTheSideConnectionSilently() throws Exception {
        start(false, 45_000, 1_000, 50);
        read(chain(1));
        waitUntil(() -> main.fetches.size() == 1, 10_000); //its attempt on the main connection

        onLoop(() -> waiting.sideConnectionOnly(true));
        main.fetches.get(0).result().completeExceptionally(new IllegalStateException("D4c closed the connection"));

        waitUntil(() -> listener.calls.size() == 1, 10_000);
        assertThat(listener.calls).containsExactly("complete 1"); //no RETRYING of Yaci's own making
        assertThat(sideAttempts.get()).isEqualTo(1);
    }

    @Test
    void transactionCreditIsGrantedInQueueOrder() throws Exception {
        start(false, 45_000, 1_000, 50);
        read(chain(3)); //1 at the front, 2 and 3 fetched ahead
        waitUntil(() -> main.fetches.size() == 3, 10_000);
        main.fetches.get(0).succeed(); //the front is done: 2 and 3 are the earliest attempts
        Fetch second = main.fetches.get(1);
        Fetch third = main.fetches.get(2);
        Thread.sleep(100);
        CompletableFuture<LeiosFetchEndorserBlocks.Credit>[] grants = new CompletableFuture[2];

        List<Integer> submitted = new CopyOnWriteArrayList<>();
        //each stage attaches its submission right after asking, as LeiosFetchEndorserBlocks does (on the loop)
        onLoop(() -> grants[1] = third.txsCredits().reserve(1_000, 1)
                .thenApplyAsync(credit -> submitted.add(3) ? credit : credit, loopThread)); //3's EB checked first
        Thread.sleep(100);
        assertThat(submitted).as("2 has yet to ask: 3 waits for its turn").isEmpty();
        onLoop(() -> grants[0] = second.txsCredits().reserve(1_000, 1)
                .thenApplyAsync(credit -> submitted.add(2) ? credit : credit, loopThread));

        waitUntil(() -> submitted.size() == 2, 10_000);
        assertThat(submitted).as("the requests go out in queue order (C24)").containsExactly(2, 3);
    }

    // ---- round 2: one state per block, the fixed partition, the policy giving up, cancellation ----

    @Test
    void atAZeroShareACertifyingBlockLeavesNoWaitAndTheNextWindowIsAdmitted() throws Exception {
        start(false, 45_000, 1_000, 0);
        read(chain(2));
        waitUntil(() -> main.fetches.size() == 1, 10_000);
        main.fetches.get(0).succeed();
        waitUntil(() -> main.fetches.size() == 2, 10_000);
        main.fetches.get(1).succeed();
        waitUntil(() -> listener.calls.size() == 2, 10_000);

        assertThat(queue.reserve(1_000, new Object(), () -> {
        })).as("no stale EB wait holds windows back (F14, C18)").isEqualTo(DeliveryQueue.Grant.GRANTED);
    }

    @Test
    void anEndorserBlockLargerThanThePrefetchPartIsFetchedWhenItReachesTheFront() throws Exception {
        start(false, 45_000, 1_000, 1); //a part of 335 kB: a 600 kB EB never fits ahead
        List<Block> blocks = new ArrayList<>();
        String parent = "00".repeat(32);
        for (int i = 1; i <= 2; i++) {
            Block block = BlockSerializer.INSTANCE.deserialize(RangeTestBlock.babbage(i, i * 10L, parent, 1_000, 0)
                    .blockBytes());
            cache.put(parent, i * 10L - 5, EbAnnouncement.builder().hash("ab".repeat(32)).size(600_000).build());
            parent = block.getHeader().getHeaderBody().getBlockHash();
            blocks.add(block);
        }
        onLoop(() -> blocks.forEach(b -> {
            waiting.read(Era.Babbage, b, List.of(), new byte[1_000]);
            var header = b.getHeader().getHeaderBody(); //once read, it announces its child's EB
            cache.put(header.getBlockHash(), header.getSlot(),
                    EbAnnouncement.builder().hash("ab".repeat(32)).size(600_000).build());
        }));
        waitUntil(() -> main.fetches.size() == 1, 10_000);
        Thread.sleep(200);
        assertThat(main.fetches).as("the second is not fetched ahead").hasSize(1);
        main.fetches.get(0).succeed();
        waitUntil(() -> main.fetches.size() == 2, 10_000); //at the front now
        main.fetches.get(1).succeed();
        waitUntil(() -> listener.calls.size() == 2, 10_000);

        assertThat(listener.calls).containsExactly("complete 1", "complete 2");
        assertThat(queue.reserve(1_000, new Object(), () -> {
        })).as("and no wait was left").isEqualTo(DeliveryQueue.Grant.GRANTED);
    }

    @Test
    void aHaltedStartDeliversNothingAfterSyncHaltedNotEvenAClose() throws Exception {
        start(false, 200, 1_000, 50);
        read(chain(1));
        waitUntil(() -> listener.calls.contains("SYNC_HALTED"), 10_000);
        queue.disconnect(true, false); //the halt's retirement closes the connection
        Thread.sleep(300);

        assertThat(listener.calls).as("raw calls (F16, C25)").containsExactly("SYNC_HALTED");
    }

    @Test
    void afterThePolicyGaveUpEveryWaitingBlockExpiresInOrderThenTheStartEnds() throws Exception {
        start(true, 45_000, 1_000, 50);
        listener.blockFirst = true;
        queue.block(Era.Babbage, chain(1).get(0), List.of(), new byte[10]); //an ordinary block, held by the listener
        List<Block> blocks = chain(2);
        read(blocks);
        waitUntil(() -> listener.calls.size() == 1, 10_000);
        main.state = WaitingBlocks.Main.NO_CONNECTION;
        AtomicInteger ended = new AtomicInteger();

        onLoop(() -> waiting.policyGaveUp(ended::incrementAndGet));
        main.fetches.forEach(Fetch::succeed); //late results ahead: they only release credit (Codex F36)
        Thread.sleep(200);
        assertThat(ended.get()).as("both waiting blocks are still ahead of the listener (F19, C19)").isZero();
        listener.release.countDown();

        waitUntil(() -> ended.get() == 1, 10_000);
        waitUntil(() -> listener.calls.size() == 5, 10_000);
        assertThat(listener.calls).containsExactly("as received 1", "DELIVERED_WITHOUT_EB_TXS", "as received 1",
                "DELIVERED_WITHOUT_EB_TXS", "as received 2");
        Thread.sleep(100);
        assertThat(ended.get()).as("once").isEqualTo(1);
    }

    @Test
    void aRetryPendingAtTheD4cHandOffIsCancelledAndOneSideAttemptRuns() throws Exception {
        start(false, 45_000, 300, 50);
        CountDownLatch release = new CountDownLatch(1);
        sideSource = (block, parent, deadline) -> {
            release.await(10, TimeUnit.SECONDS);
            return block.toBuilder().leiosEndorserBlock(LeiosEndorserBlockRef.builder().ebHash("11").build())
                    .build();
        };
        read(chain(1));
        waitUntil(() -> main.fetches.size() == 1, 10_000); //begun ahead: its failure is internal, no callback
        main.fetches.get(0).result().completeExceptionally(new IllegalStateException("the connection closed"));
        waitUntil(() -> main.fetches.size() == 2, 10_000); //the front's own first attempt
        main.fetches.get(1).result().completeExceptionally(new IllegalStateException("the connection closed"));
        waitUntil(() -> listener.calls.contains("RETRYING"), 10_000); //its pause has begun

        onLoop(() -> waiting.sideConnectionOnly(true));
        Thread.sleep(600); //past the pause: a retry left behind would start a second side attempt
        release.countDown();

        waitUntil(() -> listener.calls.contains("complete 1"), 10_000);
        assertThat(sideAttempts.get()).as("C21").isEqualTo(1);
        assertThat(listener.attempts).as("one report for attempt 1").containsExactly(1);
        assertThat(main.fetches).hasSize(2);
    }

    @Test
    void theDeadlineAndAttemptsOfTwoWaitingBlocksSurviveAReconnect() throws Exception {
        start(true, 1_500, 100, 50);
        List<Block> blocks = chain(2);
        long began = System.nanoTime();
        read(blocks);
        waitUntil(() -> main.fetches.size() == 2, 10_000); //both fetched ahead
        main.state = WaitingBlocks.Main.NO_CONNECTION; //both fail with the connection: internal, no callback
        main.fetches.get(0).result().completeExceptionally(new IllegalStateException("the connection closed"));
        main.fetches.get(1).result().completeExceptionally(new IllegalStateException("the connection closed"));
        Thread.sleep(200);
        assertThat(main.fetches).as("no connection: the front waits for one").hasSize(2);

        main.state = WaitingBlocks.Main.READY;
        onLoop(waiting::connected);
        waitUntil(() -> fetchesOf(blocks.get(0)).size() == 2, 10_000); //the front's first attempt, reconnected
        fetchesOf(blocks.get(0)).get(1).result().completeExceptionally(new IllegalStateException("closed again"));
        waitUntil(() -> fetchesOf(blocks.get(0)).size() == 3, 10_000); //after RETRYING and the pause
        assertThat(fetchesOf(blocks.get(0)).get(2).oneAtATime()).as("isolated from its second attempt (D3)")
                .isTrue();
        assertThat(fetchesOf(blocks.get(1))).as("nothing else is written while the front is isolated")
                .allMatch(fetch -> !fetch.mayWrite().getAsBoolean());

        waitUntil(() -> listener.calls.contains("as received 1"), 10_000);
        long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
        assertThat(tookMillis).as("its deadline, from when it first reached the front").isBetween(1_400L, 3_000L);
        List<Fetch> second = fetchesOf(blocks.get(1));
        second.get(second.size() - 1).succeed();
        waitUntil(() -> listener.calls.contains("complete 2"), 10_000);
        assertThat(listener.calls).containsExactly("RETRYING", "DELIVERED_WITHOUT_EB_TXS", "as received 1",
                "complete 2");
    }

    private List<Fetch> fetchesOf(Block block) {
        return main.fetches.stream().filter(fetch -> fetch.block() == block).toList();
    }

    @Test
    void aPendingRetryHandedToD4cIsTheNextNumberedAttempt() throws Exception {
        start(false, 45_000, 5_000, 50);
        heldTimers = millis -> millis == 5_000; //the retry stays pending until the hand-off cancels it (Codex F69)
        sideSource = (block, parent, deadline) -> {
            throw new IllegalStateException("the side connection failed too");
        };
        listener.blockFirst = true;
        queue.block(Era.Babbage, chain(2).get(1), List.of(), new byte[10]); //held until the fetch ahead started
        read(chain(1));
        waitUntil(() -> main.fetches.size() == 1, 10_000); //ahead: the predecessor is still in its callback
        waitUntil(() -> listener.calls.size() == 1, 10_000);
        listener.release.countDown();
        main.fetches.get(0).result().completeExceptionally(new IllegalStateException("closed")); //internal
        waitUntil(() -> main.fetches.size() == 2, 10_000);
        main.fetches.get(1).result().completeExceptionally(new IllegalStateException("closed")); //attempt 1
        waitUntil(() -> listener.calls.contains("RETRYING"), 10_000);

        assertThat(heldTimerCancels).hasSize(1);
        java.util.concurrent.atomic.AtomicBoolean retry = heldTimerCancels.get(0); //the main retry's own timer
        onLoop(() -> waiting.sideConnectionOnly(true)); //during the pause
        assertThat(main.fetches).as("Codex F63: the ahead fetch and front attempt 1, no retry yet").hasSize(2);
        assertThat(retry.get()).as("Codex F74: that retry was cancelled by the hand-off").isTrue();
        waitUntil(() -> listener.reports.stream().anyMatch(r -> r.contains("side connection failed")), 10_000);

        assertThat(listener.reports.get(0)).isEqualTo("1 closed");
        assertThat(listener.reports.stream().filter(r -> r.contains("side connection failed")).findFirst())
                .as("Codex F43/F58: the side attempt is attempt 2").hasValue("2 the side connection failed too");
    }

    @Test
    void aBlockAlreadyDueWhenItsFrontNotificationArrivesExpiresWithoutANewRequest() throws Exception {
        start(true, 100, 1_000, 50);
        listener.blockFirst = true;
        queue.block(Era.Babbage, chain(2).get(1), List.of(), new byte[10]); //an ordinary block, held by the listener
        List<Block> blocks = chain(1);
        read(blocks);
        waitUntil(() -> main.fetches.size() == 1, 10_000); //fetched ahead
        waitUntil(() -> listener.calls.size() == 1, 10_000);
        loopThread.execute(() -> sleep(400)); //the loop is busy across the front's deadline
        main.fetches.get(0).succeed(); //its result is posted first: it will lose to the deadline
        Thread.sleep(20);
        listener.release.countDown(); //the block reaches the front (its 100 ms start); the notification queues behind

        waitUntil(() -> listener.calls.size() == 3, 10_000);
        Thread.sleep(200);
        assertThat(main.fetches).as("no EB request after the deadline (Codex F48)").hasSize(1);
        assertThat(listener.calls).containsExactly("as received 2", "DELIVERED_WITHOUT_EB_TXS", "as received 1");
    }

    @Test
    void aSideAttemptAfterCancellationOpensNothingEvenWhileTheLoopIsBusy() throws Exception {
        start(false, 45_000, 1_000, 50);
        Block orphan = chain(1).get(0);
        start(false, 45_000, 1_000, 50); //a fresh cache: its parent was never read, the side connection completes it
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        AtomicInteger opened = new AtomicInteger();
        sideSource = (block, parent, deadline) -> {
            entered.countDown();
            proceed.await(10, TimeUnit.SECONDS);
            deadline.checkLive("before opening a side connection"); //as EndorserBlockResolver does
            opened.incrementAndGet();
            return block;
        };
        onLoop(() -> waiting.read(Era.Babbage, orphan, List.of(), new byte[1_000]));
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        loopThread.execute(() -> sleep(500)); //the loop is busy: retire() could not run there yet

        waiting.cancel(); //stop()'s synchronous step (S4, C23)
        proceed.countDown();
        Thread.sleep(200);

        assertThat(opened.get()).isZero();
    }

    @Test
    void aDialAdmittedBeforeACancellationIsDoneBeforeItAndNoneStartsAfter() throws Exception {
        start(false, 45_000, 1_000, 50);
        Block orphan = chain(1).get(0);
        start(false, 45_000, 1_000, 50); //a fresh cache: the side connection completes it
        CountDownLatch inDial = new CountDownLatch(1);
        CountDownLatch finishDial = new CountDownLatch(1);
        List<String> events = new CopyOnWriteArrayList<>();
        CountDownLatch cancelledLatch = new CountDownLatch(1);
        sideSource = (block, parent, deadline) -> {
            deadline.admitDial("test", () -> { //between the check and the start, as the resolver does
                inDial.countDown();
                try {
                    finishDial.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                events.add("dial started");
            });
            cancelledLatch.await(10, TimeUnit.SECONDS); //only after the cancellation completed (Codex F56)
            deadline.admitDial("test", () -> events.add("second dial started"));
            return block;
        };
        onLoop(() -> waiting.read(Era.Babbage, orphan, List.of(), new byte[1_000]));
        assertThat(inDial.await(10, TimeUnit.SECONDS)).isTrue();

        Thread canceller = new Thread(() -> {
            waiting.cancel(); //stop(): waits for the admitted dial, which a close after it then finds
            events.add("cancelled");
            cancelledLatch.countDown();
        });
        canceller.start();
        Thread.sleep(200);
        assertThat(events).as("the cancellation waits for the dial in admission").isEmpty();
        finishDial.countDown();
        canceller.join(5_000);
        Thread.sleep(200);

        assertThat(events).as("F23/F37: no dial after the cancellation").containsExactly("dial started", "cancelled");
    }

    @Test
    void aSideAttemptGivenUpAtItsDeadlineDialsNothing() throws Exception {
        start(true, 200, 1_000, 50);
        Block orphan = chain(1).get(0);
        start(true, 200, 1_000, 50);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger dialed = new AtomicInteger();
        sideSource = (block, parent, deadline) -> {
            release.await(10, TimeUnit.SECONDS);
            deadline.admitDial("test", dialed::incrementAndGet);
            return block;
        };
        onLoop(() -> waiting.read(Era.Babbage, orphan, List.of(), new byte[1_000]));
        waitUntil(() -> listener.calls.contains("as received 1"), 10_000); //skipped at its deadline
        release.countDown();
        Thread.sleep(200);

        assertThat(dialed.get()).isZero();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
