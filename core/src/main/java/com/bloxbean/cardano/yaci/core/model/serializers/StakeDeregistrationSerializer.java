package com.bloxbean.cardano.yaci.core.model.serializers;

import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.exception.CborRuntimeException;
import com.bloxbean.cardano.yaci.core.model.certs.StakeCredential;
import com.bloxbean.cardano.yaci.core.model.certs.StakeDeregistration;
import com.bloxbean.cardano.yaci.core.protocol.Serializer;

import java.util.List;

public enum StakeDeregistrationSerializer implements Serializer<StakeDeregistration> {
    INSTANCE;

    @Override
    public StakeDeregistration deserializeDI(DataItem di) {
        Array stDeregArray = (Array) di;

        List<DataItem> dataItemList = CborSerializationUtil.arrayItems(stDeregArray);
        if (dataItemList == null || dataItemList.size() != 2) {
            throw new CborRuntimeException("StakeDeregistration deserialization failed. Invalid number of DataItem(s) : "
                    + (dataItemList != null ? String.valueOf(dataItemList.size()) : null));
        }

        UnsignedInteger type = (UnsignedInteger) dataItemList.get(0);
        if (type == null || type.getValue().intValue() != 1)
            throw new CborRuntimeException("StakeDeregistration deserialization failed. Invalid type : "
                    + type != null ? String.valueOf(type.getValue().intValue()) : null);

        Array stakeCredArray = (Array) dataItemList.get(1);

        StakeCredential stakeCredential = StakeCredentialSerializer.INSTANCE.deserializeDI(stakeCredArray);

        return new StakeDeregistration(stakeCredential);
    }
}
