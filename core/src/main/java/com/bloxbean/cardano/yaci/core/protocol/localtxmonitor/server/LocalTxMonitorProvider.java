package com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server;

import java.util.concurrent.CompletableFuture;

/**
 * What a local tx monitor server (mini-protocol 9) reads the mempool from. {@link #current} is called off the
 * connection's event loop, so it may block; {@link #changedAfter} must not block and only hands back a future.
 */
public interface LocalTxMonitorProvider {

    /** The mempool as it is now. */
    MempoolSnapshot current();

    /**
     * A future that completes with the mempool once its version is greater than {@code version} (at once if it
     * already is). The server parks an {@code AwaitAcquire} on it without holding a thread, so a future may be
     * shared between connections, and is never cancelled by the server.
     */
    CompletableFuture<MempoolSnapshot> changedAfter(long version);
}
