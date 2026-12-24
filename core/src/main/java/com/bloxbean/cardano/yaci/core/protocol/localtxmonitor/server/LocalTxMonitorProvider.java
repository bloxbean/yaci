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
     * <p>
     * What the version must count: cardano-node (11.0.1, recorded against Ogmios) answers an {@code AwaitAcquire}
     * when the tip slot moves even though the mempool is empty and unchanged, with the new slot in {@code Acquired}.
     * So the version has to advance whenever the snapshot's {@code slot} does, not only when transactions are added
     * or removed; a provider that counts only transaction changes leaves Ogmios's mempool follower parked while the
     * chain moves.
     * <p>
     * A future that is shared must complete periodically (every slot change does): every parked connection keeps a
     * small callback on it until it completes, so one that never completes accumulates them as clients come and go.
     */
    CompletableFuture<MempoolSnapshot> changedAfter(long version);
}
