package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoClientInboundHandler;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoRequestDataEncoder;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoStreamingByteToMessageDecoder;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.Segment;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.messages.MsgBlock;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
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
 * {@link BlockFetchOwnership} over a real {@link BlockfetchAgent} on Yaci's client pipeline (an embedded channel):
 * operations ended by {@code BatchDone} or {@code NoBlocks} in request order, windows pipelined, anything else alone
 * (ADR 0018 D4).
 */
class BlockFetchOwnershipTest {
    private static final RangeTestBlock BLOCK = RangeTestBlock.babbage(7, 121, "99".repeat(32), 1000, 0);
    private static final RangeTestBlock NEXT = RangeTestBlock.babbage(8, 124, BLOCK.hash(), 1000, 0);
    private static final Point P = BLOCK.point();

    private BlockfetchAgent agent;
    private EmbeddedChannel channel;
    private BlockFetchOwnership ownership;
    private int disconnects;

    @BeforeEach
    void setUp() {
        agent = new BlockfetchAgent();
        channel = new EmbeddedChannel();
        channel.pipeline().addLast(new MiniProtoRequestDataEncoder(), new MiniProtoStreamingByteToMessageDecoder(agent),
                new MiniProtoClientInboundHandler(new HandshakeAgent(N2NVersionTableConstant.v4AndAbove(42)),
                        new Agent[]{agent}));
        agent.setChannel(channel);
        ownership = new BlockFetchOwnership(agent, this, () -> disconnects++);
    }

    /** Records what an operation is told. */
    private static class Recorded implements BlockFetchOwnership.Operation {
        final List<String> calls = new ArrayList<>();
        Runnable onDone = () -> {
        };

        @Override
        public void batchStarted() {
            calls.add("started");
        }

        @Override
        public void block(RangeBlock block) {
            calls.add("block " + block.header().blockNo());
        }

        @Override
        public void parsingError(BlockParseRuntimeException e) {
            calls.add("parsingError");
        }

        @Override
        public void done() {
            calls.add("done");
            onDone.run();
        }

        @Override
        public void noBlocks() {
            calls.add("noBlocks");
        }
    }

    @Test
    void noBlocksEndsTheOperationAndResetsTheCursorForTheNext() {
        Recorded anchor = new Recorded();
        ownership.begin(BlockFetchOwnership.Purpose.ANCHOR, P, P, anchor);
        assertThat(requestsWritten()).isEqualTo(1);
        reply(0x81, 0x03); //NoBlocks
        assertThat(anchor.calls).containsExactly("noBlocks");
        assertThat(ownership.purpose()).isNull();

        agent.sendNextMessage(); //today's agent would repeat the range here: its cursor is reset
        assertThat(requestsWritten()).isZero();

        Recorded next = new Recorded(); //a valid public fetch after a failed internal one
        ownership.begin(BlockFetchOwnership.Purpose.D4C, P, P, next);
        assertThat(requestsWritten()).isEqualTo(1);
        reply(0x81, 0x02);
        replyBytes(new MsgBlock(BLOCK.blockBytes()).serialize());
        reply(0x81, 0x05);
        assertThat(next.calls).containsExactly("started", "block 7", "done");
        assertThat(anchor.calls).containsExactly("noBlocks");
    }

    @Test
    void onlyWindowsArePipelined() {
        ownership.begin(BlockFetchOwnership.Purpose.WINDOW, P, P, new Recorded());
        assertThatThrownBy(() -> ownership.begin(BlockFetchOwnership.Purpose.ANCHOR, P, P, new Recorded()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ownership.begin(BlockFetchOwnership.Purpose.D4C, P, P, new Recorded()))
                .isInstanceOf(IllegalStateException.class);
        ownership.begin(BlockFetchOwnership.Purpose.WINDOW, P, P, new Recorded());
        assertThat(ownership.inFlight()).isEqualTo(2);
        assertThat(requestsWritten()).as("both requests went out at once").isEqualTo(2);

        BlockFetchOwnership other = new BlockFetchOwnership(new BlockfetchAgent(), this, () -> {
        });
        other.begin(BlockFetchOwnership.Purpose.ANCHOR, P, P, new Recorded());
        assertThatThrownBy(() -> other.begin(BlockFetchOwnership.Purpose.WINDOW, P, P, new Recorded()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void pipelinedWindowsAreAnsweredInRequestOrder() {
        Recorded first = new Recorded();
        Recorded second = new Recorded();
        ownership.begin(BlockFetchOwnership.Purpose.WINDOW, P, P, first);
        ownership.begin(BlockFetchOwnership.Purpose.WINDOW, NEXT.point(), NEXT.point(), second);
        reply(0x81, 0x02);
        replyBytes(new MsgBlock(BLOCK.blockBytes()).serialize());
        reply(0x81, 0x05);
        reply(0x81, 0x02);
        replyBytes(new MsgBlock(NEXT.blockBytes()).serialize());
        reply(0x81, 0x05);
        assertThat(first.calls).containsExactly("started", "block 7", "done");
        assertThat(second.calls).containsExactly("started", "block 8", "done");
        assertThat(ownership.inFlight()).isZero();
    }

    @Test
    void aBlockCarriesItsSizeAsSent() {
        List<Integer> sizes = new ArrayList<>();
        ownership.begin(BlockFetchOwnership.Purpose.WINDOW, P, P, new Recorded() {
            @Override
            public void block(RangeBlock block) {
                sizes.add(block.size());
            }
        });
        reply(0x81, 0x02);
        replyBytes(new MsgBlock(BLOCK.blockBytes()).serialize());
        assertThat(sizes).containsExactly(BLOCK.blockBytes().length);
    }

    @Test
    void theNextOperationMayBeginFromInsideTheEndOfTheLast() {
        Recorded first = new Recorded();
        Recorded second = new Recorded();
        first.onDone = () -> ownership.begin(BlockFetchOwnership.Purpose.WINDOW, P, P, second);
        ownership.begin(BlockFetchOwnership.Purpose.ANCHOR, P, P, first);
        requestsWritten();
        reply(0x81, 0x02);
        replyBytes(new MsgBlock(BLOCK.blockBytes()).serialize());
        reply(0x81, 0x05);
        assertThat(requestsWritten()).as("the second request went out").isEqualTo(1);
        assertThat(ownership.purpose()).isEqualTo(BlockFetchOwnership.Purpose.WINDOW);
    }

    @Test
    void anAbandonedOperationHearsNothingMore() {
        Recorded window = new Recorded();
        ownership.begin(BlockFetchOwnership.Purpose.WINDOW, P, P, window);
        reply(0x81, 0x02);
        ownership.abandon();
        replyBytes(new MsgBlock(BLOCK.blockBytes()).serialize());
        reply(0x81, 0x05);
        assertThat(window.calls).containsExactly("started");
    }

    @Test
    void repliesToAbandonedRequestsNeverReachALaterOperation() {
        Recorded first = new Recorded();
        Recorded second = new Recorded();
        ownership.begin(BlockFetchOwnership.Purpose.WINDOW, P, P, first);
        ownership.begin(BlockFetchOwnership.Purpose.WINDOW, P, P, second);
        reply(0x81, 0x02);
        ownership.abandon(); //both: the first is being answered, the second not yet
        assertThat(ownership.inFlight()).isZero();
        Recorded later = new Recorded();
        ownership.begin(BlockFetchOwnership.Purpose.D4C, NEXT.point(), NEXT.point(), later);
        replyBytes(new MsgBlock(BLOCK.blockBytes()).serialize());
        reply(0x81, 0x05); //the first's end
        reply(0x81, 0x03); //the second's: NoBlocks
        assertThat(later.calls).isEmpty();
        reply(0x81, 0x02);
        replyBytes(new MsgBlock(NEXT.blockBytes()).serialize());
        reply(0x81, 0x05);
        assertThat(first.calls).containsExactly("started");
        assertThat(second.calls).isEmpty();
        assertThat(later.calls).containsExactly("started", "block 8", "done");
    }

    @Test
    void aNewConnectionStartsWithNothingOutstanding() {
        Recorded window = new Recorded();
        ownership.begin(BlockFetchOwnership.Purpose.WINDOW, P, P, window);
        ownership.abandon();
        agent.disconnected(); //a connection start or close: the abandoned request will never be answered
        Recorded next = new Recorded();
        ownership.begin(BlockFetchOwnership.Purpose.ANCHOR, P, P, next);
        reply(0x81, 0x02);
        replyBytes(new MsgBlock(BLOCK.blockBytes()).serialize());
        reply(0x81, 0x05);
        assertThat(next.calls).containsExactly("started", "block 7", "done");
        assertThat(window.calls).isEmpty();
    }

    @Test
    void aParseErrorGoesToTheOwnerAndDisconnectsToTheConnectionsOwner() {
        Recorded window = new Recorded();
        ownership.begin(BlockFetchOwnership.Purpose.WINDOW, P, P, window);
        reply(0x81, 0x02);
        replyBytes(new MsgBlock(new byte[]{(byte) 0x82, 0x06, 0x01}).serialize());
        assertThat(window.calls).containsExactly("started", "parsingError");

        agent.disconnected();
        assertThat(disconnects).isEqualTo(1);
    }

    private void reply(int... bytes) {
        byte[] payload = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++)
            payload[i] = (byte) bytes[i];
        replyBytes(payload);
    }

    private void replyBytes(byte[] payload) {
        ByteBuf frame = Unpooled.buffer(8 + payload.length).writeInt(0).writeShort(3 | 0x8000)
                .writeShort(payload.length).writeBytes(payload);
        channel.writeInbound(frame);
    }

    /** The number of BlockFetch requests written since the last call. */
    private int requestsWritten() {
        int count = 0;
        ByteBuf out;
        while ((out = channel.readOutbound()) != null) {
            try {
                while (out.isReadable()) {
                    Segment.deserialize(out);
                    count++;
                }
            } finally {
                out.release();
            }
        }
        return count;
    }
}
