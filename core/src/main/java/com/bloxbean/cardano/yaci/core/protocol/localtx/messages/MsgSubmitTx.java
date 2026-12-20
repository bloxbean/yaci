package com.bloxbean.cardano.yaci.core.protocol.localtx.messages;

import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.localtx.serializers.LocalTxSubmissionSerializers;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
public class MsgSubmitTx implements Message {
    /** The era as a {@link TxBodyType}; null when a server received an era index that has no {@link TxBodyType}. */
    private TxBodyType txBodyType;
    private byte[] txnBytes;
    /** The hard-fork-combinator era index on the wire (6 is Conway). */
    private int eraIndex;

    public MsgSubmitTx(TxBodyType txBodyType, byte[] txnBytes) {
        this(txBodyType, txnBytes, txBodyType != null ? txBodyType.getValue() : 0);
    }

    /** @param eraIndex ignored when {@code txBodyType} is given: the type decides it */
    @Builder
    public MsgSubmitTx(TxBodyType txBodyType, byte[] txnBytes, int eraIndex) {
        this.txBodyType = txBodyType;
        this.txnBytes = txnBytes;
        this.eraIndex = txBodyType != null ? txBodyType.getValue() : eraIndex;
    }

    @Override
    public byte[] serialize() {
        return LocalTxSubmissionSerializers.MsgSubmitTxSerializer.INSTANCE.serialize(this);
    }
}
