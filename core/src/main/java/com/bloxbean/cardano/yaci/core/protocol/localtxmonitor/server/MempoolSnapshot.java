package com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server;

import com.bloxbean.cardano.yaci.core.util.HexUtil;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * An immutable view of a node's mempool at one moment, what a tx-monitor client acquires and then walks.
 *
 * @param slot          the slot the snapshot was taken at, reported in {@code Acquired}; 0 at origin, never negative
 * @param version       counts every change a parked {@code AwaitAcquire} must wake for: a change of the mempool's
 *                      transactions and also a change of {@code slot} alone (see {@link LocalTxMonitorProvider})
 * @param txs           the transactions in mempool order
 * @param capacityBytes the mempool capacity in bytes (a word32 on the wire)
 * @param sizeBytes     the bytes the transactions occupy (a word32 on the wire)
 */
public record MempoolSnapshot(long slot, long version, List<MempoolTx> txs, long capacityBytes, long sizeBytes) {

    public MempoolSnapshot {
        txs = List.copyOf(Objects.requireNonNull(txs, "txs"));
        if (slot < 0) {
            throw new IllegalArgumentException("slot must not be negative: " + slot);
        }
        word32(capacityBytes, "capacityBytes");
        word32(sizeBytes, "sizeBytes");
    }

    private static void word32(long value, String what) {
        if (value < 0 || value > 0xFFFF_FFFFL) {
            throw new IllegalArgumentException(what + " is not a word32: " + value);
        }
    }

    /**
     * One mempool transaction.
     *
     * @param eraIndex the hard-fork-combinator era index of the transaction's era (6 is Conway)
     * @param txId     the 32-byte transaction id
     * @param txCbor   the transaction's CBOR as stored; sent to clients byte for byte, never re-encoded
     */
    public record MempoolTx(int eraIndex, byte[] txId, byte[] txCbor) {
        public MempoolTx {
            Objects.requireNonNull(txId, "txId");
            Objects.requireNonNull(txCbor, "txCbor");
            if (txId.length != 32) {
                throw new IllegalArgumentException("a transaction id is 32 bytes, not " + txId.length);
            }
        }

        /** Equal when the era and both byte arrays are equal, not when they are the same arrays. */
        @Override
        public boolean equals(Object o) {
            return o instanceof MempoolTx(int otherEra, byte[] otherId, byte[] otherCbor)
                    && eraIndex == otherEra
                    && Arrays.equals(txId, otherId)
                    && Arrays.equals(txCbor, otherCbor);
        }

        @Override
        public int hashCode() {
            return Objects.hash(eraIndex, Arrays.hashCode(txId), Arrays.hashCode(txCbor));
        }

        /** The id and the CBOR as hex. */
        @Override
        public String toString() {
            return "MempoolTx[eraIndex=" + eraIndex + ", txId=" + HexUtil.encodeHexString(txId)
                    + ", txCbor=" + HexUtil.encodeHexString(txCbor) + "]";
        }
    }
}
