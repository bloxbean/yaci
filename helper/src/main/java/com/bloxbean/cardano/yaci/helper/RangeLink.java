package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.network.TCPNodeClient;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.RangeChainSyncAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
import com.bloxbean.cardano.yaci.core.protocol.keepalive.KeepAliveAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.Reason;
import io.netty.channel.Channel;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One physical connection of a windowed start (ADR 0018 D3 generations): its own client, its own agents, and the
 * BlockFetch ownership over them. A retired connection's late events therefore name a link that is no longer
 * current, and are ignored; nothing of it reaches a later connection.
 * <p>
 * The client never reconnects on its own: {@link StartConnection} decides whether and when a new link is opened.
 */
final class RangeLink {
    private static final long HANDSHAKE_OUTCOME_SECONDS = 30;
    final int generation;
    final HandshakeAgent handshake;
    final KeepAliveAgent keepAlive = new KeepAliveAgent();
    final BlockfetchAgent blockfetch = new BlockfetchAgent();
    final RangeChainSyncAgent chainSync = new RangeChainSyncAgent();
    final BlockFetchOwnership blockFetch;
    private final TCPNodeClient client;
    /** True from this connection's accepted handshake until it closes. */
    volatile boolean accepted;
    /** The handshake's outcome: true if accepted, false if refused or failed. */
    private final CompletableFuture<Boolean> handshakeResult = new CompletableFuture<>();

    /**
     * @param lock         the start's lock, held for every call into a BlockFetch operation
     * @param onDisconnect told of the BlockFetch agent's every {@code onDisconnect}: this connection's start, or
     *                     its close
     */
    RangeLink(int generation, String host, int port, VersionTable versionTable, Object lock,
              Consumer<RangeLink> onDisconnect) {
        this.generation = generation;
        this.handshake = new HandshakeAgent(versionTable);
        this.blockFetch = new BlockFetchOwnership(blockfetch, lock, () -> onDisconnect.accept(this));
        NodeClientConfig config = NodeClientConfig.builder()
                .autoReconnect(false) //StartConnection opens the next link
                .propagateStartupFailure(true)
                .build();
        this.client = new TCPNodeClient(host, port, config, handshake, keepAlive, blockfetch, chainSync);
        handshake.addListener(new HandshakeAgentListener() { //added first, so it runs after the owner's listener
            @Override
            public void handshakeOk() {
                handshakeResult.complete(true);
            }

            @Override
            public void handshakeError(Reason reason) {
                handshakeResult.complete(false);
            }
        });
    }

    /**
     * Connects and waits for the handshake's outcome, on the calling thread (never an event loop).
     *
     * @return true if the handshake was accepted; false if it was refused, or the connection failed
     */
    boolean connect() {
        client.start(); //returns once the handshake is done, possibly before its listeners have run
        try {
            return handshakeResult.get(HANDSHAKE_OUTCOME_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** Closes the connection without waiting; its close is reported like any other. */
    void close() {
        Channel channel = blockfetch.getChannel();
        if (channel != null)
            channel.close();
    }

    /** Releases the client and its event loop on another thread: never waits (I-Stop). */
    void shutdownAsync() {
        ClientRetirement.retireAsync(client, client::shutdown, client::isRunning, () -> false);
    }

    /** Runs {@code task} on this connection's event loop, if it has one. */
    boolean execute(Runnable task) {
        Channel channel = blockfetch.getChannel();
        if (channel == null || !channel.isActive())
            return false;
        channel.eventLoop().execute(task);
        return true;
    }
}
