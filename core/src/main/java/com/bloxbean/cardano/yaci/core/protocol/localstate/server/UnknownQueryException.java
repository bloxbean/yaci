package com.bloxbean.cardano.yaci.core.protocol.localstate.server;

/** A query the server does not answer (out of scope, or malformed). cardano-node closes the connection on one. */
public class UnknownQueryException extends Exception {
    private final String queryHex;

    public UnknownQueryException(String message, String queryHex) {
        this(message, queryHex, null);
    }

    public UnknownQueryException(String message, String queryHex, Throwable cause) {
        super(message + ": " + queryHex, cause);
        this.queryHex = queryHex;
    }

    /** The query as received, hex-encoded CBOR. */
    public String queryHex() {
        return queryHex;
    }
}
