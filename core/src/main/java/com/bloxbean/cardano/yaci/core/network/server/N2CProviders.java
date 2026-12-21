package com.bloxbean.cardano.yaci.core.network.server;

import com.bloxbean.cardano.yaci.core.protocol.localstate.server.LocalStateProvider;
import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.LocalTxMonitorProvider;
import com.bloxbean.cardano.yaci.core.storage.ChainState;

import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * What a {@link LocalNodeServer} serves node-to-client queries from.
 *
 * @param chain            the chain the local chain-sync mini-protocol serves. Its reads ({@code hasPoint},
 *                         {@code findNextBlock}, {@code getBlock}, the tip) run on the connection's event loop and on
 *                         the thread that calls {@link LocalNodeServer#notifyNewDataAvailable()}, not on
 *                         {@code providerExecutor}: they must be fast and must not block (an in-memory or local-store
 *                         read, never a network call), or they stall every connection on that event loop
 * @param state            answers local state queries
 * @param txSubmission     accepts transactions submitted over the local socket
 * @param txMonitor        answers local tx-monitor requests
 * @param providerExecutor runs the state-query, tx-submission and tx-monitor provider calls, so a slow one of those
 *                         never blocks a connection's event loop; required. It does not run {@code chain}'s reads
 */
public record N2CProviders(ChainState chain,
                           LocalStateProvider state,
                           LocalTxSubmissionProvider txSubmission,
                           LocalTxMonitorProvider txMonitor,
                           Executor providerExecutor) {
    public N2CProviders {
        Objects.requireNonNull(providerExecutor, "providerExecutor");
    }
}
