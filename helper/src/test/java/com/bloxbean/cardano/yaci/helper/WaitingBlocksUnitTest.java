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
            ScheduledFuture<?> timer = loopThread.schedule(task, millis, TimeUnit.MILLISECONDS);
            return () -> timer.cancel(false);
        }
    };
    private final Calls listener = new Calls();
    private final Scripted main = new Scripted();
    private final AtomicInteger sideAttempts = new AtomicInteger();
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

        @Override
        public void onEndorserBlockUnavailable(EndorserBlockUnavailableEvent event) {
            calls.add(event.getOutcome().name());
        }

        long count(String call) {
            return calls.stream().filter(call::equals).count();
        }
    }

    /** One fetch the start asked for: the test completes it. */
    private record Fetch(Block block, LeiosFetchEndorserBlocks.Credit ebCredit,
                         LeiosFetchEndorserBlocks.Credits txsCredits, BooleanSupplier mayWrite,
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
            Fetch fetch = new Fetch(certifying, ebCredit, txsCredits, mayWrite, new CompletableFuture<>());
            fetches.add(fetch);
            return fetch.result();
        }
    }

    private void start(boolean skip, long budgetMillis, long pauseMillis, int prefetchPercent) {
        cache = new EbAnnouncementCache();
        queue = new DeliveryQueue(listener, 32L << 20, prefetchPercent, 3_000);
        CompleteBlockAssembler.EndorserBlockSource side = (block, parent, deadline) -> {
            sideAttempts.incrementAndGet();
            return block.toBuilder().leiosEndorserBlock(LeiosEndorserBlockRef.builder().ebHash("11").build())
                    .build();
        };
        CompleteBlockAssembler assembler = new CompleteBlockAssembler(queue, cache, side, skip, new AtomicBoolean(),
                halted -> {
                }, budgetMillis, pauseMillis, 0);
        waiting = new WaitingBlocks(queue, assembler, loop, main, () -> false, 3_000);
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

        onLoop(() -> grants[1] = third.txsCredits().reserve(1_000, 1)); //3's EB checked first
        assertThat(grants[1]).as("2 has yet to ask: 3 waits for its turn").isNotDone();
        onLoop(() -> grants[0] = second.txsCredits().reserve(1_000, 1));

        assertThat(grants[0]).isDone();
        assertThat(grants[1]).isDone();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
