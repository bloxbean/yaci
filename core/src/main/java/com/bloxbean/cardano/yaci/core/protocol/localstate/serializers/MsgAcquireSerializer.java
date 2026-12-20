package com.bloxbean.cardano.yaci.core.protocol.localstate.serializers;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.protocol.Serializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.PointSerializer;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgAcquire;
import lombok.NonNull;

import java.util.List;

public enum MsgAcquireSerializer implements Serializer<MsgAcquire> {
    INSTANCE;

    @Override
    public DataItem serializeDI(@NonNull MsgAcquire msgAcquire) {
        Array array = new Array();
        if (msgAcquire.getPoint() != null) {
            array.add(new UnsignedInteger(0));
            array.add(PointSerializer.INSTANCE.serializeDI(msgAcquire.getPoint()));
        } else if (msgAcquire.isImmutableTip()) {
            array.add(new UnsignedInteger(10));
        } else {
            array.add(new UnsignedInteger(8));
        }

        return array;
    }

    /** Server side: {@code [0, point]}, {@code [8]} (volatile tip) or {@code [10]} (immutable tip). */
    @Override
    public MsgAcquire deserializeDI(DataItem di) {
        List<DataItem> items = ((Array) di).getDataItems();
        int key = ((UnsignedInteger) items.get(0)).getValue().intValueExact();
        return switch (key) {
            case 0 -> {
                if (items.size() != 2)
                    throw new IllegalStateException("MsgAcquire [0, point] has " + items.size() + " items");
                yield new MsgAcquire(PointSerializer.INSTANCE.deserializeDI(items.get(1)), false);
            }
            case 8 -> new MsgAcquire(null, false);
            case 10 -> new MsgAcquire(null, true);
            default -> throw new IllegalStateException("Not a MsgAcquire: " + key);
        };
    }
}
