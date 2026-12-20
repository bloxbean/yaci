package com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server;

import java.util.List;
import java.util.Objects;

/**
 * An immutable view of a node's mempool at one moment, what a tx-monitor client acquires and then walks.
 *
 * @param slot          the slot the snapshot was taken at, reported in {@code Acquired}
 * @param version       grows with every change of the mempool; {@link LocalTxMonitorProvider#changedAfter} waits on it
 * @param txs           the transactions in mempool order
 * @param capacityBytes the mempool capacity in bytes (a word32 on the wire)
 * @param sizeBytes     the bytes the transactions occupy (a word32 on the wire)
 */
public record MempoolSnapshot(long slot, long version, List<MempoolTx> txs, long capacityBytes, long sizeBytes) {

    public MempoolSnapshot {
        txs = List.copyOf(Objects.requireNonNull(txs, "txs"));
    }

    /**
     * One mempool transaction.
     *
     * @param eraIndex the hard-fork-combinator era index of the transaction's era (6 is Conway)
     * @param txId     the 32-byte transaction id
     * @param txCbor   the transaction's CBOR as stored; sent to clients byte for byte, never re-encoded
     */
    public record MempoolTx(int eraIndex, byte[] txId, byte[] txCbor) {
    }
}
