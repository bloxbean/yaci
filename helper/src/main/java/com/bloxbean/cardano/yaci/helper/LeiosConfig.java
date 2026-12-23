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
 * own, and {@code Block.leiosEndorserBlock} set, within at most 45 s. With {@link #oneConnection} on (the default)
 * Yaci fetches them over LeiosFetch on the sync's own connection. Off, it uses a separate node-to-node connection to
 * the same peer, within the {@code onBlock} call; that side connection stays open, idle, after a successful fetch, is
 * reused or replaced at the next certifying block, and closed when the sync stops, restarts or halts.
 * <p>
 * LeiosFetch requires a V16 node-to-node connection. V15 continues to serve ordinary blocks. If a V15
 * peer sends a certified block, strict delivery halts and the application can select another peer.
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
    /**
     * The system property that gives {@link #oneConnection} its default. On unless set to {@code false}:
     * {@code -Dyaci.leios.oneConnection=false} returns {@link BlockSync} and {@link BlockRangeSync} to the
     * side-connection path.
     */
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
     * Experimental, being evaluated (ADR 0017 D4), {@link BlockRangeSync} on the side-connection path only
     * ({@code oneConnection(false)}; ignored, with a warning, when {@link #oneConnection} is on): the number of certifying blocks whose
     * EB transactions are fetched ahead of delivery, each on its own side connection. Blocks are still delivered
     * complete, in chain order, on the main connection's thread. 0 (default): one at a time, as before.
     */
    @Builder.Default
    private int endorserBlockReadAhead = 0;

    /**
     * On by default (ADR 0018 D7, owner decision 2026-12-11): sync on one connection per peer. Its default is the
     * system property {@value #ONE_CONNECTION_PROPERTY}, true unless set to {@code false}, so helpers built with the
     * default-config constructors pick it up.
     * <p>
     * {@link BlockRangeSync}: {@code fetch(from, to)} reads the range's headers
     * over ChainSync and fetches its blocks in bounded BlockFetch windows along the verified path from {@code from} to
     * {@code to} (ADR 0018 D4), on the one main connection, which also carries LeiosFetch for endorser blocks (D3).
     * A range that is not such a path, and the rest of a range after a verification fault, use the single request of
     * today. A block that fails to parse is such a fault: the rest of that range uses today's request, which reports
     * it in place. Listener callbacks are unchanged; {@link #endorserBlockReadAhead} is ignored. {@code fetch} throws
     * while a range is in progress.
     * <p>
     * A windowed start's callbacks go through its in-order delivery queue (ADR 0018 D2), on a delivery thread, never
     * on the connection's event loop; windowed starts that share a listener take turns there (the gate, D1); once a
     * start is stopped no callback is admitted (I-Stop). A certifying {@code from} whose parent the start never read
     * has its parent found on the same connection (D4b); only if that fails is the side connection used.
     * <p>
     * {@link BlockSync} (D10): the endorser block comes over LeiosFetch on the sync's own connection. Its callbacks
     * run in order on a delivery thread of the start's own (the connection start's {@code onDisconnect} still on the
     * starting thread), and a block is confirmed, and the next one asked for, only once its delivery concluded, so a
     * reconnect resumes after the last block delivered. Requires {@link #inlineEndorserBlockTxs}; without it,
     * {@code BlockSync} is unchanged.
     * <p>
     * False: the side-connection path of earlier releases.
     */
    @Builder.Default
    private boolean oneConnection = !"false".equalsIgnoreCase(System.getProperty(ONE_CONNECTION_PROPERTY));

    /**
     * The security parameter k (ADR 0018 D4): blocks within k of a range's last block are delivered only once the
     * headers up to that block are verified. Over-estimating it is safe. Default 2,160 (mainnet).
     */
    @Builder.Default
    private int securityParameter = 2_160;

    /*
     * Window and header limits of oneConnection (ADR 0018 D4, #261). A windowed range keeps up with today's single
     * request only if the peer always has work queued: a full window behind the one it is sending, and enough
     * headers requested to name the next window. On a public relay a reply can wait about a second behind the data
     * already in the relay's send buffer, so a small window, or one requested late, leaves BlockFetch idle.
     */

    /**
     * The most block-body bytes one BlockFetch window asks for (ADR 0018 D4, {@link #oneConnection}). Byron headers
     * give no size, so a Byron block counts as the average size of the Byron blocks the range has received. Default
     * 2 MB: half a second or more of a public relay's single-connection rate, so the window queued behind the one
     * being sent covers the round trip and the relay's send buffer.
     */
    @Builder.Default
    private long windowBytes = 2L * 1024 * 1024;

    /**
     * The most blocks one BlockFetch window asks for (ADR 0018 D4, {@link #oneConnection}): a ceiling for windows of
     * very small blocks, which {@link #windowBytes} alone would let grow to many thousands. Default 2,000: mainnet
     * Byron blocks average 750 to 1,050 bytes, so a Byron window is 1.5 to 2 MB.
     */
    @Builder.Default
    private int windowBlocks = 2_000;

    /**
     * The most BlockFetch windows requested and not yet fully received (ADR 0018 D4, {@link #oneConnection}). Default
     * 2: one being received and one queued at the peer, so a window boundary costs no idle round trip. Behind a
     * window in flight, a window is requested only once it is full (W blocks, B bytes, or up to the mutable zone or
     * {@code to}). 1 waits for each window to end before requesting the next.
     */
    @Builder.Default
    private int windowsInFlight = 2;

    /**
     * The most ChainSync {@code RequestNext} outstanding (ADR 0018 D4, {@link #oneConnection}); never more than the
     * blocks left before the range's last block. Default 2,000: enough to name the next full window while one is
     * received (6,000 measured no faster on mainnet Byron), and at most 2.2 MB in flight (a header is at most
     * 1,100 bytes, mainnet's {@code maxBlockHeaderSize}). The node queues pipelined requests by bytes: 2,000
     * requests are about 4 kB of its 462 kB ChainSync ingress limit.
     */
    @Builder.Default
    private int headersInFlight = 2_000;

    /**
     * The credit of a windowed start's delivery queue (ADR 0018 D2, D5, {@link #oneConnection}): what queued blocks
     * and requests in flight hold, as wire bytes plus 3,000 bytes of heap per transaction (ADR 0018 D5's K), so it
     * bounds the heap they take. It has two parts, fixed at start ({@link #prefetchBudgetPercent}): endorser blocks,
     * and the rest for windows, headers and anchors; neither takes the other's room. Requests are made only within
     * their part (an empty queue always admits one window); nothing waits for it. The window part must hold the
     * headers a range holds and one window. Default 128 MB: a listener slowed to 2 ms a block then keeps about 240 to
     * 290 MB of live heap on Musashi, and a 512 MB heap suffices.
     */
    @Builder.Default
    private long deliveryBudgetBytes = 128L * 1024 * 1024;

    /**
     * LeiosFetch on a windowed start's main connection (ADR 0018 D3, {@link #oneConnection}): the most requests
     * written and not yet answered. Default 150, Haskell's limit.
     */
    @Builder.Default
    private int leiosFetchMaxInFlight = 150;

    /** As {@link #leiosFetchMaxInFlight}: the most expected reply bytes of those requests. Default 5 MB. */
    @Builder.Default
    private long leiosFetchMaxInFlightBytes = 5L * 1024 * 1024;

    /**
     * The prefetch part of {@link #deliveryBudgetBytes}, in percent (ADR 0018 D5): what endorser blocks may hold, EB
     * requests and transaction stages ahead of the delivery queue's front and completed blocks' EB transactions until
     * they are delivered. The rest is for windows, headers and anchors; neither part takes the other's room. 0: no EB
     * is fetched ahead, and windows are unaffected. An EB larger than the whole part is fetched when its block reaches
     * the front, whose own fetch is always admitted. The window part must still hold the headers a range holds and one
     * window, so 100 is refused. Default 50: an even split, the share of the fastest build in the phase 3 interleaved
     * runs on the public Musashi relay.
     */
    @Builder.Default
    private int prefetchBudgetPercent = 50;

    /**
     * @return the default settings: inline EB transactions, and halt when they cannot be had
     */
    public static LeiosConfig defaultConfig() {
        return LeiosConfig.builder().build();
    }
}
