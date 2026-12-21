package com.bloxbean.cardano.yaci.core.network.server;

import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoRequestDataEncoder;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoStreamingByteToMessageDecoder;
import com.bloxbean.cardano.yaci.core.network.server.handlers.MiniProtoServerInboundHandler;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.Reason;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.MsgQueryReply;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.ChainSyncServerAgent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockFetchServerAgent;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.TxSubmissionServerAgent;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.TxSubmissionListener;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.TxSubmissionConfig;
import com.bloxbean.cardano.yaci.core.protocol.keepalive.KeepAliveServerAgent;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import io.netty.channel.Channel;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.timeout.IdleStateHandler;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.Objects;
import java.util.function.Consumer;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;

@Slf4j
public class NodeServerSession {
    private final boolean appOnly;
    private volatile boolean handshakeComplete;
    private final Channel clientChannel;
    private final HandshakeAgent handshakeAgent;
    private final Agent[] agents;
    private final ChainState chainState;
    private final TxSubmissionListener txSubmissionListener;
    private final TxSubmissionConfig txSubmissionConfig;
    private final List<AgentFactory> agentFactories;
    private final ServerConnectionListener connectionListener;
    /** Run when the channel goes inactive; N2N sessions unregister from {@link NodeServer}'s static map. */
    private final Consumer<Channel> onClose;
    /** N2C sessions: no protocol traffic before the handshake, and a failed handshake closes the connection. */
    private final boolean localSession;

    /**
     * A session for a node-to-client (local socket) connection, with the given agents instead of the N2N set.
     * <p>
     * The handshake agent serves the N2C {@code versionTable}. Every agent gets the negotiated version after the
     * handshake. A handshake that is refused, or that only queried the server's versions, closes the connection, as
     * cardano-node does. Protocol messages that arrive before the handshake completes close it too.
     *
     * @param agents      this connection's agents; each is attached to {@code clientChannel}
     * @param idleTimeout whether to disconnect after 10 minutes without traffic (the N2N behaviour); a local client
     *                    such as Ogmios holds its connection open while idle, so N2C passes false
     * @param onClose     run once the connection is closed, to release whatever tracks the session
     */
    public NodeServerSession(Channel clientChannel, VersionTable versionTable, List<Agent<?>> agents,
                             boolean idleTimeout, Consumer<Channel> onClose) {
        this.appOnly = false;
        this.localSession = true;
        this.clientChannel = clientChannel;
        this.handshakeAgent = new HandshakeAgent(versionTable, false) {
            @Override
            public synchronized void sendRequest(Message message) {
                super.sendRequest(message);
                // MsgQueryReply ends the handshake without handshakeOk/handshakeError; it is sent by now
                if (message instanceof MsgQueryReply) {
                    NodeServerSession.this.close();
                }
            }
        };
        this.chainState = null;
        this.txSubmissionListener = null;
        this.txSubmissionConfig = TxSubmissionConfig.createDefault();
        this.agentFactories = Collections.emptyList();
        this.connectionListener = null;
        this.onClose = Objects.requireNonNull(onClose, "onClose");
        attachConnectionListener();
        List<Agent<?>> local = new ArrayList<>(Objects.requireNonNull(agents, "agents"));
        for (Agent<?> agent : local) {
            agent.setChannel(clientChannel);
        }
        this.agents = local.toArray(new Agent[0]);

        setupPipeline(idleTimeout);
    }

    public NodeServerSession(Channel clientChannel, VersionTable versionTable, ChainState chainState,
                           TxSubmissionListener txSubmissionListener, TxSubmissionConfig txSubmissionConfig) {
        this(clientChannel, versionTable, chainState, txSubmissionListener, txSubmissionConfig,
                Collections.emptyList());
    }

    public NodeServerSession(Channel clientChannel, VersionTable versionTable, ChainState chainState,
                           TxSubmissionListener txSubmissionListener, TxSubmissionConfig txSubmissionConfig,
                           List<AgentFactory> agentFactories) {
        this(clientChannel, versionTable, chainState, txSubmissionListener, txSubmissionConfig,
                agentFactories, null);
    }

    public NodeServerSession(Channel clientChannel, VersionTable versionTable, ChainState chainState,
                           TxSubmissionListener txSubmissionListener, TxSubmissionConfig txSubmissionConfig,
                           List<AgentFactory> agentFactories, ServerConnectionListener connectionListener) {
        this(clientChannel, versionTable, chainState, txSubmissionListener, txSubmissionConfig,
                agentFactories, connectionListener, false);
    }

    /** Explicit app-only composition; old constructors retain the Cardano agent set. */
    public NodeServerSession(Channel clientChannel, VersionTable versionTable, ChainState chainState,
                             TxSubmissionListener txSubmissionListener, TxSubmissionConfig txSubmissionConfig,
                             List<AgentFactory> agentFactories, ServerConnectionListener connectionListener,
                             boolean appOnly) {
        if (appOnly && !N2NVersionTableConstant.isAppOnly(versionTable)) {
            throw new IllegalArgumentException("App-only sessions require an exclusive V101 version table");
        }
        this.appOnly = appOnly;
        this.localSession = false;
        this.onClose = NodeServer::removeSession;
        this.clientChannel = clientChannel;
        this.handshakeAgent = new HandshakeAgent(versionTable, false);
        this.chainState = chainState;
        this.txSubmissionListener = txSubmissionListener;
        this.txSubmissionConfig = txSubmissionConfig != null ? txSubmissionConfig : TxSubmissionConfig.createDefault();
        this.agentFactories = agentFactories != null ? agentFactories : Collections.emptyList();
        this.connectionListener = connectionListener;
        attachConnectionListener();
        this.agents = createAgents();

        setupPipeline(true);
    }

    private void attachConnectionListener() {
        if (connectionListener == null && !appOnly && !localSession) {
            return;
        }
        handshakeAgent.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
                handshakeComplete = true;
                if (localSession) {
                    // the server-side agents learn the version here; the NodeClient does this on the client side
                    AcceptVersion version = handshakeAgent.getProtocolVersion();
                    for (Agent<?> agent : agents) {
                        agent.setProtocolVersion(clientChannel, version);
                    }
                }
                if (connectionListener != null) {
                    connectionListener.onHandshakeComplete(clientChannel, handshakeAgent.getProtocolVersion());
                }
            }

            @Override
            public void handshakeError(Reason reason) {
                handshakeComplete = false;
                try {
                    if (connectionListener != null) {
                        connectionListener.onHandshakeFailed(clientChannel, new IllegalStateException(String.valueOf(reason)));
                    }
                } finally {
                    if (appOnly || localSession) {
                        close();
                    }
                }
            }
        });
    }

    private void setupPipeline(boolean idleTimeout) {
        ChannelPipeline pipeline = clientChannel.pipeline();
        if (idleTimeout) {
            // Add idle state detection - 10 minutes of inactivity triggers disconnect
            pipeline.addLast(new IdleStateHandler(0, 0, 600));
        }
        pipeline.addLast(new MiniProtoRequestDataEncoder());
        pipeline.addLast(new MiniProtoStreamingByteToMessageDecoder(agents));
        pipeline.addLast(new MiniProtoServerInboundHandler(this));
    }

    /** Legacy Cardano dispatch is unchanged; app-only traffic requires successful negotiation. */
    public boolean isReadyForProtocolMessages() {
        return !(appOnly || localSession) || (handshakeComplete && clientChannel.isActive());
    }

    /** Whether this is a node-to-client (local socket) session, built by the agent-list constructor. */
    public boolean isLocalSession() {
        return localSession;
    }

    /** The channel went inactive: release whatever tracks this session. */
    public void channelClosed(Channel channel) {
        close();
        onClose.accept(channel);
    }

    public HandshakeAgent getHandshakeAgent() {
        return handshakeAgent;
    }

    public Agent[] getAgents() {
        return agents;
    }

    public void close() {
        // a local client such as Ogmios opens and closes connections all the time: that is not news at INFO
        if (localSession) {
            log.debug("Closing session for client: {}", clientChannel.remoteAddress());
        } else {
            log.info("Closing session for client: {}", clientChannel.remoteAddress());
        }
        clientChannel.close();
    }

    private Agent[] createAppOnlyAgents() {
        List<Agent<?>> result = new ArrayList<>();
        KeepAliveServerAgent keepAlive = new KeepAliveServerAgent();
        keepAlive.setChannel(clientChannel);
        result.add(keepAlive);
        Set<Integer> protocols = new HashSet<>();
        protocols.add(keepAlive.getProtocolId());
        for (AgentFactory factory : agentFactories) {
            Agent<?> agent = Objects.requireNonNull(factory.createAgent(), "App-only agent factory returned null");
            int protocol = agent.getProtocolId();
            if (protocol < 100 || !protocols.add(protocol)) {
                throw new IllegalArgumentException("Invalid or duplicate app-only protocol: " + protocol);
            }
            agent.setChannel(clientChannel);
            result.add(agent);
        }
        return result.toArray(new Agent[0]);
    }

    private Agent[] createAgents() {
        if (appOnly) {
            return createAppOnlyAgents();
        }
        // Initialize L1 mini-protocol handlers
        ChainSyncServerAgent chainSyncAgent = new ChainSyncServerAgent(chainState);
        BlockFetchServerAgent blockFetchAgent = new BlockFetchServerAgent(chainState);
        TxSubmissionServerAgent txSubmissionAgent = new TxSubmissionServerAgent(txSubmissionConfig);
        KeepAliveServerAgent keepAliveAgent = new KeepAliveServerAgent();

        // Set channels for L1 agents
        chainSyncAgent.setChannel(clientChannel);
        blockFetchAgent.setChannel(clientChannel);
        txSubmissionAgent.setChannel(clientChannel);
        keepAliveAgent.setChannel(clientChannel);

        // Register TxSubmissionListener if provided
        if (txSubmissionListener != null) {
            txSubmissionAgent.addListener(txSubmissionListener);
        }

        List<Agent<?>> allAgents = new ArrayList<>();
        allAgents.add(chainSyncAgent);
        allAgents.add(blockFetchAgent);
        allAgents.add(txSubmissionAgent);
        allAgents.add(keepAliveAgent);

        for (AgentFactory factory : agentFactories) {
            try {
                Agent<?> agent = factory.createAgent();
                if (agent != null) {
                    agent.setChannel(clientChannel);
                    allAgents.add(agent);
                    log.info("Added app-layer agent: {} (protocol {})",
                            agent.getClass().getSimpleName(), agent.getProtocolId());
                }
            } catch (Exception e) {
                log.warn("Failed to create agent from factory: {}", e.getMessage());
            }
        }

        return allAgents.toArray(new Agent[0]);
    }
}
