package com.bloxbean.cardano.yaci.core.protocol.localtx.messages;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.localtx.serializers.LocalTxSubmissionSerializers;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import lombok.Getter;
import lombok.ToString;

@Getter
@ToString(onlyExplicitlyIncluded = true)
public class MsgRejectTx implements Message {
    /** Hex of the whole {@code [2, ApplyTxErr]} message, as a client received it. */
    @ToString.Include
    private final String reasonCbor;
    /** The same message as bytes, when a server built it; null when it was received. */
    @Getter(lombok.AccessLevel.NONE)
    private final byte[] wire;

    public MsgRejectTx(String reasonCbor) {
        this.reasonCbor = reasonCbor;
        this.wire = null;
    }

    /** A message a server built: {@code wire} is the whole {@code [2, ApplyTxErr]}. */
    public MsgRejectTx(byte[] wire) {
        this.wire = wire;
        this.reasonCbor = HexUtil.encodeHexString(wire);
    }

    @Override
    public byte[] serialize() {
        return LocalTxSubmissionSerializers.MsgRejectTxSerializer.INSTANCE.serialize(this);
    }

    /** For the serializer: the bytes of a message a server built, else null. */
    public byte[] wire() {
        return wire;
    }
}
