package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.EbAnnouncement;
import com.bloxbean.cardano.yaci.core.model.LeiosEndorserBlockRef;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.helper.listener.TransactionListBuilder;
import com.bloxbean.cardano.yaci.helper.model.Transaction;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * One attempt to get a certifying block's endorser block over LeiosFetch on the start's main connection (ADR 0018
 * D3): the EB request, then all its transaction batches at once (one at a time under front isolation). Replies come
 * on the start's loop; checking (Blake2b) and mapping ({@code withEndorserBlockTxs}, {@code TransactionListBuilder})
 * run on a small CPU pool, and the result is posted back to the loop (D1). Nothing here waits.
 * <p>
 * Credit (D5, staged): the EB request holds its announced size (at most {@link #MAX_EB_REQUEST_BYTES}) while its
 * references are kept, to the attempt's end; the transaction requests hold the EB's referenced bytes plus K per
 * transaction until the caller has moved the result into the block's queue entry. A written request a caller gave
 * up keeps its credit until its reply is drained or its connection closes ({@link Credit}).
 * <p>
 * {@code mayWrite} is asked before each request is submitted, and again by the connection right before it is written
 * (S5): a request of an attempt given up (its block skipped, the start stopped, or another block isolated at the
 * front) is never written; it is settled unwritten, and its credit released once.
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

    /** A complete block, its transactions, the EB transactions' bytes and count received, and their credit. */
    record Resolved(Block block, List<Transaction> transactions, long transactionBytes, int transactionCount,
                    Credit credit, LeiosRawCbor references, List<byte[]> rawTransactions) {
        Resolved(Block block, List<Transaction> transactions, long transactionBytes, int transactionCount, Credit credit) {
            this(block, transactions, transactionBytes, transactionCount, credit, null, null);
        }
    }

    /** Reserves the credit for a stage's requests; completes when granted, exceptionally if the start closed. */
    interface Credits {
        /** @param transactions the EB's transaction count: K heap bytes each are reserved with {@code bytes} */
        CompletableFuture<Credit> reserve(long bytes, int transactions);
    }

    private LeiosFetchEndorserBlocks() {
    }

    /** The low-level agent knows the prototype V15 encoding. Sync against cardano-node requires V16. */
    static String versionProblem(AcceptVersion accepted) {
        String problem = PipelinedLeiosFetchAgent.versionProblem(accepted);
        if (problem != null)
            return problem;
        return accepted.getVersionNumber() == N2NVersionTableConstant.PROTOCOL_V16 ? null
                : "Certified block requires V16 LeiosFetch, negotiated V" + accepted.getVersionNumber();
    }

    static final class UnsupportedVersion extends IllegalStateException {
        UnsupportedVersion(String reason) {
            super(reason);
        }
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
     * @param mayWrite   asked before each request is submitted and before it is written (also on the connection's
     *                   thread): false, and the request is not written
     * @param loop       the start's loop: every stage after a reply continues there
     */
    static CompletableFuture<Resolved> fetch(PipelinedLeiosFetchAgent agent, Block certifying,
                                             EbAnnouncementCache.Announced parent, Credit ebCredit, Credits txsCredits,
                                             boolean oneAtATime, BooleanSupplier mayWrite, Executor loop) {
        return fetch(agent, certifying, parent, ebCredit, txsCredits, oneAtATime, mayWrite, loop, false);
    }

    static CompletableFuture<Resolved> fetch(PipelinedLeiosFetchAgent agent, Block certifying,
                                             EbAnnouncementCache.Announced parent, Credit ebCredit, Credits txsCredits,
                                             boolean oneAtATime, BooleanSupplier mayWrite, Executor loop, boolean retainBytes) {
        EbAnnouncement announcement = parent.announcement();
        LeiosPoint point = new LeiosPoint(parent.slot(), HexUtil.decodeHexString(announcement.getHash()));
        LeiosEndorserBlockRef ref = LeiosEndorserBlockRef.builder()
                .ebHash(announcement.getHash())
                .ebSlot(parent.slot())
                .ebSize(announcement.getSize())
                .build();
        CompletableFuture<Resolved> result;
        try {
            result = submit(mayWrite, ebCredit, () -> agent.fetchBlock(point, announcement.getSize(),
                    bytes -> ebCredit.settled(), mayWrite))
                    .thenApplyAsync(raw -> new Checked(check(raw, announcement), retainBytes ? raw : null), CPU)
                    .thenComposeAsync(checked -> transactions(agent, certifying, ref, point, checked.entries(), txsCredits,
                            oneAtATime, mayWrite, loop, checked.references()), loop);
        } catch (Throwable e) { //thrown before any stage was attached
            result = CompletableFuture.failedFuture(e);
        }
        return result.whenComplete((resolved, failure) -> ebCredit.used()); //the references go with the attempt
    }

    private record Checked(List<RawEbReferences.Entry> entries, LeiosRawCbor references) {}

    /** The EB's transactions, checked, then the block mapped: an empty EB requests nothing. */
    private static CompletableFuture<Resolved> transactions(PipelinedLeiosFetchAgent agent, Block certifying,
                                                            LeiosEndorserBlockRef ref, LeiosPoint point,
                                                            List<RawEbReferences.Entry> entries, Credits txsCredits,
                                                            boolean oneAtATime, BooleanSupplier mayWrite,
                                                            Executor loop, LeiosRawCbor references) {
        if (entries.isEmpty())
            return CompletableFuture.supplyAsync(() -> map(certifying, ref, List.of(), null, references), CPU);
        long referenced = 0;
        for (var entry : entries) {
            if (entry.size() <= 0) throw new IllegalArgumentException("Invalid endorsed transaction size");
            referenced = Math.addExact(referenced, entry.size());
        }
        List<int[]> batches = EndorserBlockResolver.batches(entries, MAX_TXS_REQUEST_BYTES);
        return txsCredits.reserve(referenced, entries.size()).thenComposeAsync(credit -> {
            CompletableFuture<Resolved> mapped;
            try {
                mapped = batches(agent, point, entries, batches, credit, oneAtATime, mayWrite, loop)
                        .thenApplyAsync(txs -> map(certifying, ref, txs, credit, references), CPU);
            } catch (Throwable e) { //the credit is dropped below, also for an Error
                mapped = CompletableFuture.failedFuture(e);
            }
            return mapped.whenComplete((resolved, failure) -> {
                if (failure != null)
                    credit.used(); //dropped: released once its submitted requests settle
            });
        }, loop);
    }

    /**
     * One request: submitted only if {@code wanted} still says so, and counted on its credit once the agent accepted
     * it (a request the agent refused by throwing holds nothing).
     */
    private static <T> CompletableFuture<T> submit(BooleanSupplier wanted, Credit credit,
                                                   java.util.function.Supplier<CompletableFuture<T>> request) {
        if (!wanted.getAsBoolean())
            return CompletableFuture.failedFuture(new CancellationException("The attempt was given up"));
        credit.requests(1);
        boolean accepted = false;
        try {
            CompletableFuture<T> reply = request.get();
            accepted = true;
            return reply;
        } finally {
            if (!accepted)
                credit.settled(); //not accepted (any throwable): it holds nothing
        }
    }

    /** The transactions of every batch, checked against their entries, in EB order. */
    private static CompletableFuture<List<byte[]>> batches(PipelinedLeiosFetchAgent agent, LeiosPoint point,
                                                           List<RawEbReferences.Entry> entries, List<int[]> batches,
                                                           Credit credit, boolean oneAtATime, BooleanSupplier mayWrite,
                                                           Executor loop) {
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
                CompletableFuture<List<byte[]>> next = previous.thenComposeAsync(done -> submit(mayWrite, credit,
                                () -> agent.fetchBlockTxs(point, List.of(requests.get(index)),
                                        bytes -> credit.settled(), mayWrite).get(0)), loop)
                        .thenApplyAsync(raw -> checkBatch(raw, entries, batches.get(index)), CPU);
                checked.add(next);
                previous = next;
            }
        } else {
            if (!mayWrite.getAsBoolean())
                return CompletableFuture.failedFuture(new CancellationException("The attempt was given up"));
            credit.requests(requests.size());
            List<CompletableFuture<LeiosRawCbor>> replies = null;
            //acceptance is counted per call: the stock agent validates the whole list, then submits it together, so
            //it accepts all or none (a partial acceptance would need per-request accounting, Codex F49)
            try {
                replies = agent.fetchBlockTxs(point, requests, bytes -> credit.settled(), mayWrite);
            } finally {
                if (replies == null)
                    for (int i = 0; i < requests.size(); i++)
                        credit.settled(); //not accepted (any throwable): they hold nothing
            }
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

    private static Resolved map(Block certifying, LeiosEndorserBlockRef ref, List<byte[]> txs,
                                Credit credit, LeiosRawCbor references) {
        Block complete = BlockSerializer.withEndorserBlockTxs(certifying, ref, txs);
        long bytes = 0;
        for (byte[] tx : txs)
            bytes += tx.length;
        return new Resolved(complete, TransactionListBuilder.build(complete), bytes, txs.size(), credit, references,
                references == null ? null : List.copyOf(txs));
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
        private int unsettled;
        private boolean used;
        private boolean released;

        /** {@code bytes} already reserved in the queue's prefetch part; a null queue: nothing to release. */
        Credit(DeliveryQueue queue, long bytes) {
            this.queue = queue;
            this.bytes = bytes;
        }

        /** {@code count} more requests hold this credit: counted as each is submitted. */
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
            if (queue != null)
                queue.releasePrefetch(bytes);
        }
    }
}
