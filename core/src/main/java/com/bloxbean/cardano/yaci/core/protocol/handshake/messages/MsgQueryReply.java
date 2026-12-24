package com.bloxbean.cardano.yaci.core.protocol.handshake.messages;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.handshake.serializers.HandshakeSerializers;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/**
 * Handshake {@code MsgQueryReply}: the server's answer to a proposal whose version data has the query flag set.
 * Carries the version table the server supports, then the connection ends.
 */
@Getter
@AllArgsConstructor
@EqualsAndHashCode
@ToString
public class MsgQueryReply implements Message {
    private VersionTable versionTable;

    @Override
    public byte[] serialize() {
        return HandshakeSerializers.MsgQueryReplySerializer.INSTANCE.serialize(this);
    }
}
