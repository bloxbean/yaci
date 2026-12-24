package com.bloxbean.cardano.yaci.core.protocol;

public interface AgentListener {
    default void onStateUpdate(State oldState, State newState) {

    }

    /**
     * The connection ended, or a new one is starting. Do not restart the client inside this callback; see
     * {@link com.bloxbean.cardano.yaci.core.network.NodeClient#restartSession()}.
     */
    default void onDisconnect() {}
}
