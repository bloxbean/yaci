package com.bloxbean.cardano.yaci.core.protocol.localstate.serializers;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.protocol.Serializer;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.RawQuery;
import lombok.NonNull;

import java.util.Arrays;
import java.util.List;

public enum MsgQuerySerializer implements Serializer<MsgQuery> {
    INSTANCE;

    @Override
    public DataItem serializeDI(@NonNull MsgQuery query) {
        Array array = new Array();
        array.add(new UnsignedInteger(3));
        array.add(query.getQuery().serialize(query.getProtocolVersion()));

        return array;
    }

    /**
     * Server side: {@code [3, query]}, the query kept undecoded with the bytes it arrived as ({@link RawQuery}), so a
     * query the server does not answer is logged exactly as received.
     */
    @Override
    public MsgQuery deserialize(byte[] bytes) {
        MsgQuery msg = Serializer.super.deserialize(bytes);
        // [3, query] with a one-byte head and tag: the query is everything after them
        if (msg != null && bytes.length > 2 && (bytes[0] & 0xFF) == 0x82 && bytes[1] == 0x03) {
            RawQuery raw = (RawQuery) msg.getQuery();
            return new MsgQuery(new RawQuery(raw.getQuery(), Arrays.copyOfRange(bytes, 2, bytes.length)), null);
        }
        return msg;
    }

    /** Server side: {@code [3, query]}; the query is kept undecoded ({@link RawQuery}). */
    @Override
    public MsgQuery deserializeDI(DataItem di) {
        List<DataItem> items = checkMsgType(di, 3);
        if (items.size() != 2)
            throw new IllegalStateException("MsgQuery has " + items.size() + " items");
        return new MsgQuery(new RawQuery(items.get(1)), null);
    }
}
