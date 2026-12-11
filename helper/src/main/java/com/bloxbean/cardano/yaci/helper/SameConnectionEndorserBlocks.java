package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.EbAnnouncement;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * {@link BlockSync}'s endorser block source on one connection (ADR 0018 D10): one attempt fetches the EB and its
 * transactions over LeiosFetch on the start's main connection, checked and mapped as on the windowed path
 * ({@link LeiosFetchEndorserBlocks}). It runs on the start's delivery thread ({@link PacedDelivery}), which may wait;
 * the connection's event loop never does.
 * <ul>
 *   <li><b>Parent.</b> The announcement comes from the cache. A parent this start never read is a known point (the
 *       intersection, a rollback point): its block is fetched with a private BlockFetch on the main connection, never
 *       delivered (D10, I-Suppress).</li>
 *   <li><b>No connection.</b> The attempt waits for the next accepted handshake, within its deadline.</li>
 *   <li><b>Stall.</b> A reply with nothing received for {@link EndorserBlockResolver#STALL_MILLIS} aborts the
 *       connection's LeiosFetch, which closes it; the next attempt runs on the reconnected one.</li>
 *   <li>An attempt given up writes none of its requests that are still queued.</li>
 * </ul>
 */
@Slf4j
final class SameConnectionEndorserBlocks implements CompleteBlockAssembler.EndorserBlockSource {
    private final EbAnnouncementCache cache;
    private final Supplier<PacedDelivery> connection;
    private final long stallMillis;

    /** @param connection the start's paced connection (null until the start's client exists) */
    SameConnectionEndorserBlocks(EbAnnouncementCache cache, Supplier<PacedDelivery> connection) {
        this(cache, connection, EndorserBlockResolver.STALL_MILLIS);
    }

    SameConnectionEndorserBlocks(EbAnnouncementCache cache, Supplier<PacedDelivery> connection, long stallMillis) {
        this.cache = cache;
        this.connection = connection;
        this.stallMillis = stallMillis;
    }

    @Override
    public Block complete(Block certifying, Point knownParent, AttemptDeadline deadline) throws Exception {
        return completeCounted(certifying, knownParent, deadline).block();
    }

    @Override
    public CompleteBlockAssembler.Completed completeCounted(Block certifying, Point knownParent,
                                                           AttemptDeadline deadline) throws Exception {
        PacedDelivery main = connection.get();
        if (main == null)
            throw new IllegalStateException("No connection");
        HeaderBody header = certifying.getHeader().getHeaderBody();
        deadline.await(main.connected(), null, "connection");
        PipelinedLeiosFetchAgent agent = main.leiosFetch();
        if (!agent.isReady())
            throw new IllegalStateException("The connection runs no LeiosFetch: "
                    + PipelinedLeiosFetchAgent.versionProblem(agent.getProtocolVersion()));

        EbAnnouncementCache.Announced parent = cache.get(header.getPrevHash());
        if (parent == null)
            parent = lookUpParent(main, header, knownParent, deadline);
        EbAnnouncement announcement = parent.announcement();
        if (announcement == null || announcement.getHash() == null)
            throw new IllegalStateException("The parent " + header.getPrevHash() + " announced no endorser block");

        AtomicBoolean wanted = new AtomicBoolean(true);
        CompletableFuture<LeiosFetchEndorserBlocks.Resolved> fetch = LeiosFetchEndorserBlocks.fetch(agent, certifying,
                parent, new LeiosFetchEndorserBlocks.Credit(null, 0),
                (bytes, transactions) -> CompletableFuture.completedFuture(
                        new LeiosFetchEndorserBlocks.Credit(null, 0)),
                false, wanted::get, Runnable::run);
        try {
            LeiosFetchEndorserBlocks.Resolved resolved = deadline.awaitWhileReceiving(fetch, null, "endorser block",
                    stallMillis, () -> agent.getStallClock().lastProgressNanos());
            return new CompleteBlockAssembler.Completed(resolved.block(), resolved.transactionBytes());
        } catch (Exception e) {
            wanted.set(false); //its requests still queued are not written
            if (e instanceof TimeoutException && !deadline.isExpired()) {
                log.warn("Block {}: no LeiosFetch progress for {} ms: the connection is replaced",
                        header.getBlockNumber(), stallMillis);
                agent.abort("no LeiosFetch progress"); //requests behind a stuck one would wait for it too
            }
            throw e;
        }
    }

    /** The parent is a point this start knows but never read: its block, over a private BlockFetch. */
    private EbAnnouncementCache.Announced lookUpParent(PacedDelivery main, HeaderBody header, Point knownParent,
                                                       AttemptDeadline deadline) throws Exception {
        if (knownParent == null || !header.getPrevHash().equals(knownParent.getHash()))
            throw new IllegalStateException("The parent " + header.getPrevHash() + " of block "
                    + header.getBlockNumber() + " is not known");
        deadline.checkLive("before a parent lookup");
        Block parentBlock = deadline.await(main.fetchPrivately(knownParent), null, "parent block",
                EndorserBlockResolver.REPLY_CAP_MILLIS);
        HeaderBody parent = parentBlock.getHeader().getHeaderBody();
        cache.put(parent.getBlockHash(), parent.getSlot(), parent.getEbAnnouncement());
        return new EbAnnouncementCache.Announced(parent.getSlot(), parent.getEbAnnouncement());
    }
}
