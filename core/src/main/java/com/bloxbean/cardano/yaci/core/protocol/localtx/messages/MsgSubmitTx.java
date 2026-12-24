package com.bloxbean.cardano.yaci.core.protocol.localtx.messages;

import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.localtx.serializers.LocalTxSubmissionSerializers;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor(force = true)
public class MsgSubmitTx implements Message {
    /** The era as a {@link TxBodyType}; null when a server received an era index that has no {@link TxBodyType}. */
    private final TxBodyType txBodyType;
    private final byte[] txnBytes;
    /** The hard-fork-combinator era index on the wire (6 is Conway). */
    private final int eraIndex;

    public MsgSubmitTx(TxBodyType txBodyType, byte[] txnBytes) {
        this(txBodyType, txnBytes, null);
    }

    /**
     * @param eraIndex the era index on the wire; may be omitted (null) when {@code txBodyType} gives it, and must
     *                 equal it when both are given
     * @throws IllegalArgumentException if neither is given, or they disagree
     */
    @Builder
    public MsgSubmitTx(TxBodyType txBodyType, byte[] txnBytes, Integer eraIndex) {
        if (txBodyType == null && eraIndex == null) {
            throw new IllegalArgumentException("MsgSubmitTx needs a txBodyType or an eraIndex");
        }
        if (txBodyType != null && eraIndex != null && txBodyType.getValue() != eraIndex) {
            throw new IllegalArgumentException("eraIndex " + eraIndex + " conflicts with " + txBodyType
                    + " (era index " + txBodyType.getValue() + ")");
        }
        this.txBodyType = txBodyType;
        this.txnBytes = txnBytes;
        this.eraIndex = txBodyType != null ? txBodyType.getValue() : eraIndex;
    }

    @Override
    public byte[] serialize() {
        return LocalTxSubmissionSerializers.MsgSubmitTxSerializer.INSTANCE.serialize(this);
    }
}
