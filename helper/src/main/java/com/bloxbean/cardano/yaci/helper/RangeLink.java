package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoClientInboundHandler;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoRequestDataEncoder;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoStreamingByteToMessageDecoder;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.RangeChainSyncAgent;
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
    static final int CONNECT_TIMEOUT_MILLIS = 30_000;

    final int generation;
    final HandshakeAgent handshake;
    final KeepAliveAgent keepAlive = new KeepAliveAgent();
    final BlockfetchAgent blockfetch = new BlockfetchAgent();
    final RangeChainSyncAgent chainSync = new RangeChainSyncAgent();
    final BlockFetchOwnership blockFetch = new BlockFetchOwnership(blockfetch);
    private final Agent<?>[] agents = {keepAlive, blockfetch, chainSync};
    private Channel channel;
    /** True once the TCP connection is up. */
    boolean connected;
    /** True from this connection's accepted handshake until it closes. */
    volatile boolean accepted;

    RangeLink(int generation, VersionTable versionTable) {
        this.generation = generation;
        this.handshake = new HandshakeAgent(versionTable);
    }

    /** Starts connecting, on {@code loop}; the returned future completes there. */
    ChannelFuture connect(EventLoop loop, SocketAddress address) {
        Bootstrap bootstrap = new Bootstrap()
                .group(loop)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MILLIS)
                .handler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new MiniProtoRequestDataEncoder(),
                                new MiniProtoStreamingByteToMessageDecoder(agents),
                                new MiniProtoClientInboundHandler(handshake, agents));
                    }
                });
        ChannelFuture future = bootstrap.connect(address);
        channel = future.channel();
        return future;
    }

    /** The TCP connection is up: attach the agents to it and propose versions, as {@code Session} does. */
    void startHandshake() {
        connected = true;
        handshake.setChannel(channel);
        for (Agent<?> agent : agents)
            agent.setChannel(channel);
        if (handshake.hasAgency())
            handshake.sendNextMessage();
    }

    /** The handshake was accepted: the agents learn the version, as {@code NodeClient} tells them. */
    void handshakeAccepted() {
        for (Agent<?> agent : agents)
            agent.setProtocolVersion(channel, handshake.getProtocolVersion());
        accepted = true;
    }

    Channel channel() {
        return channel;
    }

    /** Closes the connection, or cancels it while it is being made; its close is reported like any other. */
    void close() {
        if (channel != null)
            channel.close();
    }

    /** Any thread: a keep-alive on this connection, if it is up. */
    void sendKeepAlive(int cookie) {
        if (accepted)
            keepAlive.sendKeepAlive(cookie);
    }
}
