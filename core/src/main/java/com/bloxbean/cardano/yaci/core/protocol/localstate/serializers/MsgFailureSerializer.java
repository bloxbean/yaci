package com.bloxbean.cardano.yaci.core.protocol.localstate.serializers;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.protocol.Serializer;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgFailure;

import java.util.List;

public enum MsgFailureSerializer implements Serializer<MsgFailure> {
    INSTANCE;

    @Override
    public MsgFailure deserializeDI(DataItem di) {
        List<DataItem> dataItemList = ((Array) di).getDataItems();
        int key = ((UnsignedInteger)dataItemList.get(0)).getValue().intValue();
        if (key != 2)
            throw new IllegalStateException("Invalid key. Expected : 2, Found: " + key);

        int failureCode = ((UnsignedInteger) dataItemList.get(1)).getValue().intValue();
        MsgFailure.Reason reason = null;

        if (failureCode == 0)
            reason = MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD;
        else if (failureCode == 1)
            reason = MsgFailure.Reason.ACQUIRE_FAILURE_POINT_NOT_ON_CHAIN;

        return new MsgFailure(reason);

    }

    /** Server side: {@code [2, 0]} point too old, {@code [2, 1]} point not on chain. */
    @Override
    public DataItem serializeDI(MsgFailure msgFailure) {
        int failureCode = switch (msgFailure.getReason()) {
            case ACQUIRE_FAILURE_POINT_TOO_OLD -> 0;
            case ACQUIRE_FAILURE_POINT_NOT_ON_CHAIN -> 1;
        };
        Array array = new Array();
        array.add(new UnsignedInteger(2));
        array.add(new UnsignedInteger(failureCode));
        return array;
    }
}
