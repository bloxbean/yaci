package com.bloxbean.cardano.yaci.core.protocol.localtx.server;

import com.bloxbean.cardano.yaci.core.util.HexUtil;

import java.util.Arrays;

/**
 * What a local tx submission server (mini-protocol 6) submits transactions to. Called off the connection's event
 * loop, so a provider may block on the node's mempool or ledger.
 */
public interface LocalTxSubmissionProvider {

    /**
     * Submits a transaction.
     *
     * @param eraIndex the hard-fork-combinator era index the client tagged the transaction with (6 is Conway)
     * @param txCbor   the transaction's CBOR exactly as the client sent it (the bytes inside CBOR tag 24); never re-encoded
     */
    SubmitResult submit(int eraIndex, byte[] txCbor);

    sealed interface SubmitResult permits SubmitResult.Accepted, SubmitResult.Rejected {

        /** The transaction was accepted into the mempool. */
        record Accepted() implements SubmitResult {
        }

        /**
         * The transaction was rejected. {@code eraErrorCbor} is the era's ledger error CBOR (the {@code ApplyTxError}
         * of {@code eraIndex}'s era), sent to the client unchanged inside the hard-fork-combinator envelope.
         */
        record Rejected(int eraIndex, byte[] eraErrorCbor) implements SubmitResult {
            public Rejected {
                if (eraIndex < 0) {
                    throw new IllegalArgumentException("eraIndex must not be negative: " + eraIndex);
                }
            }

            /** Equal when the era and the error bytes are equal, not when they are the same array. */
            @Override
            public boolean equals(Object o) {
                return o instanceof Rejected(int otherEra, byte[] otherCbor)
                        && eraIndex == otherEra
                        && Arrays.equals(eraErrorCbor, otherCbor);
            }

            @Override
            public int hashCode() {
                return 31 * Integer.hashCode(eraIndex) + Arrays.hashCode(eraErrorCbor);
            }

            /** The error CBOR as hex. */
            @Override
            public String toString() {
                return "Rejected[eraIndex=" + eraIndex + ", eraErrorCbor="
                        + (eraErrorCbor != null ? HexUtil.encodeHexString(eraErrorCbor) : "null") + "]";
            }
        }
    }
}
