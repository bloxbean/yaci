package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoClientInboundHandler;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoRequestDataEncoder;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoStreamingByteToMessageDecoder;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.StallClock;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.RangeChainSyncAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
import com.bloxbean.cardano.yaci.core.protocol.keepalive.KeepAliveAgent;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.concurrent.ScheduledFuture;

import java.net.SocketAddress;

/**
 * One physical connection of a windowed start (ADR 0018 D3 generations): its own channel and agents, and the
 * BlockFetch ownership over them, registered on the start's pinned event loop (D1). A retired connection's late events
 * name a link that is no longer current, and are ignored; nothing of it reaches a later connection.
 * <p>
 * It never reconnects on its own: {@link StartConnection} decides whether and when a new link is opened. Every method
 * runs on the start's loop, except {@link #sendKeepAlive}.
 */
final class RangeLink {
    final int generation;
    private static final int CHAIN_SYNC_PROTOCOL = 2;
    private static final int BLOCK_FETCH_PROTOCOL = 3;
    final HandshakeAgent handshake;
    final KeepAliveAgent keepAlive = new KeepAliveAgent();
    final BlockfetchAgent blockfetch = new BlockfetchAgent();
    final RangeChainSyncAgent chainSync = new RangeChainSyncAgent();
    /** LeiosFetch on this connection (ADR 0018 D3): used only once its handshake accepted V15 or later. */
    final PipelinedLeiosFetchAgent leiosFetch;
    final BlockFetchOwnership blockFetch = new BlockFetchOwnership(blockfetch);
    /** The range's ChainSync stall clock (ADR 0018 D3): armed while a header or intersection request is unanswered. */
    final StallClock chainSyncClock = new StallClock();
    private final Agent<?>[] agents;
    private Channel channel;
    private ScheduledFuture<?> handshakeTimeout;
    /** The connection cycle this link belongs to, and its candidate: a pre-accept close moves on to the next. */
    private StartConnection.Addresses addresses;
    private int index;
    /** True from this connection's accepted handshake until it closes. */
    volatile boolean accepted;

    RangeLink(int generation, VersionTable versionTable) {
        this(generation, versionTable, PipelinedLeiosFetchAgent.DEFAULT_MAX_IN_FLIGHT,
                PipelinedLeiosFetchAgent.DEFAULT_MAX_IN_FLIGHT_BYTES);
    }

    RangeLink(int generation, VersionTable versionTable, int leiosFetchMaxInFlight, long leiosFetchMaxInFlightBytes) {
        this.generation = generation;
        this.handshake = new HandshakeAgent(versionTable);
        this.leiosFetch = new PipelinedLeiosFetchAgent(leiosFetchMaxInFlight, leiosFetchMaxInFlightBytes);
        this.agents = new Agent<?>[]{keepAlive, blockfetch, chainSync, leiosFetch};
    }

    void placeInCycle(StartConnection.Addresses addresses, int index) {
        this.addresses = addresses;
        this.index = index;
    }

    StartConnection.Addresses addresses() {
        return addresses;
    }

    int index() {
        return index;
    }

    SocketAddress remote() {
        return addresses.candidates().get(index);
    }

    /** Starts connecting to {@code remote}, from {@code local} if not null, on {@code loop}. */
    ChannelFuture connect(EventLoop loop, SocketAddress remote, SocketAddress local, int timeoutMillis) {
        Bootstrap bootstrap = new Bootstrap()
                .group(loop)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, timeoutMillis)
                .handler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new MiniProtoRequestDataEncoder(),
                                new MiniProtoStreamingByteToMessageDecoder(RangeLink.this::segmentReceived, agents),
                                new MiniProtoClientInboundHandler(handshake, agents));
                    }
                });
        if (local != null)
            bootstrap.option(ChannelOption.SO_REUSEADDR, true);
        ChannelFuture future = local != null ? bootstrap.connect(remote, local) : bootstrap.connect(remote);
        channel = future.channel();
        return future;
    }

    /**
     * A responder's segment for {@code protocol} arrived (D3): progress for the BlockFetch and ChainSync stall clocks,
     * also while one large message is still arriving. Their messages still disarm them. On the connection's loop.
     */
    private void segmentReceived(int protocol) {
        long now = System.nanoTime();
        if (protocol == BLOCK_FETCH_PROTOCOL)
            blockFetch.clock.bytesReceived(now);
        else if (protocol == CHAIN_SYNC_PROTOCOL)
            chainSyncClock.bytesReceived(now);
    }

    /** The TCP connection is up: attach the agents to it and propose versions, as {@code Session} does. */
    void startHandshake() {
        handshake.setChannel(channel);
        for (Agent<?> agent : agents)
            agent.setChannel(channel);
        if (handshake.hasAgency())
            handshake.sendNextMessage();
    }

    void armHandshakeTimeout(ScheduledFuture<?> timeout) {
        handshakeTimeout = timeout;
    }

    void cancelHandshakeTimeout() {
        if (handshakeTimeout != null)
            handshakeTimeout.cancel(false);
        handshakeTimeout = null;
    }

    /** The handshake was accepted: the agents learn the version, as {@code NodeClient} tells them. */
    void handshakeAccepted() {
        for (Agent<?> agent : agents)
            agent.setProtocolVersion(channel, handshake.getProtocolVersion());
        accepted = true;
    }

    boolean isRegistered() {
        return channel != null && channel.isRegistered();
    }

    ChannelFuture closeFuture() {
        return channel.closeFuture();
    }

    /** Closes the connection, or cancels it while it is being made; a registered one reports its close. */
    void close() {
        if (channel == null)
            return;
        try {
            channel.close();
        } catch (RuntimeException e) {
            //a channel that never registered has nothing to close
        }
    }

    /** A listener's exception from a callback of this connection: its channel's error handling, as today. */
    void fireExceptionCaught(Throwable e) {
        if (channel != null)
            channel.pipeline().fireExceptionCaught(e);
    }

    Channel channel() {
        return channel;
    }

    /** Any thread: a keep-alive on this connection, if it is up. */
    void sendKeepAlive(int cookie) {
        if (accepted)
            keepAlive.sendKeepAlive(cookie);
    }
}
