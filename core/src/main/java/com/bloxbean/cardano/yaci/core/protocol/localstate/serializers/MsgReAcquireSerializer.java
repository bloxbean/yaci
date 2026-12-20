package com.bloxbean.cardano.yaci.core.protocol.localstate.serializers;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.protocol.Serializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.PointSerializer;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgReAcquire;
import lombok.NonNull;

import java.util.List;

public enum MsgReAcquireSerializer implements Serializer<MsgReAcquire> {
    INSTANCE;

    @Override
    public DataItem serializeDI(@NonNull MsgReAcquire msgReAcquire) {
        Array array = new Array();
        if (msgReAcquire.getPoint() != null) {
            array.add(new UnsignedInteger(6));
            array.add(PointSerializer.INSTANCE.serializeDI(msgReAcquire.getPoint()));
        } else if (msgReAcquire.isImmutableTip()) {
            array.add(new UnsignedInteger(11));
        } else {
            array.add(new UnsignedInteger(9));
        }

        return array;
    }

    /** Server side: {@code [6, point]}, {@code [9]} (volatile tip) or {@code [11]} (immutable tip). */
    @Override
    public MsgReAcquire deserializeDI(DataItem di) {
        List<DataItem> items = ((Array) di).getDataItems();
        int key = ((UnsignedInteger) items.get(0)).getValue().intValueExact();
        return switch (key) {
            case 6 -> {
                if (items.size() != 2)
                    throw new IllegalStateException("MsgReAcquire [6, point] has " + items.size() + " items");
                yield new MsgReAcquire(PointSerializer.INSTANCE.deserializeDI(items.get(1)), false);
            }
            case 9 -> new MsgReAcquire(null, false);
            case 11 -> new MsgReAcquire(null, true);
            default -> throw new IllegalStateException("Not a MsgReAcquire: " + key);
        };
    }
}
