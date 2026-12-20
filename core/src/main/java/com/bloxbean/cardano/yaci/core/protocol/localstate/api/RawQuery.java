package com.bloxbean.cardano.yaci.core.protocol.localstate.api;

import co.nstant.in.cbor.model.DataItem;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;

import java.util.Objects;

/**
 * A query as a server received it in {@code MsgQuery}: its CBOR, not yet decoded. It cannot decode a result.
 */
public final class RawQuery implements Query<QueryResult> {
    private final DataItem query;

    public RawQuery(DataItem query) {
        this.query = Objects.requireNonNull(query, "query");
    }

    public DataItem getQuery() {
        return query;
    }

    @Override
    public DataItem serialize(AcceptVersion protocolVersion) {
        return query;
    }

    @Override
    public QueryResult deserializeResult(AcceptVersion protocolVersion, DataItem[] di) {
        throw new UnsupportedOperationException("A received query has no result decoder");
    }

    @Override
    public String toString() {
        return "RawQuery(" + query + ")";
    }
}
