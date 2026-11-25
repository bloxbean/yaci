package com.bloxbean.cardano.yaci.core.protocol.leiosfetch;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoClientInboundHandler;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoRequestDataEncoder;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoStreamingByteToMessageDecoder;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.Segment;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2NVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosProtocolConstants;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leios.serializers.LeiosCborUtil;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockRequest;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PipelinedLeiosFetchAgent} on a real event loop (Netty's local transport): requests submitted from other
 * threads hop onto the connection's loop, are written in one order, and each reply completes its own request.
 */
class PipelinedLeiosFetchAgentThreadingTest {

    @Test
    void requestsFromManyThreadsAreMatchedToTheirOwnReplies() throws Exception {
        EventLoopGroup group = new DefaultEventLoopGroup(2);
        LocalAddress address = new LocalAddress("leios-fetch-" + System.nanoTime());
        ExecutorService callers = Executors.newFixedThreadPool(4);
        Channel server = null;
        Channel client = null;
        try {
            server = new ServerBootstrap().group(group).channel(LocalServerChannel.class)
                    .childHandler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(LocalChannel ch) {
                            ch.pipeline().addLast(new EchoSlotPeer());
                        }
                    }).bind(address).sync().channel();

            PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(8, 1_000_000);
            HandshakeAgent handshake = new HandshakeAgent(N2NVersionTableConstant.v11AndAbove(164));
            client = new Bootstrap().group(group).channel(LocalChannel.class)
                    .handler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(LocalChannel ch) {
                            ch.pipeline().addLast(new MiniProtoRequestDataEncoder(),
                                    new MiniProtoStreamingByteToMessageDecoder(agent),
                                    new MiniProtoClientInboundHandler(handshake, new Agent[]{agent}));
                        }
                    }).connect(address).sync().channel();
            handshake.setChannel(client);
            agent.setChannel(client);
            agent.setProtocolVersion(new AcceptVersion(15, new N2NVersionData(164, false, 0, false)));

            int requests = 200;
            List<CompletableFuture<LeiosRawCbor>> replies = Collections.synchronizedList(new ArrayList<>());
            List<Integer> slots = Collections.synchronizedList(new ArrayList<>());
            CountDownLatch submitted = new CountDownLatch(requests);
            for (int i = 0; i < requests; i++) {
                int slot = i;
                callers.execute(() -> {
                    synchronized (replies) { //keeps each future next to its slot
                        replies.add(agent.fetchBlock(new LeiosPoint(slot, new byte[32]), 100));
                        slots.add(slot);
                    }
                    submitted.countDown();
                });
            }
            assertTrue(submitted.await(10, TimeUnit.SECONDS));
            CompletableFuture.allOf(replies.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);

            for (int i = 0; i < requests; i++)
                assertArrayEquals(slotReply(slots.get(i)).getCbor(), replies.get(i).join().getCbor());
            assertEquals(8, agent.getMaxDepthReached());
        } finally {
            callers.shutdownNow();
            if (client != null)
                client.close().sync();
            if (server != null)
                server.close().sync();
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    private static LeiosRawCbor slotReply(long slot) {
        Array array = new Array();
        array.add(new UnsignedInteger(slot));
        return LeiosCborUtil.toRawCbor(array);
    }

    /** A peer that answers each EB request, in order, with the requested slot. One mux frame per write. */
    private static final class EchoSlotPeer extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ByteBuf in = (ByteBuf) msg;
            try {
                while (in.isReadable()) {
                    Segment segment = Segment.deserialize(in);
                    if (segment.getProtocol() != LeiosProtocolConstants.LEIOS_FETCH_PROTOCOL_ID)
                        continue;
                    MsgLeiosBlockRequest request =
                            (MsgLeiosBlockRequest) LeiosFetchStateBase.deserialize(segment.getPayload());
                    byte[] reply = new MsgLeiosBlock(slotReply(request.getPoint().getSlot())).serialize();
                    ctx.writeAndFlush(Unpooled.buffer().writeInt(0)
                            .writeShort(LeiosProtocolConstants.LEIOS_FETCH_PROTOCOL_ID | 0x8000)
                            .writeShort(reply.length).writeBytes(reply));
                }
            } finally {
                in.release();
            }
        }
    }
}
