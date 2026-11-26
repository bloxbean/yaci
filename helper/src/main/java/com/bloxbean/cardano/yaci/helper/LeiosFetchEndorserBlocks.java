package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.EbAnnouncement;
import com.bloxbean.cardano.yaci.core.model.LeiosEndorserBlockRef;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.helper.listener.TransactionListBuilder;
import com.bloxbean.cardano.yaci.helper.model.Transaction;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * One attempt to get a certifying block's endorser block over LeiosFetch on the start's main connection (ADR 0018
 * D3): the EB request, then all its transaction batches at once (one at a time under front isolation). Replies come
 * on the start's loop; checking (Blake2b) and mapping ({@code withEndorserBlockTxs}, {@code TransactionListBuilder})
 * run on a small CPU pool, and the result is posted back to the loop (D1). Nothing here waits.
 * <p>
 * Credit (D5, staged): the EB request holds its announced size (at most {@link #MAX_EB_REQUEST_BYTES}) until the EB is
 * checked; the transaction requests hold the EB's referenced bytes until the caller has moved the result into the
 * block's queue entry. A written request a caller gave up keeps its credit until its reply is drained or its
 * connection closes ({@link Credit}).
 */
final class LeiosFetchEndorserBlocks {
    /** The most an EB request is charged: the {@code MsgLeiosBlock} limit. */
    static final long MAX_EB_REQUEST_BYTES = 660_000;
    /** The most transaction bytes one request asks for, as the side connection does. */
    static final long MAX_TXS_REQUEST_BYTES = EndorserBlockResolver.MAX_TXS_REQUEST_BYTES;

    private static final ExecutorService CPU = Executors.newFixedThreadPool(
            Math.max(2, Runtime.getRuntime().availableProcessors() / 2), task -> {
                Thread thread = new Thread(task, "yaci-eb-check");
                thread.setDaemon(true);
                return thread;
            });

    /** A complete block, its transactions, the EB transaction bytes received, and the credit they hold. */
    record Resolved(Block block, List<Transaction> transactions, long transactionBytes, Credit credit) {
    }

    /** Reserves the credit for a stage's requests; completes when granted, exceptionally if the start closed. */
    interface Credits {
        CompletableFuture<Credit> reserve(long bytes, int requests);
    }

    private LeiosFetchEndorserBlocks() {
    }

    /** The credit an attempt's EB request holds: its announced size, capped. */
    static long requestBytes(EbAnnouncement announcement) {
        return Math.min(Math.max(1, announcement.getSize()), MAX_EB_REQUEST_BYTES);
    }

    /**
     * Fetches {@code certifying}'s EB, announced by its parent, and its transactions.
     *
     * @param ebCredit   the credit already reserved for the EB request
     * @param oneAtATime front isolation (D3): the transaction batches are requested one after another
     * @param loop       the start's loop: every stage after a reply continues there
     */
    static CompletableFuture<Resolved> fetch(PipelinedLeiosFetchAgent agent, Block certifying,
                                             EbAnnouncementCache.Announced parent, Credit ebCredit, Credits txsCredits,
                                             boolean oneAtATime, Executor loop) {
        EbAnnouncement announcement = parent.announcement();
        LeiosPoint point = new LeiosPoint(parent.slot(), HexUtil.decodeHexString(announcement.getHash()));
        LeiosEndorserBlockRef ref = LeiosEndorserBlockRef.builder()
                .ebHash(announcement.getHash())
                .ebSlot(parent.slot())
                .ebSize(announcement.getSize())
                .build();
        ebCredit.requests(1);
        CompletableFuture<List<RawEbReferences.Entry>> checked = agent
                .fetchBlock(point, announcement.getSize(), bytes -> ebCredit.settled())
                .thenApplyAsync(raw -> check(raw, announcement), CPU)
                .whenComplete((entries, failure) -> ebCredit.used()); //the references are not kept
        return checked.thenComposeAsync(entries -> {
            if (entries.isEmpty()) //an empty EB: the block is delivered with no EB transactions
                return CompletableFuture.supplyAsync(() -> map(certifying, ref, List.of(), null), CPU);
            long referenced = entries.stream().mapToLong(RawEbReferences.Entry::size).sum();
            List<int[]> batches = EndorserBlockResolver.batches(entries, MAX_TXS_REQUEST_BYTES);
            return txsCredits.reserve(referenced, batches.size()).thenComposeAsync(credit ->
                    transactions(agent, point, entries, batches, credit, oneAtATime, loop)
                            .thenApplyAsync(txs -> map(certifying, ref, txs, credit), CPU)
                            .whenComplete((resolved, failure) -> {
                                if (failure != null)
                                    credit.used(); //dropped: released once its requests settle
                            }), loop);
        }, loop);
    }

    /** The transactions of every batch, checked against their entries, in EB order. */
    private static CompletableFuture<List<byte[]>> transactions(PipelinedLeiosFetchAgent agent, LeiosPoint point,
                                                                List<RawEbReferences.Entry> entries,
                                                                List<int[]> batches, Credit credit,
                                                                boolean oneAtATime, Executor loop) {
        List<PipelinedLeiosFetchAgent.TxsBatch> requests = new ArrayList<>(batches.size());
        for (int[] batch : batches) {
            long bytes = entries.subList(batch[0], batch[1]).stream().mapToLong(RawEbReferences.Entry::size).sum();
            requests.add(new PipelinedLeiosFetchAgent.TxsBatch(EndorserBlockResolver.range(batch[0], batch[1]),
                    bytes));
        }
        List<CompletableFuture<List<byte[]>>> checked = new ArrayList<>(batches.size());
        if (oneAtATime) {
            CompletableFuture<?> previous = CompletableFuture.completedFuture(null);
            for (int i = 0; i < batches.size(); i++) {
                int index = i;
                CompletableFuture<List<byte[]>> next = previous.thenComposeAsync(done -> agent.fetchBlockTxs(point,
                                List.of(requests.get(index)), bytes -> credit.settled()).get(0), loop)
                        .thenApplyAsync(raw -> checkBatch(raw, entries, batches.get(index)), CPU);
                checked.add(next);
                previous = next;
            }
        } else {
            List<CompletableFuture<LeiosRawCbor>> replies = agent.fetchBlockTxs(point, requests,
                    bytes -> credit.settled());
            for (int i = 0; i < batches.size(); i++) {
                int[] batch = batches.get(i);
                checked.add(replies.get(i).thenApplyAsync(raw -> checkBatch(raw, entries, batch), CPU));
            }
        }
        return CompletableFuture.allOf(checked.toArray(CompletableFuture[]::new)).thenApply(done -> {
            List<byte[]> all = new ArrayList<>(entries.size());
            checked.forEach(batch -> all.addAll(batch.join()));
            return all;
        });
    }

    private static List<RawEbReferences.Entry> check(LeiosRawCbor raw, EbAnnouncement announcement) {
        try {
            return EndorserBlockResolver.checkEndorserBlock(raw.getCbor(), announcement, noDeadline());
        } catch (Exception e) {
            throw new CompletionException(e);
        }
    }

    private static List<byte[]> checkBatch(LeiosRawCbor raw, List<RawEbReferences.Entry> entries, int[] batch) {
        return EndorserBlockResolver.checkTransactions(new MsgLeiosBlockTxs(raw).getTransactions(),
                entries.subList(batch[0], batch[1]), batch[0]);
    }

    private static Resolved map(Block certifying, LeiosEndorserBlockRef ref, List<byte[]> txs, Credit credit) {
        Block complete = BlockSerializer.withEndorserBlockTxs(certifying, ref, txs);
        long bytes = 0;
        for (byte[] tx : txs)
            bytes += tx.length;
        return new Resolved(complete, TransactionListBuilder.build(complete), bytes, credit);
    }

    /** The checks' own deadline: none (the front's budget is the queue's commit rule). */
    private static AttemptDeadline noDeadline() {
        return new AttemptDeadline(System.nanoTime() + TimeUnit.DAYS.toNanos(1), new CompletableFuture<>());
    }

    /**
     * The credit of one stage's requests (D5): released once every request has settled on its connection (answered,
     * drained, its connection closed, or never written) and the data was moved on or dropped. So a request a caller
     * gave up keeps its credit until its reply is drained.
     */
    static final class Credit {
        private final DeliveryQueue queue;
        private final long bytes;
        private final boolean prefetch;
        private int unsettled;
        private boolean used;
        private boolean released;

        Credit(DeliveryQueue queue, long bytes, boolean prefetch) {
            this.queue = queue;
            this.bytes = bytes;
            this.prefetch = prefetch;
        }

        /** {@code count} requests will hold this credit. */
        synchronized void requests(int count) {
            unsettled += count;
        }

        /** One request settled on its connection. */
        void settled() {
            synchronized (this) {
                unsettled--;
            }
            releaseIfDone();
        }

        /** The data was moved into its block's entry, or dropped. */
        void used() {
            synchronized (this) {
                used = true;
            }
            releaseIfDone();
        }

        private void releaseIfDone() {
            synchronized (this) {
                if (released || !used || unsettled > 0)
                    return;
                released = true;
            }
            queue.release(bytes, prefetch);
        }
    }
}
