package com.bloxbean.cardano.yaci.helper;

import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/**
 * Leios settings of {@link BlockSync} and {@link BlockRangeSync} (experimental: Dijkstra is not final).
 * <p>
 * A block whose header has {@code leiosCertInBody} certifies an endorser block (EB). With the defaults, such a block
 * reaches {@code BlockChainDataListener.onBlock} complete: the EB's transactions first, in EB order, then the block's
 * own, and {@code Block.leiosEndorserBlock} set. Yaci fetches them over a separate node-to-node connection to the same
 * peer, within the {@code onBlock} call, for at most 45 s. That side connection stays open, idle, after a
 * successful fetch; it is reused or replaced at the next certifying block, and closed when the sync stops, restarts
 * or halts.
 * <p>
 * One attempt gives up on the endorser block or its transactions when nothing of the reply has arrived for 15 s: a
 * stuck connection is replaced rather than waited out, while a slow reply that keeps arriving may use the rest of the
 * 45 s. A link that cannot carry one endorser block's transactions within that budget, about 0.35 MB/s for a 15 MB
 * transactions reply, never gets them, and the block halts the sync (or is delivered without them in skip mode).
 */
@Getter
@ToString
@EqualsAndHashCode
@Builder(toBuilder = true)
public class LeiosConfig {
    /** The system property that gives {@link #oneConnection} its default: {@code -Dyaci.leios.oneConnection=true}. */
    public static final String ONE_CONNECTION_PROPERTY = "yaci.leios.oneConnection";

    /**
     * True (default): deliver a certifying block with its EB's transactions. False: deliver it as received, and open
     * no side connection.
     */
    @Builder.Default
    private boolean inlineEndorserBlockTxs = true;

    /**
     * What to do when a certifying block's EB transactions cannot be had within 45 s. False (default): halt the sync
     * ({@code SYNC_HALTED}); the block is not delivered and the application restarts from its own cursor. True:
     * deliver the block as received, without the EB's transactions ({@code DELIVERED_WITHOUT_EB_TXS}).
     */
    @Builder.Default
    private boolean skipUnavailableEndorserBlocks = false;

    /**
     * Experimental, being evaluated (ADR 0017 D4), {@link BlockRangeSync} only: the number of certifying blocks whose
     * EB transactions are fetched ahead of delivery, each on its own side connection. Blocks are still delivered
     * complete, in chain order, on the main connection's thread. 0 (default): one at a time, as before.
     */
    @Builder.Default
    private int endorserBlockReadAhead = 0;

    /**
     * Experimental (ADR 0018 D7), off by default: sync on one connection per peer. Its default is the system property
     * {@value #ONE_CONNECTION_PROPERTY}, so helpers built with the default-config constructors pick it up.
     * <p>
     * In this release it changes {@link BlockRangeSync} only: {@code fetch(from, to)} reads the range's headers
     * over ChainSync and fetches its blocks in bounded BlockFetch windows along the verified path from {@code from} to
     * {@code to} (ADR 0018 D4), on the one main connection. A range that is not such a path, and the rest of a range
     * after a verification fault, use the single request of today. Listener callbacks are unchanged; endorser
     * blocks still come over the side connection. False: everything works as before.
     */
    @Builder.Default
    private boolean oneConnection = Boolean.getBoolean(ONE_CONNECTION_PROPERTY);

    /**
     * The security parameter k (ADR 0018 D4): blocks within k of a range's last block are delivered only once the
     * headers up to that block are verified. Over-estimating it is safe. Default 2,160 (mainnet).
     */
    @Builder.Default
    private int securityParameter = 2_160;

    /** The most blocks one BlockFetch window asks for (ADR 0018 D4, {@link #oneConnection}). Default 100. */
    @Builder.Default
    private int windowBlocks = 100;

    /**
     * The most block-body bytes one BlockFetch window asks for (ADR 0018 D4, {@link #oneConnection}); Byron windows,
     * whose headers give no size, are bounded by {@link #windowBlocks} only. Default 2 MB.
     */
    @Builder.Default
    private long windowBytes = 2L * 1024 * 1024;

    /**
     * @return the default settings: inline EB transactions, and halt when they cannot be had
     */
    public static LeiosConfig defaultConfig() {
        return LeiosConfig.builder().build();
    }
}
