package com.bloxbean.cardano.yaci.core.protocol.leiosfetch;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoClientInboundHandler;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoRequestDataEncoder;
import com.bloxbean.cardano.yaci.core.network.handlers.MiniProtoStreamingByteToMessageDecoder;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.Segment;
import com.bloxbean.cardano.yaci.core.protocol.StallClock;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2NVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.Reason;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosProtocolConstants;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosTxBitmap;
import com.bloxbean.cardano.yaci.core.protocol.leios.serializers.LeiosCborUtil;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent.TxsBatch;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockRequest;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxsRequest;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PipelinedLeiosFetchAgent} (ADR 0018 D3) on Yaci's real client pipeline: the mux encoder, decoder and inbound
 * handler, with a real {@link HandshakeAgent} wired to the agent as {@code NodeClient} wires it. The test plays the
 * peer: it reads the mux frames the agent writes and feeds reply frames in.
 */
class PipelinedLeiosFetchAgentTest {
    private static final long MAGIC = 164;
    private final List<Connection> connections = new ArrayList<>();

    @AfterEach
    void releaseChannels() {
        connections.forEach(connection -> connection.channel.finishAndReleaseAll());
    }

    // --- handshake gate ---

    @Test
    void writesNothingUntilARequestIsSubmitted() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connect(agent);
        connection.acceptHandshake(15);

        assertTrue(agent.isReady());
        assertEquals(List.of(), connection.requestsWritten());
    }

    @Test
    void writesNothingBeforeTheHandshakeIsAccepted() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connect(agent);

        CompletableFuture<LeiosRawCbor> block = agent.fetchBlock(point(1), 100);
        assertFalse(agent.isReady());
        assertEquals(List.of(), connection.requestsWritten());
        assertEquals(1, agent.getWaitingCount());

        connection.acceptHandshake(15);
        List<Message> written = connection.requestsWritten();
        assertEquals(1, written.size());
        assertInstanceOf(MsgLeiosBlockRequest.class, written.get(0));
        assertFalse(block.isDone());
    }

    @Test
    void versionBeforeV15NeverWritesAndFailsRequests() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connect(agent);
        CompletableFuture<LeiosRawCbor> before = agent.fetchBlock(point(1), 100);

        connection.acceptHandshake(14);
        CompletableFuture<LeiosRawCbor> after = agent.fetchBlock(point(2), 100);

        assertFalse(agent.isReady());
        assertEquals(List.of(), connection.requestsWritten());
        assertFalse(aborted(before).wasWritten());
        assertFalse(aborted(after).wasWritten());
        assertTrue(connection.channel.isActive(), "the main connection is left alone");
    }

    @Test
    void appLayerVersionNeverWrites() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connect(agent, N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC));
        connection.acceptHandshake(N2NVersionTableConstant.PROTOCOL_V100);

        CompletableFuture<LeiosRawCbor> block = agent.fetchBlock(point(1), 100);

        assertFalse(agent.isReady());
        assertEquals(List.of(), connection.requestsWritten());
        assertTrue(aborted(block).getMessage().contains("app-layer"));
    }

    @Test
    void newConnectionWaitsForItsOwnHandshake() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection first = connect(agent);
        first.acceptHandshake(15);
        CompletableFuture<LeiosRawCbor> lost = agent.fetchBlock(point(1), 100);
        assertEquals(1, first.requestsWritten().size());

        first.channel.close();
        Connection second = connect(agent);
        CompletableFuture<LeiosRawCbor> next = agent.fetchBlock(point(2), 100);

        assertTrue(aborted(lost).wasWritten());
        assertEquals(List.of(), second.requestsWritten(), "the agent still holds V15 from the first handshake");
        second.acceptHandshake(15);
        assertEquals(1, second.requestsWritten().size());
        assertFalse(next.isDone());
    }

    // --- FIFO and caps ---

    @Test
    void repliesCompleteRequestsInFifoOrder() throws Exception {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connected(agent);

        CompletableFuture<LeiosRawCbor> block = agent.fetchBlock(point(1), 100);
        List<CompletableFuture<LeiosRawCbor>> txs = agent.fetchBlockTxs(point(1),
                List.of(new TxsBatch(LeiosTxBitmap.firstN(2), 50), new TxsBatch(LeiosTxBitmap.fromIndices(2), 50)));

        List<Message> written = connection.requestsWritten();
        assertEquals(3, written.size());
        assertInstanceOf(MsgLeiosBlockRequest.class, written.get(0));
        assertEquals(LeiosTxBitmap.firstN(2), ((MsgLeiosBlockTxsRequest) written.get(1)).getBitmap());
        assertEquals(LeiosTxBitmap.fromIndices(2), ((MsgLeiosBlockTxsRequest) written.get(2)).getBitmap());

        connection.reply(blockReply(10));
        connection.reply(txsReply(11));
        connection.reply(txsReply(12));

        assertArrayEquals(raw(10).getCbor(), block.get().getCbor());
        assertArrayEquals(raw(11).getCbor(), txs.get(0).get().getCbor());
        assertArrayEquals(raw(12).getCbor(), txs.get(1).get().getCbor());
        assertEquals(0, agent.getInFlightCount());
        assertEquals(0, agent.getInFlightBytes());
    }

    @Test
    void ebThenAllItsBatchesFromTheReplyCallback() throws Exception {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connected(agent);
        List<CompletableFuture<LeiosRawCbor>> batches = new ArrayList<>();

        agent.fetchBlock(point(1), 100).thenAccept(eb -> batches.addAll(agent.fetchBlockTxs(point(1), List.of(
                new TxsBatch(LeiosTxBitmap.firstN(64), 500), new TxsBatch(LeiosTxBitmap.fromIndices(64), 500),
                new TxsBatch(LeiosTxBitmap.fromIndices(65), 500)))));
        assertEquals(1, connection.requestsWritten().size());

        connection.reply(blockReply(1));
        List<Message> written = connection.requestsWritten();
        assertEquals(3, written.size(), "every batch is written as soon as the EB arrives");
        written.forEach(message -> assertInstanceOf(MsgLeiosBlockTxsRequest.class, message));

        connection.reply(txsReply(2));
        connection.reply(txsReply(3));
        connection.reply(txsReply(4));
        assertArrayEquals(raw(4).getCbor(), batches.get(2).get().getCbor());
    }

    @Test
    void countCapLimitsRequestsInFlight() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(3, 1_000_000);
        Connection connection = connected(agent);

        for (int i = 0; i < 5; i++)
            agent.fetchBlock(point(i), 10);

        assertEquals(3, connection.requestsWritten().size());
        assertEquals(3, agent.getInFlightCount());
        assertEquals(2, agent.getWaitingCount());

        connection.reply(blockReply(1));
        assertEquals(1, connection.requestsWritten().size());
        assertEquals(3, agent.getInFlightCount());
        assertEquals(3, agent.getMaxDepthReached());
    }

    @Test
    void byteCapLimitsExpectedReplyBytes() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(150, 1_000);
        Connection connection = connected(agent);

        agent.fetchBlock(point(1), 400);
        agent.fetchBlock(point(2), 400);
        agent.fetchBlock(point(3), 400);

        assertEquals(2, connection.requestsWritten().size());
        assertEquals(800, agent.getInFlightBytes());

        connection.reply(blockReply(1));
        assertEquals(1, connection.requestsWritten().size());
        assertEquals(800, agent.getInFlightBytes());
    }

    @Test
    void oversizedRequestIsWrittenAloneAndProgresses() throws Exception {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(150, 1_000);
        Connection connection = connected(agent);

        CompletableFuture<LeiosRawCbor> big = agent.fetchBlock(point(1), 5_000);
        agent.fetchBlock(point(2), 10);

        assertEquals(1, connection.requestsWritten().size(), "an empty FIFO always admits one request");
        assertEquals(5_000, agent.getInFlightBytes());

        connection.reply(blockReply(1));
        assertTrue(big.isDone());
        assertEquals(1, connection.requestsWritten().size());
    }

    @Test
    void maxDepthReachedIsTrackedAndCanBeReset() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(150, 1_000_000);
        Connection connection = connected(agent);

        for (int i = 0; i < 7; i++)
            agent.fetchBlock(point(i), 10);
        for (int i = 0; i < 7; i++)
            connection.reply(blockReply(i));
        agent.fetchBlock(point(8), 10);

        assertEquals(7, agent.getMaxDepthReached());
        agent.resetMaxDepthReached();
        assertEquals(0, agent.getMaxDepthReached());
        agent.fetchBlock(point(9), 10);
        assertEquals(2, agent.getMaxDepthReached());
    }

    // --- abort ---

    @Test
    void mismatchedReplyAbortsAndClosesTheConnection() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connected(agent);
        CompletableFuture<LeiosRawCbor> block = agent.fetchBlock(point(1), 100);
        CompletableFuture<LeiosRawCbor> next = agent.fetchBlock(point(2), 100);

        connection.reply(txsReply(1));

        assertTrue(aborted(block).wasWritten());
        assertTrue(aborted(next).wasWritten());
        assertTrue(aborted(block).getMessage().contains("MsgLeiosBlockTxs"));
        assertFalse(connection.channel.isActive());
    }

    @Test
    void replyWithNothingInFlightAborts() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connected(agent);

        connection.reply(blockReply(1));

        assertFalse(connection.channel.isActive());
        assertFalse(aborted(agent.fetchBlock(point(1), 100)).wasWritten());
    }

    @Test
    void undecodableReplyAborts() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connected(agent);
        CompletableFuture<LeiosRawCbor> block = agent.fetchBlock(point(1), 100);

        connection.replyBytes(new byte[]{(byte) 0x82, 0x18, 99, 0x00}); //[99, 0]: no such LeiosFetch message

        assertTrue(aborted(block).getMessage().contains("undecodable"));
        assertFalse(connection.channel.isActive());
    }

    @Test
    void abortMarksTheGenerationTerminalBeforeFailingFutures() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connected(agent);
        AtomicBoolean readyInCallback = new AtomicBoolean(true);
        AtomicReference<CompletableFuture<LeiosRawCbor>> retry = new AtomicReference<>();
        agent.fetchBlock(point(1), 100).whenComplete((eb, error) -> {
            readyInCallback.set(agent.isReady());
            retry.set(agent.fetchBlock(point(1), 100)); //a caller retrying at once
        });
        assertEquals(1, connection.requestsWritten().size());

        agent.abort("test");

        assertFalse(readyInCallback.get());
        assertFalse(aborted(retry.get()).wasWritten());
        assertEquals(List.of(), connection.requestsWritten());
    }

    @Test
    void lateReplyAfterAbortIsDrainedAndDiscarded() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        HeldClose heldClose = new HeldClose();
        Connection connection = connected(agent, heldClose);
        CompletableFuture<LeiosRawCbor> first = agent.fetchBlock(point(1), 300);
        agent.fetchBlock(point(2), 200);
        connection.requestsWritten();

        agent.abort("watchdog");
        assertTrue(heldClose.requested, "abort closes the connection");
        assertEquals(2, agent.getInFlightCount(), "written requests keep their credit after the abort");
        assertEquals(500, agent.getInFlightBytes());

        connection.reply(blockReply(1)); //already on its way when the abort happened
        assertTrue(aborted(first).wasWritten(), "the late reply does not complete the failed future");
        assertEquals(1, agent.getInFlightCount());
        assertEquals(200, agent.getInFlightBytes());

        connection.reply(txsReply(2)); //even a mismatch is only drained now
        assertEquals(0, agent.getInFlightCount());
        assertEquals(List.of(), connection.requestsWritten());
    }

    @Test
    void lateReplyOfAnEarlierConnectionNeverCompletesANewRequest() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        HeldClose heldClose = new HeldClose();
        Connection first = connected(agent, heldClose);
        agent.fetchBlock(point(1), 100);
        agent.abort("test");

        Connection second = connected(agent);
        CompletableFuture<LeiosRawCbor> next = agent.fetchBlock(point(2), 100);
        assertEquals(1, second.requestsWritten().size());

        first.reply(blockReply(1)); //the first channel never closed: its reply still reaches the pipeline

        assertFalse(next.isDone());
        assertEquals(1, agent.getInFlightCount());
        second.reply(blockReply(2));
        assertTrue(next.isDone());
    }

    // --- abandoned requests and their credit ---

    @Test
    void abandonedWrittenRequestKeepsItsCreditUntilItsReplyIsDrained() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(150, 1_000);
        Connection connection = connected(agent);
        CompletableFuture<LeiosRawCbor> abandoned = agent.fetchBlock(point(1), 800);
        CompletableFuture<LeiosRawCbor> waiting = agent.fetchBlock(point(2), 800);
        assertEquals(1, connection.requestsWritten().size());

        abandoned.cancel(false);
        assertEquals(800, agent.getInFlightBytes(), "a written request cannot be taken back");
        assertEquals(List.of(), connection.requestsWritten());

        connection.reply(blockReply(1));
        assertTrue(abandoned.isCancelled());
        assertTrue(connection.channel.isActive(), "the abandoned reply was drained, not a mismatch");
        assertEquals(1, connection.requestsWritten().size());
        assertFalse(waiting.isDone());
    }

    @Test
    void abandonedWrittenRequestKeepsItsCreditUntilTheConnectionCloses() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(150, 1_000);
        Connection connection = connected(agent);
        agent.fetchBlock(point(1), 800).cancel(false);
        connection.requestsWritten();
        assertEquals(800, agent.getInFlightBytes());

        connection.channel.close();

        assertEquals(0, agent.getInFlightCount());
        assertEquals(0, agent.getInFlightBytes());
    }

    @Test
    void requestGivenUpBeforeItIsWrittenIsNeverWritten() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(1, 1_000);
        Connection connection = connected(agent);
        agent.fetchBlock(point(1), 10);
        agent.fetchBlock(point(2), 10).cancel(false);
        agent.fetchBlock(point(3), 10);
        connection.requestsWritten();

        connection.reply(blockReply(1));

        List<Message> written = connection.requestsWritten();
        assertEquals(1, written.size());
        assertEquals(point(3), ((MsgLeiosBlockRequest) written.get(0)).getPoint());
    }

    // --- stall clock ---

    @Test
    void stallClockRunsWhileRequestsAreOutstandingAndOnlyLeiosFetchBytesResetIt() throws Exception {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connected(agent);
        StallClock clock = agent.getStallClock();
        assertFalse(clock.isArmed());

        agent.fetchBlock(point(1), 100);
        assertTrue(clock.isArmed());
        long armedAt = clock.lastProgressNanos();

        Thread.sleep(2);
        connection.channel.writeInbound(frame(8, new byte[]{(byte) 0x82, 0x00, 0x01})); //KeepAlive bytes
        assertEquals(armedAt, clock.lastProgressNanos(), "bytes of another protocol are not progress");

        byte[] reply = blockReply(1).serialize();
        connection.replyBytes(Arrays.copyOf(reply, 3)); //the first part of a reply still arriving
        long partAt = clock.lastProgressNanos();
        assertTrue(partAt > armedAt);
        assertTrue(clock.isArmed());

        connection.replyBytes(Arrays.copyOfRange(reply, 3, reply.length));
        assertFalse(clock.isArmed(), "nothing outstanding any more");
    }

    // --- helpers ---

    private static LeiosFetchAbortedException aborted(CompletableFuture<LeiosRawCbor> future) {
        assertTrue(future.isCompletedExceptionally(), "expected the request to have failed");
        ExecutionException error = org.junit.jupiter.api.Assertions.assertThrows(ExecutionException.class,
                future::get);
        return assertInstanceOf(LeiosFetchAbortedException.class, error.getCause());
    }

    private Connection connected(PipelinedLeiosFetchAgent agent, ChannelOutboundHandlerAdapter... extra) {
        Connection connection = connect(agent, N2NVersionTableConstant.v11AndAbove(MAGIC), extra);
        connection.acceptHandshake(15);
        return connection;
    }

    private Connection connect(PipelinedLeiosFetchAgent agent) {
        return connect(agent, N2NVersionTableConstant.v11AndAbove(MAGIC));
    }

    private Connection connect(PipelinedLeiosFetchAgent agent,
                               com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable versions,
                               ChannelOutboundHandlerAdapter... extra) {
        Connection connection = new Connection(agent, versions, extra);
        connections.add(connection);
        return connection;
    }

    private static MsgLeiosBlock blockReply(int seed) {
        return new MsgLeiosBlock(raw(seed));
    }

    private static MsgLeiosBlockTxs txsReply(int seed) {
        return new MsgLeiosBlockTxs(raw(seed));
    }

    private static LeiosRawCbor raw(int seed) {
        Array array = new Array();
        array.add(new UnsignedInteger(seed));
        array.add(new UnsignedInteger(seed + 1L));
        return LeiosCborUtil.toRawCbor(array);
    }

    private static LeiosPoint point(int seed) {
        byte[] hash = new byte[LeiosPoint.EB_HASH_LENGTH];
        Arrays.fill(hash, (byte) seed);
        return new LeiosPoint(100 + seed, hash);
    }

    /** A mux frame from the responder. */
    private static ByteBuf frame(int protocol, byte[] payload) {
        return Unpooled.buffer(8 + payload.length).writeInt(0).writeShort(protocol | 0x8000)
                .writeShort(payload.length).writeBytes(payload);
    }

    /** One connection: an embedded channel with Yaci's client pipeline, its handshake agent and the agent. */
    private static final class Connection {
        final EmbeddedChannel channel;
        final HandshakeAgent handshake;

        Connection(PipelinedLeiosFetchAgent agent,
                   com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable versions,
                   ChannelOutboundHandlerAdapter... extra) {
            handshake = new HandshakeAgent(versions);
            handshake.addListener(new HandshakeAgentListener() { //as NodeClient wires its agents
                @Override
                public void handshakeOk() {
                    agent.setProtocolVersion(handshake.getProtocolVersion());
                }

                @Override
                public void handshakeError(Reason reason) {
                    agent.setProtocolVersion(handshake.getProtocolVersion());
                }
            });
            channel = new EmbeddedChannel();
            channel.pipeline().addLast(extra);
            channel.pipeline().addLast(new MiniProtoRequestDataEncoder(),
                    new MiniProtoStreamingByteToMessageDecoder(agent),
                    new MiniProtoClientInboundHandler(handshake, new Agent[]{agent}));
            handshake.setChannel(channel);
            agent.setChannel(channel); //as Session.start does, before the handshake
        }

        void acceptHandshake(long version) {
            handshake.sendRequest(handshake.buildNextMessage()); //proposed
            channel.writeInbound(frame(0, new AcceptVersion(version,
                    new N2NVersionData(MAGIC, false, 0, false)).serialize()));
        }

        void reply(Message message) {
            replyBytes(message.serialize());
        }

        void replyBytes(byte[] payload) {
            channel.writeInbound(frame(LeiosProtocolConstants.LEIOS_FETCH_PROTOCOL_ID, payload));
        }

        /** The LeiosFetch requests written since the last call. */
        List<Message> requestsWritten() {
            List<Message> requests = new ArrayList<>();
            ByteBuf out;
            while ((out = channel.readOutbound()) != null) {
                try {
                    while (out.isReadable()) {
                        Segment segment = Segment.deserialize(out);
                        if (segment.getProtocol() == LeiosProtocolConstants.LEIOS_FETCH_PROTOCOL_ID)
                            requests.add(LeiosFetchStateBase.deserialize(segment.getPayload()));
                    }
                } finally {
                    out.release();
                }
            }
            return requests;
        }
    }

    /** Holds the channel's close, as a real socket's close is not immediate: bytes already read still arrive. */
    private static final class HeldClose extends ChannelOutboundHandlerAdapter {
        boolean requested;

        @Override
        public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
            requested = true;
        }
    }
}
