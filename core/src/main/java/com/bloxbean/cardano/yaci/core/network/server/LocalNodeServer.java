package com.bloxbean.cardano.yaci.core.network.server;

import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2c.LocalChainSyncServerAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
import com.bloxbean.cardano.yaci.core.protocol.localstate.LocalStateQueryServerAgent;
import com.bloxbean.cardano.yaci.core.protocol.localtx.LocalTxSubmissionServerAgent;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.LocalTxMonitorServerAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.util.OSUtil;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollServerDomainSocketChannel;
import io.netty.channel.kqueue.KQueueEventLoopGroup;
import io.netty.channel.kqueue.KQueueServerDomainSocketChannel;
import io.netty.channel.unix.DomainSocketAddress;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.ConnectException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * A node-to-client (local) server on a Unix domain socket, the counterpart of cardano-node's {@code node.socket}.
 * A client such as Ogmios connects, negotiates an N2C version (V17 to V23) and then talks the local mini-protocols.
 * <p>
 * Unlike {@link NodeServer}, an instance keeps its own sessions, {@link #start()} returns once the socket is bound,
 * and an idle connection is never disconnected.
 */
@Slf4j
public class LocalNodeServer {
    private final Path socketPath;
    private final VersionTable versionTable;
    private final Supplier<List<Agent<?>>> agentsPerConnection;
    private final Map<Channel, NodeServerSession> sessions = new ConcurrentHashMap<>();

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;
    private boolean socketBound;

    public LocalNodeServer(Path socketPath, long networkMagic, N2CProviders providers) {
        this(socketPath, networkMagic, agents(Objects.requireNonNull(providers, "providers")));
    }

    /** One set of server agents per connection, for the providers given; a null provider leaves its protocol out. */
    private static Supplier<List<Agent<?>>> agents(N2CProviders providers) {
        return () -> {
            List<Agent<?>> agents = new ArrayList<>();
            if (providers.state() != null) {
                agents.add(new LocalStateQueryServerAgent(providers.state(), providers.providerExecutor()));
            }
            if (providers.txSubmission() != null) {
                agents.add(new LocalTxSubmissionServerAgent(providers.txSubmission(), providers.providerExecutor()));
            }
            if (providers.txMonitor() != null) {
                agents.add(new LocalTxMonitorServerAgent(providers.txMonitor(), providers.providerExecutor()));
            }
            if (providers.chain() != null) {
                agents.add(new LocalChainSyncServerAgent(providers.chain()));
            }
            return agents;
        };
    }

    /**
     * @param agentsPerConnection called once per accepted connection for that connection's agents; agents hold
     *                            per-connection protocol state, so each call must return new instances
     */
    public LocalNodeServer(Path socketPath, long networkMagic, Supplier<List<Agent<?>>> agentsPerConnection) {
        this.socketPath = Objects.requireNonNull(socketPath, "socketPath").toAbsolutePath();
        this.versionTable = N2CVersionTableConstant.v17ToV23(networkMagic);
        this.agentsPerConnection = Objects.requireNonNull(agentsPerConnection, "agentsPerConnection");
    }

    /**
     * Binds the socket and returns; connections are served on the server's own threads.
     *
     * @throws IllegalStateException if the server is already started, if the path holds something other than a
     *                               stale socket, or if the bind fails (the cause is the bind's error); a failed
     *                               start leaves no threads behind
     */
    public synchronized void start() {
        if (serverChannel != null) {
            throw new IllegalStateException("LocalNodeServer is already started on " + socketPath);
        }
        removeStaleSocket();

        boolean mac = OSUtil.getOperatingSystem() == OSUtil.OS.MAC;
        bossGroup = mac ? new KQueueEventLoopGroup(1) : new EpollEventLoopGroup(1);
        workerGroup = mac ? new KQueueEventLoopGroup() : new EpollEventLoopGroup();
        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap.group(bossGroup, workerGroup)
                    .channel(mac ? KQueueServerDomainSocketChannel.class : EpollServerDomainSocketChannel.class)
                    .option(ChannelOption.SO_BACKLOG, 128)
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            try {
                                NodeServerSession session = new NodeServerSession(
                                        ch, versionTable, agentsPerConnection.get(), false, sessions::remove);
                                sessions.put(ch, session);
                                ch.closeFuture().addListener(f -> sessions.remove(ch));
                            } catch (Exception e) {
                                log.error("Error creating N2C session", e);
                                ch.close();
                            }
                        }
                    });
            ChannelFuture bound = bootstrap.bind(new DomainSocketAddress(socketPath.toFile())).syncUninterruptibly();
            serverChannel = bound.channel();
            socketBound = true;
            log.info("LocalNodeServer listening on {}", socketPath);
        } catch (Exception e) {
            // Netty rethrows a failed bind's IOException (NativeIoException) unchecked, so catch Exception, not
            // RuntimeException; the groups' threads are not daemons and would outlive the failed start
            releaseGroups();
            throw new IllegalStateException("Cannot bind the N2C socket " + socketPath + ": " + e, e);
        }
    }

    /** Closes every connection and the listener, and unlinks the socket file. Safe to call more than once. */
    public synchronized void shutdown() {
        for (NodeServerSession session : sessions.values()) {
            session.close();
        }
        if (serverChannel != null) {
            serverChannel.close().awaitUninterruptibly();
            serverChannel = null;
        }
        releaseGroups();
        sessions.clear();
        if (socketBound) {
            socketBound = false;
            try {
                Files.deleteIfExists(socketPath);
            } catch (IOException e) {
                log.warn("Could not remove the socket file {}: {}", socketPath, e.toString());
            }
        }
    }

    /**
     * Tells every connection that the chain has changed, so a local chain-sync client parked at the tip gets its
     * next block or rollback. Call it after each block is stored and after each rollback. It only posts work to the
     * connections' event loops, so the caller may hold a lock that its {@code ChainState} reads need.
     */
    public void notifyNewDataAvailable() {
        for (NodeServerSession session : sessions.values()) {
            if (!session.isReadyForProtocolMessages()) {
                continue;
            }
            for (Agent<?> agent : session.getAgents()) {
                try {
                    agent.onNewDataAvailable();
                } catch (RuntimeException e) {
                    log.warn("Error notifying {} about new data: {}", agent.getClass().getSimpleName(), e.toString());
                }
            }
        }
    }

    public int activeConnections() {
        return sessions.size();
    }

    private void releaseGroups() {
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 2, java.util.concurrent.TimeUnit.SECONDS).awaitUninterruptibly();
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 2, java.util.concurrent.TimeUnit.SECONDS).awaitUninterruptibly();
            workerGroup = null;
        }
    }

    private static boolean isOther(Path path) {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot inspect " + path + ": " + e, e);
        }
    }

    /**
     * A previous run that was killed leaves its socket file behind, and bind fails on it. Delete it only if it is
     * a socket nobody answers on; never a regular file or directory, and never the socket of a live server.
     */
    private void removeStaleSocket() {
        if (!Files.exists(socketPath, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!isOther(socketPath)) {
            throw new IllegalStateException("Refusing to use " + socketPath
                    + " as the N2C socket: it exists and is not a socket");
        }
        try (SocketChannel probe = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            probe.connect(UnixDomainSocketAddress.of(socketPath));
            throw new IllegalStateException("Refusing to replace " + socketPath
                    + ": another server is listening on it");
        } catch (ConnectException _) {
            log.info("Removing stale socket {}", socketPath);
            try {
                Files.delete(socketPath);
            } catch (IOException e) {
                throw new IllegalStateException("Cannot remove the stale socket " + socketPath + ": " + e, e);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Refusing to replace " + socketPath
                    + ": it is not a socket that refuses connections (" + e + ")", e);
        }
    }
}
