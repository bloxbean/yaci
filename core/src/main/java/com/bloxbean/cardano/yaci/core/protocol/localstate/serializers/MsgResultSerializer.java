package com.bloxbean.cardano.yaci.core.protocol.localstate.serializers;

import co.nstant.in.cbor.model.DataItem;
import com.bloxbean.cardano.yaci.core.protocol.Serializer;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgResult;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;

import java.util.List;

public enum MsgResultSerializer implements Serializer<MsgResult> {
    INSTANCE;

    @Override
    public MsgResult deserializeDI(DataItem di) {
        return deserializeDI(new DataItem[]{di});
    }

    @Override
    public MsgResult deserializeDI(DataItem[] di) {
        List<DataItem> dataItemList = checkMsgType(di[0], 4);

//        QueryResult result = QueryResultDeserializer.deserialize(dataItemList.get(1));
        return new MsgResult(CborSerializationUtil.serialize(di, false));
    }

    /** The message bytes as held ({@link MsgResult#of(byte[])} builds them), so a result is never re-encoded. */
    @Override
    public byte[] serialize(MsgResult msgResult) {
        return msgResult.getResult();
    }
}
