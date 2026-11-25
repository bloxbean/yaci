package com.bloxbean.cardano.yaci.core.protocol.chainsync;

import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoClientInboundHandler;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoRequestDataEncoder;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoStreamingByteToMessageDecoder;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.Segment;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.IntersectFound;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.IntersectNotFound;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.RollForward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Rollbackward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.RangeChainSyncAgent;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.RangeChainSyncListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link RangeChainSyncAgent} on Yaci's client pipeline (an embedded channel): what it writes, how it counts
 * outstanding requests, and what it reports.
 */
class RangeChainSyncAgentTest {
    private static final Tip TIP = new Tip(new Point(100, "11".repeat(32)), 50);
    private static final Point P = new Point(10, "22".repeat(32));

    private RangeChainSyncAgent agent;
    private EmbeddedChannel channel;
    private final List<String> events = new ArrayList<>();

    @BeforeEach
    void setUp() {
        agent = new RangeChainSyncAgent();
        agent.addListener(new RangeChainSyncListener() {
            @Override
            public void intersectFound(Point point, Tip tip) {
                events.add("found " + point.getSlot());
            }

            @Override
            public void intersectNotFound(Tip tip) {
                events.add("notFound");
            }

            @Override
            public void rollForward(RollForward rollForward) {
                events.add("forward");
            }

            @Override
            public void rollBackward(Point point, Tip tip) {
                events.add("backward " + point.getSlot());
            }

            @Override
            public void awaitReply() {
                events.add("await");
            }
        });
        HandshakeAgent handshake = new HandshakeAgent(N2NVersionTableConstant.v4AndAbove(42));
        channel = new EmbeddedChannel();
        channel.pipeline().addLast(new MiniProtoRequestDataEncoder(), new MiniProtoStreamingByteToMessageDecoder(agent),
                new MiniProtoClientInboundHandler(handshake, new Agent[]{agent}));
        agent.setChannel(channel);
    }

    @Test
    void findIntersectThenPipelinedRequestsAreCountedUntilAnswered() {
        agent.findIntersect(P);
        assertThat(tags()).containsExactly(4);
        assertThat(agent.isIdle()).isFalse();
        assertThatThrownBy(() -> agent.findIntersect(P)).isInstanceOf(IllegalStateException.class);
        agent.requestNext(3); //ignored while the FindIntersect is out
        assertThat(tags()).isEmpty();

        reply(new IntersectFound(P, TIP).serialize());
        assertThat(agent.isIdle()).isTrue();
        agent.requestNext(3);
        assertThat(tags()).containsExactly(0, 0, 0);
        assertThat(agent.getOutstanding()).isEqualTo(3);

        reply(new Rollbackward(P, TIP).serialize());
        reply(new byte[]{(byte) 0x81, 0x01}); //MsgAwaitReply answers nothing
        assertThat(agent.getOutstanding()).isEqualTo(2);
        assertThatThrownBy(() -> agent.findIntersect(P)).isInstanceOf(IllegalStateException.class);

        assertThat(events).containsExactly("found 10", "backward 10", "await");
    }

    @Test
    void intersectNotFoundSettlesTheRequest() {
        agent.findIntersect(P);
        reply(new IntersectNotFound(TIP).serialize());
        assertThat(agent.isIdle()).isTrue();
        assertThat(events).containsExactly("notFound");
    }

    @Test
    void aNewConnectionHasNothingOutstanding() {
        agent.requestNext(5);
        assertThat(agent.getOutstanding()).isEqualTo(5);
        agent.reset();
        assertThat(agent.isIdle()).isTrue();
        agent.findIntersect(P); //allowed again
        assertThat(tags()).containsExactly(0, 0, 0, 0, 0, 4);
    }

    @Test
    void nothingIsSentOnTheConnectionsOwnSchedule() {
        agent.sendNextMessage();
        assertThat(tags()).isEmpty();
    }

    private void reply(byte[] payload) {
        ByteBuf frame = Unpooled.buffer(8 + payload.length).writeInt(0).writeShort(2 | 0x8000)
                .writeShort(payload.length).writeBytes(payload);
        channel.writeInbound(frame);
    }

    /** The ChainSync message tags written since the last call. */
    private List<Integer> tags() {
        List<Integer> tags = new ArrayList<>();
        ByteBuf out;
        while ((out = channel.readOutbound()) != null) {
            try {
                while (out.isReadable()) {
                    Segment segment = Segment.deserialize(out);
                    tags.add(segment.getPayload()[1] & 0xFF); //[tag, ...]: a 1-byte array head, then the tag
                }
            } finally {
                out.release();
            }
        }
        return tags;
    }
}
