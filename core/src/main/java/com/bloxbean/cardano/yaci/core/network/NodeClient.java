package com.bloxbean.cardano.yaci.core.network;

import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoClientInboundHandler;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoRequestDataEncoder;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoStreamingByteToMessageDecoder;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.Reason;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import lombok.extern.slf4j.Slf4j;

import java.net.SocketAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

@Slf4j
public abstract class NodeClient {
    private HandshakeAgent handshakeAgent;
    private Agent[] agents;
    private EventLoopGroup workerGroup;
    private volatile Session session;
    protected NodeClientConfig config;

    public NodeClient() {

    }

    /**
     * Constructor with NodeClientConfig for configurable connection behavior.
     *
     * @param config the connection configuration
     * @param handshakeAgent the handshake agent
     * @param agents the protocol agents
     */
    public NodeClient(NodeClientConfig config, HandshakeAgent handshakeAgent, Agent... agents) {
        this.config = config != null ? config : NodeClientConfig.defaultConfig();

        this.handshakeAgent = handshakeAgent;
        this.agents = agents;
        this.workerGroup = configureEventLoopGroup();

        attachHandshakeListener();
    }

    /**
     * Constructor with default configuration (for backward compatibility).
     *
     * @param handshakeAgent the handshake agent
     * @param agents the protocol agents
     */
    public NodeClient(HandshakeAgent handshakeAgent, Agent... agents) {
        this(NodeClientConfig.defaultConfig(), handshakeAgent, agents);
    }

    private void attachHandshakeListener() {
        handshakeAgent.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
                Channel source = handshakeAgent.getResponseChannel(); //the connection this handshake belongs to
                for (Agent agent: agents) {
                    agent.setProtocolVersion(source, handshakeAgent.getProtocolVersion());
                }
            }

            @Override
            public void handshakeError(Reason reason) {
                Channel source = handshakeAgent.getResponseChannel();
                for (Agent agent: agents) {
                    agent.setProtocolVersion(source, handshakeAgent.getProtocolVersion());
                }
            }
        });
    }

    public void start() {
        start(null, null);
    }

    private void start(Session previous, EventLoopGroup restartGroup) {
        Session attempt;
        synchronized (this) {
            // A shutdown or a new start while restartSession was waiting takes precedence.
            if (restartGroup != null && (workerGroup != restartGroup || session != null))
                return;
            if (previous != null && (session != previous || !previous.shouldReconnect()))
                return;
            if (previous == null && session != null)
                throw new IllegalStateException("Session already available. Only one session is allowed per N2NClient. To start again, please call shutdown() first.");

            try {
                attempt = createSession(previous);
                attempt.setSessionListener(new SessionListenerAdapter(attempt));
                session = attempt;
            } catch (Exception e) {
                startupFailed(previous, e, previous != null);
                return;
            }
        }

        // Shutdown must be able to cancel a connect or handshake in progress.
        try {
            attempt.start();
        } catch (Exception e) {
            startupFailed(attempt, e, previous != null);
        }
    }

    private void startupFailed(Session attempt, Exception e, boolean reconnect) {
        if (e instanceof InterruptedException)
            Thread.currentThread().interrupt();

        // A failed start() also ends the reconnects that took over from its session: the caller is told that the
        // client did not start. A failed reconnect attempt ends only its own session.
        if (stopSession(attempt, !reconnect, config.isPropagateStartupFailure()) == null && reconnect)
            return; // A retired attempt no longer owns the client.
        if (!reconnect && config.isPropagateStartupFailure())
            throw new NodeClientException("Failed to start node client", e);
        log.error("Error", e);
    }

    private Session createSession(Session previous) {
        if (workerGroup == null || workerGroup.isShuttingDown() || workerGroup.isShutdown()
                || workerGroup.isTerminated()) {
            workerGroup = configureEventLoopGroup();
        }

        Bootstrap b = createBootstrap();
        b.group(workerGroup);
        b.channel(getChannelClass());

        configureChannel(b);

        b.handler(new ChannelInitializer<>() {

            @Override
            public void initChannel(Channel ch)
                    throws Exception {
                ch.pipeline().addLast(new MiniProtoRequestDataEncoder(),
                        new MiniProtoStreamingByteToMessageDecoder(agents),
                        new MiniProtoClientInboundHandler(handshakeAgent, agents));
            }
        });

        return previous == null
                ? new Session(this::createSocketAddressCandidates, b, config, handshakeAgent, agents)
                : new Session(previous, b);
    }

    public boolean isRunning() {
        return session != null;
    }

    /**
     * Get the current NodeClientConfig.
     * This is primarily for use by subclasses to access configuration options.
     *
     * @return the current configuration
     */
    protected NodeClientConfig getConfig() {
        return config;
    }

    public void shutdown() {
        if (showConnectionLog())
            log.info("Shutdown connection !!!");

        stopSession(null, false, true);
    }

    /**
     * Stops the current session if it is {@code expected}, or a reconnect that took over from it when
     * {@code orReplacement} is set. A null {@code expected} matches any session.
     *
     * @return completion of session release, or null if the expected session no longer owns the client
     */
    private CompletableFuture<Void> stopSession(Session expected, boolean orReplacement, boolean shutdownGroup) {
        Session current;
        EventLoopGroup group;
        synchronized (this) {
            if (expected != null && session != expected
                    && !(orReplacement && session != null && session.sharesReconnectsWith(expected)))
                return null;
            current = session;
            if (current != null)
                current.disableReconnection();
            group = shutdownGroup ? workerGroup : null;
            if (shutdownGroup)
                workerGroup = null;
        }
        try {
            if (current != null) {
                // Another close may already be notifying the shared agents. Keep them assigned
                // to this session until those listeners have finished, including on a second shutdown.
                var released = current.whenAgentsDetached(() -> releaseSession(current));
                current.dispose();
                return released;
            }
            return CompletableFuture.completedFuture(null);
        } finally {
            if (group != null)
                group.shutdownGracefully();
        }
    }

    private synchronized void releaseSession(Session retired) {
        if (session == retired)
            session = null;
    }

    /**
     * Wait for all disconnect callbacks to finish before starting a fresh session. A concurrent shutdown
     * cancels the pending restart. Delegate a restart from onDisconnect to another thread and let the
     * callback return without waiting for that thread.
     *
     * @throws IllegalStateException if called from the connection event loop or a disconnect callback
     */
    public void restartSession() {
        Session current;
        EventLoopGroup group;
        synchronized (this) {
            current = session;
            group = workerGroup;
            if (current != null) {
                current.checkRestartAllowed();
                if (group == null)
                    return; // Shutdown is already releasing this session.
            }
        }
        if (current == null) {
            start();
            return;
        }

        var released = stopSession(current, true, false);
        if (released == null)
            return;
        try {
            released.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NodeClientException("Interrupted while waiting for session release", e);
        } catch (ExecutionException e) {
            throw new NodeClientException("Failed to release session", e.getCause());
        }
        // Session.attach resets the agents once it owns them.
        start(null, group);
    }

    /**
     * Create Socket address. This method is invoked from  {@link #start()}
     *
     * @return
     */
    protected abstract SocketAddress createSocketAddress();

    /**
     * Create a socket address supplier. The supplier is invoked for every connection attempt.
     *
     * @return socket address supplier
     */
    protected Supplier<SocketAddress> createSocketAddressSupplier() {
        return this::createSocketAddress;
    }

    /**
     * Create socket address candidates for a connection attempt cycle. Session will try all candidates
     * before applying the retry policy.
     *
     * @return socket address candidates
     */
    protected List<SocketAddress> createSocketAddressCandidates() {
        return List.of(createSocketAddressSupplier().get());
    }

    /**
     * Create the Netty bootstrap used by this client.
     *
     * @return bootstrap
     */
    protected Bootstrap createBootstrap() {
        return new Bootstrap();
    }

    /**
     * Create and configure an EventLoopGroup. This method is invoked from {@link #start()}
     *
     * @return
     */
    protected abstract EventLoopGroup configureEventLoopGroup();

    /**
     * Get channel class
     *
     * @return
     */
    protected abstract Class getChannelClass();

    /**
     * Configure channel
     *
     * @param bootstrap
     */
    protected abstract void configureChannel(Bootstrap bootstrap);

    class SessionListenerAdapter implements SessionListener {
        private final Session source;

        SessionListenerAdapter(Session source) {
            this.source = source;
        }

        @Override
        public void disconnected() {
            if (showConnectionLog())
                log.info("Connection closed !!!");

            if (session != source)
                return;
            source.dispose();

            if (source.shouldReconnect()) {
                // Netty may complete closeFuture inside a handshake listener. Connecting and
                // waiting for another handshake here would hold up that same event loop.
                boolean pause = source.isShortLivedReplacement();
                Thread.ofVirtual().name("yaci-reconnect").start(() -> reconnect(source, pause));
            }
        }

        private void reconnect(Session source, boolean pause) {
            if (pause) {
                // The peer accepts connections and drops them. Without a pause this would be a tight loop.
                log.warn("Reconnected session closed early. Trying to reconnect after {} ms",
                        config.getInitialRetryDelayMs());
                try {
                    Thread.sleep(config.getInitialRetryDelayMs());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            } else {
                log.warn("Trying to reconnect !!!");
            }
            start(source, null); // does nothing if the client was shut down during the pause
        }

        @Override
        public void connected() {
            if (showConnectionLog())
                log.info("Connected !!!");
        }
    }

    private boolean showConnectionLog() {
        return (config != null && config.isEnableConnectionLogging()) &&
                (log.isDebugEnabled() || (handshakeAgent != null && !handshakeAgent.isSuppressConnectionInfoLog()));
    }
}
