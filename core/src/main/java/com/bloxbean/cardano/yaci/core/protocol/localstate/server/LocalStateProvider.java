package com.bloxbean.cardano.yaci.core.protocol.localstate.server;

import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgFailure;

import java.util.Objects;

/**
 * Answers the local state query mini-protocol: hands out a ledger snapshot at the point a client acquires.
 * <p>
 * Called off the connection's event loop (on {@code N2CProviders.providerExecutor}), so an implementation may block.
 */
public interface LocalStateProvider {

    /**
     * Acquire a snapshot at {@code target}. The server closes the snapshot when the client releases it, re-acquires,
     * or disconnects.
     *
     * @return the snapshot, or the reason it cannot be had (point too old, point not on the chain)
     */
    AcquireResult acquire(AcquireTarget target);

    /** The outcome of {@link #acquire(AcquireTarget)}. */
    sealed interface AcquireResult permits AcquireResult.Acquired, AcquireResult.Failure {

        record Acquired(LedgerSnapshot snapshot) implements AcquireResult {
            public Acquired {
                Objects.requireNonNull(snapshot, "snapshot");
            }
        }

        record Failure(MsgFailure.Reason reason) implements AcquireResult {
            public Failure {
                Objects.requireNonNull(reason, "reason");
            }
        }
    }
}
