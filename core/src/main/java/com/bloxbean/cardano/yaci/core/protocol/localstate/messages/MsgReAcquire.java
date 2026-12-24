package com.bloxbean.cardano.yaci.core.protocol.localstate.messages;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.localstate.serializers.MsgReAcquireSerializer;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/**
 * Re-acquire a point ({@code [6, point]}), the volatile tip ({@code [9]}, point null) or the immutable tip
 * ({@code [11]}, point null and {@code immutableTip}).
 */
@Getter
@AllArgsConstructor
@EqualsAndHashCode
@ToString
public class MsgReAcquire implements Message {
    private Point point;
    private boolean immutableTip;

    /** @param point the point to re-acquire; null for the volatile tip */
    public MsgReAcquire(Point point) {
        this(point, false);
    }

    @Override
    public byte[] serialize() {
        return MsgReAcquireSerializer.INSTANCE.serialize(this);
    }
}
