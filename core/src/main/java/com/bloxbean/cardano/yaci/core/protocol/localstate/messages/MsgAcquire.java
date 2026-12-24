package com.bloxbean.cardano.yaci.core.protocol.localstate.messages;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.localstate.serializers.MsgAcquireSerializer;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/**
 * Acquire a point ({@code [0, point]}), the volatile tip ({@code [8]}, point null) or the immutable tip
 * ({@code [10]}, point null and {@code immutableTip}).
 */
@Getter
@AllArgsConstructor
@ToString
@EqualsAndHashCode
public class MsgAcquire implements Message {
    private Point point;
    private boolean immutableTip;

    /** @param point the point to acquire; null for the volatile tip */
    public MsgAcquire(Point point) {
        this(point, false);
    }

    @Override
    public byte[] serialize() {
        return MsgAcquireSerializer.INSTANCE.serialize(this);
    }
}
