package com.bloxbean.cardano.yaci.core.protocol.localstate.messages;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.localstate.serializers.MsgResultSerializer;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.ToString;

/** {@code [4, result]}. */
@Getter
@AllArgsConstructor
@ToString
public class MsgResult implements Message {
    /** The whole message, {@code [4, result]}, as received (a client query decodes the result from it). */
    private byte[] result;

    /**
     * The message carrying {@code queryResult}, the CBOR of a query's answer, copied as is.
     */
    public static MsgResult of(byte[] queryResult) {
        byte[] message = new byte[queryResult.length + 2];
        message[0] = (byte) 0x82; // array(2)
        message[1] = 0x04;
        System.arraycopy(queryResult, 0, message, 2, queryResult.length);
        return new MsgResult(message);
    }

    @Override
    public byte[] serialize() {
        return MsgResultSerializer.INSTANCE.serialize(this);
    }
}
