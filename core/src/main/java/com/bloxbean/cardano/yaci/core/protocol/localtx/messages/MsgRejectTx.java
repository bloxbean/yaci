package com.bloxbean.cardano.yaci.core.protocol.localtx.messages;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.localtx.serializers.LocalTxSubmissionSerializers;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.ToString;

@Getter
@AllArgsConstructor
@ToString
public class MsgRejectTx implements Message {
    /** Hex of the whole {@code [2, ApplyTxErr]} message, as a client received it. */
    private String reasonCbor;

    @Override
    public byte[] serialize() {
        return LocalTxSubmissionSerializers.MsgRejectTxSerializer.INSTANCE.serialize(this);
    }

}
