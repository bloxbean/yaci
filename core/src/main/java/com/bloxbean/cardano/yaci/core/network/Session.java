package com.bloxbean.cardano.yaci.core.network;

import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.util.concurrent.Future;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * This class tries to open the network connection. The session gets destroyed during disconnection event.
 */
@Slf4j
class Session implements Disposable {
    private final SocketAddressProvider socketAddressProvider;
    private final Bootstrap clientBootstrap;
    private volatile Channel activeChannel;
    private volatile Thread detachingThread;
    private final AtomicBoolean shouldReconnect;
    private final AtomicBoolean disposed = new AtomicBoolean();
    private final CompletableFuture<Void> agentsDetached = new CompletableFuture<>();
    private final HandshakeAgent handshakeAgent;
    private final Agent[] agents;
    private final NodeClientConfig config;
    private final boolean replacement;
    private volatile long attachedAtNanos;

    private SessionListener sessionListener;

    /**
     * Constructor with NodeClientConfig for configurable connection behavior.
     *
     * @param socketAddressProvider the socket address provider to use for each connection attempt cycle
     * @param clientBootstrap the Netty bootstrap
     * @param config the connection configuration
     * @param handshakeAgent the handshake agent
     * @param agents the protocol agents
     */
    public Session(SocketAddressProvider socketAddressProvider, Bootstrap clientBootstrap, NodeClientConfig config,
                   HandshakeAgent handshakeAgent, Agent[] agents) {
        this.socketAddressProvider = socketAddressProvider;
        this.clientBootstrap = clientBootstrap;
        this.config = config != null ? config : NodeClientConfig.defaultConfig();
        this.shouldReconnect = new AtomicBoolean(this.config.isAutoReconnect());
        this.replacement = false;

        this.handshakeAgent = handshakeAgent;
        this.agents = agents;
    }

    // A caller waiting for the first handshake must also see shutdown of a replacement.
    Session(Session previous, Bootstrap clientBootstrap) {
        this.socketAddressProvider = previous.socketAddressProvider;
        this.clientBootstrap = clientBootstrap;
        this.config = previous.config;
        this.shouldReconnect = previous.shouldReconnect;
        this.replacement = true;
        this.handshakeAgent = previous.handshakeAgent;
        this.agents = previous.agents;
    }

    /**
     * Constructor with NodeClientConfig for configurable connection behavior.
     *
     * @param socketAddressSupplier the socket address supplier to use for each connection attempt cycle
     * @param clientBootstrap the Netty bootstrap
     * @param config the connection configuration
     * @param handshakeAgent the handshake agent
     * @param agents the protocol agents
     */
    public Session(Supplier<SocketAddress> socketAddressSupplier, Bootstrap clientBootstrap, NodeClientConfig config,
                   HandshakeAgent handshakeAgent, Agent[] agents) {
        this(() -> List.of(socketAddressSupplier.get()), clientBootstrap, config, handshakeAgent, agents);
    }

    /**
     * Constructor with NodeClientConfig for configurable connection behavior.
     *
     * @param socketAddress the socket address to connect to
     * @param clientBootstrap the Netty bootstrap
     * @param config the connection configuration
     * @param handshakeAgent the handshake agent
     * @param agents the protocol agents
     */
    public Session(SocketAddress socketAddress, Bootstrap clientBootstrap, NodeClientConfig config,
                   HandshakeAgent handshakeAgent, Agent[] agents) {
        this(() -> socketAddress, clientBootstrap, config, handshakeAgent, agents);
    }

    /**
     * Constructor with default configuration (for backward compatibility).
     *
     * @param socketAddress the socket address to connect to
     * @param clientBootstrap the Netty bootstrap
     * @param handshakeAgent the handshake agent
     * @param agents the protocol agents
     * @deprecated Use {@link #Session(SocketAddress, Bootstrap, NodeClientConfig, HandshakeAgent, Agent[])} instead
     */
    @Deprecated
    public Session(SocketAddress socketAddress, Bootstrap clientBootstrap, HandshakeAgent handshakeAgent,
                   Agent[] agents) {
        this(socketAddress, clientBootstrap, NodeClientConfig.defaultConfig(), handshakeAgent, agents);
    }

    public void setSessionListener(SessionListener sessionListener) {
        if (this.sessionListener != null)
            throw new RuntimeException("SessionListener is already there. Can't set another SessionListener");

        this.sessionListener = sessionListener;
    }

    public Disposable start() throws InterruptedException {
        //Create a new connectFuture
        ChannelFuture connectFuture = null;
        long retryCyclesUsed = 0;
        long attempts = 0;

        while (connectFuture == null) {
            if (disposed.get())
                throw new IllegalStateException("Session disposed during connection");
            Exception lastFailure = null;
            List<SocketAddress> socketAddresses = null;

            try {
                socketAddresses = socketAddressProvider.get();
                if (socketAddresses == null || socketAddresses.isEmpty()) {
                    throw new IllegalStateException("No socket addresses available for connection");
                }
            } catch (Exception e) {
                lastFailure = e;
                logAddressResolutionFailure(e);
            }

            if (socketAddresses != null) {
                for (int i = 0; i < socketAddresses.size() && connectFuture == null; i++) {
                    SocketAddress socketAddress = socketAddresses.get(i);
                    try {
                        attempts++;
                        if (showConnectionLog())
                            log.info("Connecting to {}{} (attempt {}, candidate {}/{}, max retries: {})",
                                    socketAddress, localBindLogSuffix(), attempts, i + 1,
                                    socketAddresses.size(), config.getMaxRetryAttempts());
                        connectFuture = connectAndSync(socketAddress);
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (Exception e) {
                        lastFailure = e;
                        logConnectionFailure(socketAddress, e);
                    }
                }
            }

            if (connectFuture == null) {
                if (!shouldRetry(retryCyclesUsed)) {
                    logConnectionCycleFailure("Connection failed after exhausting socket address candidates",
                            lastFailure);
                    throwConnectionFailure(lastFailure);
                }

                retryCyclesUsed++;
                Thread.sleep(config.getInitialRetryDelayMs());
                if (lastFailure != null)
                    log.warn("Connection cycle failed. Retrying after {} ms: {}", config.getInitialRetryDelayMs(),
                            lastFailure.toString());
                else
                    log.debug("Trying to reconnect !!!");
            }
        }

        if (!attach(connectFuture.channel())) {
            connectFuture.channel().close();
            throw new IllegalStateException("Session disposed during connection");
        }

        connectFuture.addListeners((ChannelFuture cf) -> {
            if (cf.isSuccess()) {
                if (showConnectionLog())
                    log.info("Connection established");
                if (sessionListener != null)
                    sessionListener.connected();
                //Listen to the channel closing
                var closeFuture = cf.channel().closeFuture();
                closeFuture.addListeners((ChannelFuture closeFut) -> {
                    if (log.isDebugEnabled())
                        log.warn("Channel closed !!!");
                    if (sessionListener != null)
                        sessionListener.disconnected();
                });

            } else {
                log.error("Connection failed");

                if (sessionListener != null)
                    sessionListener.disconnected();
            }
        });

        handshake();
        return this;
    }

    private synchronized boolean attach(Channel channel) {
        if (disposed.get())
            return false;
        handshakeAgent.reset();
        for (Agent agent: agents) {
            agent.disconnected();
            agent.reset();
        }

        activeChannel = channel;
        attachedAtNanos = System.nanoTime();

        handshakeAgent.setChannel(activeChannel);
        for (Agent agent: agents) {
            agent.setChannel(activeChannel);
        }
        return true;
    }

    /**
     * Call this to end the session
     */
    @Override
    public void dispose() {
        Channel closing;
        synchronized (this) {
            if (disposed.getAndSet(true))
                return;
            closing = activeChannel;
        }
        if (showConnectionLog())
            log.info("Disposing the session !!!");
        try {
            if (closing == null || closing.eventLoop().inEventLoop()) {
                detachAgents(closing);
            } else {
                // Serialize shutdown with incoming responses, just like a peer close. Wait for query
                // waiters and disconnect callbacks before allowing the client to reuse its agents.
                Future<?> detached;
                try {
                    detached = closing.eventLoop().submit(() -> detachAgents(closing));
                } catch (RejectedExecutionException e) {
                    // A concurrent shutdown may have already terminated the loop.
                    detachAgents(closing);
                    return;
                }
                detached.syncUninterruptibly();
            }
        } finally {
            if (closing != null) {
                ChannelFuture closed = closing.close();
                if (!closing.eventLoop().inEventLoop())
                    closed.syncUninterruptibly();
            }
        }
    }

    private void detachAgents(Channel closing) {
        detachingThread = Thread.currentThread();
        try {
            if (closing != null) {
                handshakeAgent.setChannel(null);
                for (Agent agent: agents)
                    agent.setChannel(null);
            }
            for (Agent agent: agents)
                agent.disconnected();
        } finally {
            detachingThread = null;
            agentsDetached.complete(null);
        }
    }

    CompletableFuture<Void> whenAgentsDetached(Runnable action) {
        return agentsDetached.thenRun(action);
    }

    void checkRestartAllowed() {
        Channel channel = activeChannel;
        // attach() also delivers onDisconnect, under this session's monitor before the channel is set.
        if (Thread.holdsLock(this) || Thread.currentThread() == detachingThread
                || (channel != null && channel.eventLoop().inEventLoop()))
            throw new IllegalStateException("Restart the client from outside its event loop and disconnect callbacks");
    }

    public void disableReconnection() {
        shouldReconnect.set(false);
    }

    public boolean shouldReconnect() {
        return shouldReconnect.get();
    }

    /** Whether both sessions belong to the same {@code start()}: one is a reconnect that followed the other. */
    boolean sharesReconnectsWith(Session other) {
        return shouldReconnect == other.shouldReconnect;
    }

    /**
     * Whether this session was itself a reconnect and closed within the retry delay. The first reconnect after a
     * start or after a lasting session is immediate.
     */
    boolean isShortLivedReplacement() {
        return replacement
                && System.nanoTime() - attachedAtNanos < TimeUnit.MILLISECONDS.toNanos(config.getInitialRetryDelayMs());
    }

    /** Whether this reconnect attempt lost its connection and a later attempt takes over. */
    private boolean isSuperseded() {
        return replacement && disposed.get() && shouldReconnect.get();
    }

    private boolean shouldRetry(long retriesUsed) {
        if (!shouldReconnect.get())
            return false;

        int maxRetryAttempts = config.getMaxRetryAttempts();
        return maxRetryAttempts == Integer.MAX_VALUE || retriesUsed < maxRetryAttempts;
    }

    private void throwConnectionFailure(Exception failure) throws InterruptedException {
        if (failure == null)
            throw new IllegalStateException("Connection failed");

        if (failure instanceof InterruptedException)
            throw (InterruptedException) failure;

        if (failure instanceof RuntimeException)
            throw (RuntimeException) failure;

        throw new RuntimeException(failure);
    }

    private void logConnectionFailure(SocketAddress socketAddress, Exception failure) {
        if (log.isDebugEnabled()) {
            log.warn("Connection failed for {}", socketAddress, failure);
        } else {
            log.warn("Connection failed for {}: {}", socketAddress, failure.toString());
        }
    }

    private ChannelFuture connectAndSync(SocketAddress remoteAddress) throws InterruptedException {
        SocketAddress localAddress = localBindAddress();
        if (localAddress != null) {
            try {
                return clientBootstrap.connect(remoteAddress, localAddress).sync();
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                if (!ConnectionPolicy.fallsBackToEphemeral(config, e)) {
                    throw e;
                }
                log.warn("Local bind {} failed for {}; retrying with OS-assigned source port: {}",
                        localAddress, remoteAddress, e.toString());
                return clientBootstrap.connect(remoteAddress).sync();
            }
        }
        return clientBootstrap.connect(remoteAddress).sync();
    }

    private SocketAddress localBindAddress() {
        return ConnectionPolicy.localBindAddress(config);
    }

    private String localBindLogSuffix() {
        SocketAddress localAddress = localBindAddress();
        return localAddress != null ? " from " + localAddress : "";
    }

    private void logAddressResolutionFailure(Exception failure) {
        if (log.isDebugEnabled()) {
            log.warn("Address resolution failed", failure);
        } else {
            log.warn("Address resolution failed: {}", failure.toString());
        }
    }

    private void logConnectionCycleFailure(String message, Exception failure) {
        if (failure == null) {
            log.error(message);
        } else {
            log.error(message, failure);
        }
    }

    public void handshake() {
        //Handshake First
        while (!handshakeAgent.isDone()) {
            // Only the caller of start() waits for whichever connection completes the shared handshake. A reconnect
            // attempt ends with its own connection, else every failed one would leave a thread polling here.
            if (isSuperseded())
                return;
            // Only a deliberate end (shutdown or retire disable reconnection first) ends the wait: a session the peer
            // closed is disposed on the way to a reconnect, whose handshake completes the shared agent.
            if (disposed.get() && !shouldReconnect.get())
                throw new IllegalStateException("Session disposed before the handshake completed");
            requireAppOnlyConnection();
            if (!disposed.get() && handshakeAgent.hasAgency())
                handshakeAgent.sendNextMessage();
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }

        if (isSuperseded())
            return;
        requireAppOnlyConnection();
        if (handshakeAgent.isAppOnly() && !handshakeAgent.isHandshakeSuccessful()) {
            throw new IllegalStateException("App-only handshake was refused or invalid");
        }
        if (log.isDebugEnabled())
            log.debug("Handshake successful");
    }

    private void requireAppOnlyConnection() {
        // A reconnect attempt whose channel closed is about to be disposed and superseded. Failing it here would
        // race that and could end the reconnects.
        if (replacement && shouldReconnect.get())
            return;
        if (handshakeAgent.isAppOnly() && !handshakeAgent.isChannelActive()) {
            throw new IllegalStateException("App-only connection closed before successful handshake");
        }
    }

    private boolean showConnectionLog() {
        return config.isEnableConnectionLogging() &&
                (log.isDebugEnabled() || (handshakeAgent != null && !handshakeAgent.isSuppressConnectionInfoLog()));
    }
}
