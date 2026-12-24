package com.bloxbean.cardano.yaci.helper.listener;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.byron.ByronBlockHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent;

import java.util.List;
import java.util.function.Function;

public interface BlockChainDataListener {
    default void onByronBlock(ByronMainBlock byronBlock) {}
    default void onByronEbBlock(ByronEbBlock byronEbBlock) {}

    default void onBlock(Era era, Block block, List<Transaction> transactions) {}

    /**
     * Opt in to ordered delivery for supervised PeerClient header sync and range fetch.
     * V16 completes certified blocks via LeiosFetch. A V15 peer can deliver ordinary blocks,
     * but encountering a certificate closes the range before releasing that block or its tail.
     * The lookup runs on the delivery thread for a range-start parent missing from this connection.
     * Return its header by hash or null if unavailable. A null function keeps ordinary peer delivery.
     * <p>
     * The worker admits 512 waiting callbacks and 64 MiB of ranking block bytes including the current
     * callback. These limits apply to the backlog, so larger ranges work when the consumer keeps up.
     * On overflow or an uncaught callback failure the connection closes and pending work is discarded.
     * Resume from the last durably applied block. A V15 certificate first reports {@code SYNC_HALTED}
     * through {@link #onEndorserBlockUnavailable} with the negotiated version in the reason.
     */
    default Function<String, BlockHeader> leiosParentLookup() { return null; }

    /**
     * A verified endorser payload on the PeerClient connection. The original ranking block,
     * inner reference map and complete ordered transactions are supplied without re-encoding.
     * Verification here covers the data commitments, not the certificate signature.
     */
    default void onCertifiedBlock(Block block, List<Transaction> transactions, byte[] rankingBlock,
                                  byte[] references, List<byte[]> endorsedTransactions) {
        onBlock(block.getEra(), block, transactions);
    }

    /**
     * A certifying block needs endorser transactions that could not be obtained. Called once per failed attempt.
     * Supervised PeerClient ranges report on their worker and close on listener failure. BlockSync and
     * BlockRangeSync use their delivery threads and handle ordinary listener exceptions separately.
     * <ul>
     *   <li>{@code RETRYING}: Yaci tries again within the block's 45 s budget.</li>
     *   <li>{@code DELIVERED_WITHOUT_EB_TXS}: the budget ran out and
     *       {@code LeiosConfig.skipUnavailableEndorserBlocks} is set: the block
     *       is delivered as received, without the endorser block's transactions.</li>
     *   <li>{@code SYNC_HALTED}: strict delivery cannot continue, for example because the peer lacks V16
     *       or the retry budget was exhausted. The block, its tail and the batch completion are withheld.
     *       The connection closes. A PeerClient may still be disconnecting during the report.
     *       Restart from the application's durable cursor on another thread. Choose a V16 peer when
     *       the reason identifies a version mismatch.</li>
     * </ul>
     * A stop, restart or startSync while a certifying block waits for its endorser block cancels the wait: that block
     * and the blocks behind it on that connection are not delivered, and nothing is reported for it.
     * A {@code RETRYING} report may arrive while a stop is in progress.
     *
     * @param event what failed, the attempt number and the outcome
     */
    default void onEndorserBlockUnavailable(EndorserBlockUnavailableEvent event) {}

    default void onRollback(Point point) {}

    /**
     * Called when a batch fetch starts (Block Fetch protocol)
     */
    default void batchStarted() {}

    /**
     * Called when a batch fetch completes (Block Fetch protocol)
     */
    default void batchDone() {}
    default void noBlockFound(Point from, Point to) {}

    /**
     * Called when an intersection is found. This is available only for {@link com.bloxbean.cardano.yaci.helper.BlockSync} (Block sync protocol)
     * @param tip
     * @param point
     */
    default void intersactFound(Tip tip, Point point) {}

    /**
     * Called when an intersection is not found. This is available only for {@link com.bloxbean.cardano.yaci.helper.BlockSync} (Block sync protocol)
     * @param tip
     */
    default void intersactNotFound(Tip tip) {}

    default void onDisconnect() {}

    default void onParsingError(BlockParseRuntimeException e) {}


    default void rollforward(Tip tip, BlockHeader blockHeader, byte[] originalHeaderBytes) {

    }

    default void rollforwardByronEra(Tip tip, ByronBlockHead byronBlockHead, byte[] originalHeaderBytes) {

    }

    default void rollforwardByronEra(Tip tip, ByronEbHead byronEbHead, byte[] originalHeaderBytes) {

    }
}
