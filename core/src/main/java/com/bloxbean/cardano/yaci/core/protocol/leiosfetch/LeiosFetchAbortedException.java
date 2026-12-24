package com.bloxbean.cardano.yaci.core.protocol.leiosfetch;

/**
 * Fails a request of {@link PipelinedLeiosFetchAgent} whose connection generation ended before its reply was matched
 * (ADR 0018 D3, "Generations"): an abort, a closed or replaced connection, a handshake that does not allow LeiosFetch,
 * or a shutdown.
 */
public class LeiosFetchAbortedException extends IllegalStateException {
    private final boolean written;

    public LeiosFetchAbortedException(String reason, boolean written) {
        super(reason);
        this.written = written;
    }

    /**
     * True if the request had been written on the connection, so the peer may have received it. A caller classifying
     * the connection's close (ADR 0018 D3, "Classifying a close") uses this.
     */
    public boolean wasWritten() {
        return written;
    }
}
