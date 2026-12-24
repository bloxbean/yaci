package com.bloxbean.cardano.yaci.core.protocol.localstate.api;

import co.nstant.in.cbor.model.DataItem;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;

import java.util.Objects;

/**
 * A query as a server received it in {@code MsgQuery}: its CBOR, not yet decoded, and the bytes it arrived as. It
 * cannot decode a result.
 */
public final class RawQuery implements Query<QueryResult> {
    private final DataItem query;
    private final byte[] bytes;

    public RawQuery(DataItem query) {
        this(query, null);
    }

    /** @param bytes the query's bytes as received, or null when not known */
    public RawQuery(DataItem query, byte[] bytes) {
        this.query = Objects.requireNonNull(query, "query");
        this.bytes = bytes == null ? null : bytes.clone();
    }

    public DataItem getQuery() {
        return query;
    }

    /** The query's bytes as received, or null when not known. */
    public byte[] getBytes() {
        return bytes == null ? null : bytes.clone();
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
