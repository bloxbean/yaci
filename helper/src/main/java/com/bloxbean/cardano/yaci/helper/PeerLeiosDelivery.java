package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.helper.LeiosFetchEndorserBlocks.Credit;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import com.bloxbean.cardano.yaci.helper.listener.ChainSyncListenerAdapter;
import com.bloxbean.cardano.yaci.helper.listener.TransactionListBuilder;
import com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Supervised PeerClient range delivery. Each connection owns a bounded queue and one outstanding EB.
 * Never wait for a Leios reply on the socket thread. Closing a failed range fences all later replies
 * and leaves the supervisor in charge of selecting the next peer and durable restart point.
 */
@Slf4j
final class PeerLeiosDelivery implements BlockfetchAgentListener, AutoCloseable {
    private static final long MAX_QUEUE_BYTES = 64L << 20;
    private static final long MAX_ENDORSED_BYTES = 16L << 20;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(CompleteBlockAssembler.MAX_PENDING),
            Thread.ofVirtual().name("yaci-peer-delivery").factory());
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean fetching = new AtomicBoolean();
    private final AtomicLong queued = new AtomicLong();
    private final BlockChainDataListener listener;
    private final Function<String, BlockHeader> parents;
    private final BlockfetchAgent blocks;
    private final PipelinedLeiosFetchAgent agent;
    private final Runnable shutdown;
    private HeaderBody previous;

    PeerLeiosDelivery(BlockChainDataListener listener, Function<String, BlockHeader> parents,
                      BlockfetchAgent blocks, PipelinedLeiosFetchAgent agent, Runnable shutdown) {
        this.listener = listener;
        this.parents = parents;
        this.blocks = blocks;
        this.agent = agent;
        this.shutdown = shutdown;
    }

    void beginRange() {
        var accepted = agent.getProtocolVersion();
        if (closed.get() || !agent.isReady() || accepted == null
                || (accepted.getVersionNumber() != N2NVersionTableConstant.PROTOCOL_V15
                && accepted.getVersionNumber() != N2NVersionTableConstant.PROTOCOL_V16))
            throw new IllegalStateException("No live V15 or V16 connection");
        if (!fetching.compareAndSet(false, true)) throw new IllegalStateException("Range already in progress");
    }

    ChainSyncListenerAdapter chainListener(BooleanSupplier retryingHandshake) {
        return new ChainSyncListenerAdapter(listener) {
            // Session.start calls disconnected() once as it resets the agents before assigning a channel.
            private boolean starting = true;

            @Override
            public void rollbackward(Tip tip, Point point) {
                // BlockFetch has no cancel message. Discard the whole outstanding range on this socket.
                boolean abandon = fetching.get() && retire();
                try {
                    super.rollbackward(tip, point);
                } finally {
                    if (abandon) Thread.startVirtualThread(shutdown);
                }
            }

            @Override
            public void onDisconnect() {
                if (starting) {
                    starting = false;
                    return;
                }
                close();
                if (!retryingHandshake.getAsBoolean()) super.onDisconnect();
            }
        };
    }

    @Override
    public void blockFound(Block block) {
        byte[] bytes = blocks.getBlockBytes();
        post(bytes.length, () -> {
            // Peer delivery retains the ranking bytes even if ordinary callbacks omit CBOR.
            var original = block.getCbor() == null ? block.toBuilder().cbor(HexUtil.encodeHexString(bytes)).build() : block;
            var header = original.getHeader().getHeaderBody();
            boolean certifies = Boolean.TRUE.equals(header.getLeiosCertInBody());
            if (certifies != (block.getLeiosCertificate() != null)) {
                throw new IllegalArgumentException("Mismatched Leios certificate flag");
            }
            if (certifies) {
                String reason = LeiosFetchEndorserBlocks.versionProblem(agent.getProtocolVersion());
                if (reason != null) {
                    listener.onEndorserBlockUnavailable(EndorserBlockUnavailableEvent.builder()
                            .certifyingBlockNumber(header.getBlockNumber()).certifyingBlockHash(header.getBlockHash())
                            .certifyingSlot(header.getSlot()).attempt(1).reason(reason)
                            .outcome(EndorserBlockUnavailableEvent.Outcome.SYNC_HALTED).build());
                    throw new IllegalStateException(reason);
                }
                complete(original, header, bytes);
            } else {
                listener.onBlock(original.getEra(), original, TransactionListBuilder.build(original));
            }
            previous = header;
        });
    }

    private void complete(Block block, HeaderBody header, byte[] bytes) {
        if (!block.getTransactionBodies().isEmpty()) throw new IllegalArgumentException("Non-empty certifying block");
        String hash = header.getPrevHash();
        HeaderBody parent = previous;
        if (parent == null || !parent.getBlockHash().equals(hash)) {
            var found = parents.apply(hash);
            parent = found == null ? null : found.getHeaderBody();
        }
        if (parent == null || !parent.getBlockHash().equals(hash) || parent.getSlot() >= header.getSlot()
                || parent.getBlockNumber() + 1 != header.getBlockNumber() || parent.getEbAnnouncement() == null) {
            throw new IllegalArgumentException("Missing announcing parent " + hash);
        }
        var announcement = parent.getEbAnnouncement();
        if (announcement.getSize() <= 0 || announcement.getSize() > LeiosFetchEndorserBlocks.MAX_EB_REQUEST_BYTES) {
            throw new IllegalArgumentException("Invalid announcement size");
        }
        var point = new EbAnnouncementCache.Announced(parent.getSlot(), announcement);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CompleteBlockAssembler.BUDGET_MILLIS);
        for (int attempt = 1; !closed.get(); attempt++) {
            LeiosFetchEndorserBlocks.Resolved result;
            try {
                var future = LeiosFetchEndorserBlocks.fetch(agent, block, point, new Credit(null, 0),
                        (size, count) -> {
                            if (size < 0 || size > MAX_ENDORSED_BYTES)
                                throw new IllegalArgumentException("Endorsed transaction budget exceeded");
                            return CompletableFuture.completedFuture(new Credit(null, 0));
                        }, true, () -> !closed.get(), ForkJoinPool.commonPool(), true);
                result = future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception error) {
                if (closed.get()) return;
                boolean retry = error instanceof ExecutionException && agent.isReady() && attempt < 3
                        && deadline - System.nanoTime() > TimeUnit.SECONDS.toNanos(1);
                listener.onEndorserBlockUnavailable(EndorserBlockUnavailableEvent.builder()
                        .certifyingBlockNumber(header.getBlockNumber()).certifyingBlockHash(header.getBlockHash())
                        .certifyingSlot(header.getSlot()).ebHash(announcement.getHash()).attempt(attempt)
                        .reason(error.toString()).outcome(retry ? EndorserBlockUnavailableEvent.Outcome.RETRYING
                                : EndorserBlockUnavailableEvent.Outcome.SYNC_HALTED).build());
                if (!retry) throw new IllegalStateException("Cannot retrieve " + announcement.getHash(), error);
                try {
                    Thread.sleep(CompleteBlockAssembler.PAUSE_MILLIS);
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }
            if (!closed.get()) listener.onCertifiedBlock(result.block(), result.transactions(), bytes,
                    result.references().getCbor(), result.rawTransactions());
            return;
        }
    }

    private void post(int size, Runnable work) {
        if (closed.get()) return;
        try {
            if (queued.addAndGet(size) > MAX_QUEUE_BYTES) throw new RejectedExecutionException("Range exceeds byte limit");
            worker.execute(() -> {
                try {
                    if (!closed.get()) work.run();
                } catch (Throwable failure) {
                    fail(failure);
                } finally {
                    queued.addAndGet(-size);
                }
            });
        } catch (RejectedExecutionException full) {
            fail(full);
        }
    }

    private void fail(Throwable failure) {
        if (retire()) {
            Thread.startVirtualThread(shutdown);
            log.warn("Closing failed peer range", failure);
        }
    }

    private boolean retire() {
        if (!closed.compareAndSet(false, true)) return false;
        worker.shutdownNow();
        return true;
    }

    @Override public void close() { retire(); }
    @Override public void batchStarted() { post(0, listener::batchStarted); }
    // BlockfetchAgent clears the previous range after batchDone. Only then can a listener fetch again.
    @Override public void readyForNextBatch() {
        post(0, () -> { fetching.set(false); listener.batchDone(); });
    }
    @Override public void noBlockFound(Point from, Point to) {
        post(0, () -> { fetching.set(false); listener.noBlockFound(from, to); });
    }
    @Override public void byronBlockFound(ByronMainBlock block) {
        post(blocks.getBlockBytes().length, () -> listener.onByronBlock(block));
    }
    @Override public void byronEbBlockFound(ByronEbBlock block) {
        post(blocks.getBlockBytes().length, () -> listener.onByronEbBlock(block));
    }
    @Override public void onParsingError(BlockParseRuntimeException error) {
        fail(error);
        listener.onParsingError(error);
    }
}
