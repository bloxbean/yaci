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
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.OldN2CVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.Reason;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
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
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
    void aWrittenRequestGivenUpSettlesItsCreditOnlyWhenItsReplyIsDrained() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connect(agent);
        connection.acceptHandshake(15);
        List<Long> settled = new ArrayList<>();
        CompletableFuture<LeiosRawCbor> block = agent.fetchBlock(point(1), 700, settled::add);
        assertEquals(1, connection.requestsWritten().size());

        block.cancel(false); //the caller gave up: the request is written and cannot be taken back
        assertEquals(List.of(), settled, "still held on the connection");
        connection.reply(blockReply(1)); //drained and discarded

        assertEquals(List.of(700L), settled);
    }

    @Test
    void writtenRequestsSettleWhenTheConnectionClosesAndUnwrittenOnesAtOnce() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(1, 1_000_000);
        Connection connection = connect(agent);
        connection.acceptHandshake(15);
        List<Long> settled = new ArrayList<>();
        agent.fetchBlock(point(1), 100, settled::add); //written
        CompletableFuture<LeiosRawCbor> waiting = agent.fetchBlock(point(2), 200, settled::add); //behind the cap
        waiting.cancel(false);
        assertEquals(List.of(), settled, "skipped only when the writer reaches it");

        connection.channel.close();

        assertEquals(java.util.Set.of(100L, 200L), new java.util.HashSet<>(settled));
        assertEquals(2, settled.size(), "each once");
    }

    @Test
    void requestsWithNoConnectionSettleAtOnce() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        List<Long> settled = new ArrayList<>();
        agent.fetchBlockTxs(point(1), List.of(new PipelinedLeiosFetchAgent.TxsBatch(
                LeiosTxBitmap.fromIndices(new int[]{0}), 50)), settled::add);
        assertEquals(List.of(50L), settled);
    }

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

    @Test
    void aRequestItsCallerNoLongerWantsIsNeverWrittenAndSettlesOnce() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(1, 1_000);
        Connection connection = connected(agent);
        java.util.concurrent.atomic.AtomicBoolean wanted = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger settled = new java.util.concurrent.atomic.AtomicInteger();
        agent.fetchBlock(point(1), 10);
        var second = agent.fetchBlock(point(2), 10, bytes -> settled.incrementAndGet(), wanted::get);
        agent.fetchBlock(point(3), 10);
        connection.requestsWritten();
        wanted.set(false); //its attempt was given up while it waited behind the cap (ADR 0018 S5, C20)

        connection.reply(blockReply(1));

        List<Message> written = connection.requestsWritten();
        assertEquals(1, written.size());
        assertEquals(point(3), ((MsgLeiosBlockRequest) written.get(0)).getPoint());
        assertTrue(second.isCompletedExceptionally());
        assertEquals(1, settled.get());
    }

    @Test
    void aWantedCheckThatEndsTheGenerationDoesNotGetItsRequestWritten() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(1, 1_000);
        Connection connection = connected(agent);
        agent.fetchBlock(point(1), 10);
        connection.requestsWritten();
        var second = agent.fetchBlock(point(2), 10, null, () -> {
            agent.shutdown(); //re-entrant: ends the generation, which settles this request as unwritten
            return true;
        });

        connection.reply(blockReply(1));

        assertEquals(0, connection.requestsWritten().size(), "Codex F35: not written after it was settled");
        assertTrue(second.isCompletedExceptionally());
    }

    @Test
    void aWantedCheckThrowingAnErrorCountsAsUnwantedAndTheNextRequestGoesOut() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(1, 1_000);
        Connection connection = connected(agent);
        java.util.concurrent.atomic.AtomicInteger settled = new java.util.concurrent.atomic.AtomicInteger();
        var first = agent.fetchBlock(point(1), 10, bytes -> settled.incrementAndGet(), () -> {
            throw new AssertionError("a check that fails");
        });
        agent.fetchBlock(point(2), 10);

        List<Message> written = connection.requestsWritten();
        assertEquals(1, written.size(), "Codex F38: the FIFO does not wedge");
        assertEquals(point(2), ((MsgLeiosBlockRequest) written.get(0)).getPoint());
        assertTrue(first.isCompletedExceptionally());
        assertEquals(1, settled.get());
    }

    @Test
    void anUnwantedHeadOverTheCapsDoesNotHoldBackASmallerRequest() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(3, 100);
        Connection connection = connected(agent);
        java.util.concurrent.atomic.AtomicBoolean wanted = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger settled = new java.util.concurrent.atomic.AtomicInteger();
        agent.fetchBlock(point(1), 80);
        var b = agent.fetchBlock(point(2), 30, bytes -> settled.incrementAndGet(), wanted::get); //over the cap
        assertEquals(1, connection.requestsWritten().size());
        wanted.set(false); //given up while it waits

        agent.fetchBlock(point(3), 10);

        List<Message> written = connection.requestsWritten();
        assertEquals(1, written.size(), "Codex F47: C fits beside A");
        assertEquals(point(3), ((MsgLeiosBlockRequest) written.get(0)).getPoint());
        assertTrue(b.isCompletedExceptionally());
        assertEquals(1, settled.get());
    }

    @Test
    void aSettleHookThrowingAnErrorStopsNeitherTheReplyNorTheNextWrite() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(1, 1_000);
        Connection connection = connected(agent);
        var first = agent.fetchBlock(point(1), 10, bytes -> {
            throw new AssertionError("a hook that throws an Error");
        });
        agent.fetchBlock(point(2), 10);
        connection.requestsWritten();

        connection.reply(blockReply(1));

        assertTrue(first.isDone() && !first.isCompletedExceptionally());
        assertEquals(1, connection.requestsWritten().size());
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

    // --- generations: connection replaced or detached ---

    @Test
    void replyOfAConnectionReplacedWhileTheReplyIsDecodedIsDropped() {
        HookedAgent agent = new HookedAgent();
        Connection first = connected(agent);
        CompletableFuture<LeiosRawCbor> lost = agent.fetchBlock(point(1), 100);
        first.requestsWritten();
        AtomicReference<Connection> second = new AtomicReference<>();
        AtomicReference<CompletableFuture<LeiosRawCbor>> next = new AtomicReference<>();
        //the handler has checked that the reply's channel is the agent's; the reconnect happens before it is decoded
        agent.beforeDecode = () -> {
            second.set(connected(agent));
            next.set(agent.fetchBlock(point(2), 100));
        };

        first.reply(blockReply(1));

        assertEquals(1, second.get().requestsWritten().size());
        assertFalse(next.get().isDone(), "the first connection's reply must not complete the second's request");
        assertEquals(1, agent.getInFlightCount());
        assertTrue(aborted(lost).wasWritten());
        second.get().reply(blockReply(2));
        assertArrayEquals(raw(2).getCbor(), next.get().join().getCbor());
    }

    @Test
    void handshakeOfAConnectionReplacedWhileItIsProcessedDoesNotOpenTheNewGate() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        HookedHandshakeAgent handshake = new HookedHandshakeAgent(N2NVersionTableConstant.v11AndAbove(MAGIC));
        wired(handshake, agent);
        Connection first = connect(agent, handshake);
        AtomicReference<Connection> second = new AtomicReference<>();
        //the handler has checked the handshake's channel; the reconnect happens before the accept is processed
        handshake.beforeDecode = () -> second.set(connect(agent, handshake));

        first.acceptHandshake(15);
        CompletableFuture<LeiosRawCbor> block = agent.fetchBlock(point(1), 100);

        assertFalse(agent.isReady(), "the first connection's handshake must not open the second's gate");
        assertEquals(List.of(), second.get().requestsWritten());
        assertFalse(block.isDone());
        second.get().acceptHandshake(15);
        assertEquals(1, second.get().requestsWritten().size());
    }

    @Test
    void replacedConnectionFailsItsRequests() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(1, 1_000);
        Connection first = connected(agent);
        CompletableFuture<LeiosRawCbor> written = agent.fetchBlock(point(1), 10);
        CompletableFuture<LeiosRawCbor> waiting = agent.fetchBlock(point(2), 10);
        assertEquals(1, first.requestsWritten().size());

        connect(agent); //setChannel(new) without an abort or a close

        assertTrue(aborted(written).wasWritten());
        assertFalse(aborted(waiting).wasWritten());
        assertEquals("Replaced by a new connection", aborted(written).getMessage());
        assertTrue(first.channel.isActive(), "the old connection is its owner's to close");
    }

    @Test
    void detachedConnectionAdmitsNothing() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connected(agent);
        CompletableFuture<LeiosRawCbor> written = agent.fetchBlock(point(1), 100);
        connection.requestsWritten();

        agent.setChannel(null); //Session.dispose detaches, then closes
        CompletableFuture<LeiosRawCbor> after = agent.fetchBlock(point(2), 100);
        connection.channel.close();

        assertEquals("Detached from the connection", aborted(written).getMessage());
        assertFalse(aborted(after).wasWritten());
        assertEquals(List.of(), connection.requestsWritten());
        assertFalse(agent.isReady());
        assertEquals(0, agent.getInFlightCount());
    }

    @Test
    void requestWithNoConnectionFailsAtOnce() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();

        assertEquals("No connection", aborted(agent.fetchBlock(point(1), 100)).getMessage());
    }

    @Test
    void requestOnAShutDownEventLoopFailsAtOnce() throws Exception {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        DefaultEventLoopGroup group = new DefaultEventLoopGroup(1);
        LocalChannel channel = new LocalChannel();
        group.register(channel).sync();
        agent.setChannel(channel);
        group.shutdownGracefully(0, 0, TimeUnit.SECONDS).sync();

        assertFalse(aborted(agent.fetchBlock(point(1), 100)).wasWritten());
    }

    // --- shutdown and re-entrant failure callbacks ---

    @Test
    void shutdownFailsPendingRequestsLeavesTheConnectionAndDrainsLateReplies() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(1, 1_000);
        Connection connection = connected(agent);
        CompletableFuture<LeiosRawCbor> written = agent.fetchBlock(point(1), 10);
        CompletableFuture<LeiosRawCbor> waiting = agent.fetchBlock(point(2), 10);
        connection.requestsWritten();

        agent.shutdown();

        assertTrue(aborted(written).wasWritten());
        assertFalse(aborted(waiting).wasWritten());
        assertTrue(connection.channel.isActive());
        assertFalse(aborted(agent.fetchBlock(point(3), 10)).wasWritten());
        assertEquals(1, agent.getInFlightCount());
        connection.reply(blockReply(1));
        assertEquals(0, agent.getInFlightCount(), "the late reply was drained");
        assertEquals(List.of(), connection.requestsWritten());
        assertTrue(connection.channel.isActive());
    }

    @Test
    void writtenRequestFailsEvenIfAFailureCallbackClosesTheConnection() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(1, 1_000);
        Connection connection = connected(agent);
        CompletableFuture<LeiosRawCbor> written = agent.fetchBlock(point(1), 10);
        CompletableFuture<LeiosRawCbor> waiting = agent.fetchBlock(point(2), 10);
        waiting.whenComplete((result, error) -> connection.channel.close()); //clears the FIFO, re-entrantly

        agent.shutdown();

        assertFalse(connection.channel.isActive());
        assertTrue(aborted(written).wasWritten());
    }

    @Test
    void refusedHandshakeFailsQueuedRequestsWithoutWriting() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connect(agent);
        CompletableFuture<LeiosRawCbor> block = agent.fetchBlock(point(1), 100);

        agent.setProtocolVersion(connection.channel, null);

        assertTrue(aborted(block).getMessage().contains("no version"));
        assertEquals(List.of(), connection.requestsWritten());
    }

    @Test
    void handshakeWithoutNodeToNodeVersionDataFailsQueuedRequestsWithoutWriting() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connect(agent);
        CompletableFuture<LeiosRawCbor> block = agent.fetchBlock(point(1), 100);

        agent.setProtocolVersion(connection.channel, new AcceptVersion(15, new OldN2CVersionData(MAGIC)));

        assertTrue(aborted(block).getMessage().contains("node-to-node"));
        assertEquals(List.of(), connection.requestsWritten());
    }

    @Test
    void emptyBitmapIsRejected() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        connected(agent);

        assertThrows(IllegalArgumentException.class, () -> agent.fetchBlockTxs(point(1),
                List.of(new TxsBatch(LeiosTxBitmap.empty(), 10))));
    }

    @Test
    void byteCapDoesNotOverflow() {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(150, Long.MAX_VALUE);
        Connection connection = connected(agent);

        agent.fetchBlock(point(1), Long.MAX_VALUE - 10);
        agent.fetchBlock(point(2), 100);

        assertEquals(1, connection.requestsWritten().size());
        assertEquals(1, agent.getWaitingCount());
    }

    @Test
    void stallClockDisarmsWhenDrainedAndRearmsOnTheNextWrite() throws Exception {
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent();
        Connection connection = connected(agent);
        StallClock clock = agent.getStallClock();

        agent.fetchBlock(point(1), 100).cancel(false); //abandoned: the clock runs until its reply is drained
        long firstArmed = clock.lastProgressNanos();
        assertTrue(clock.isArmed());
        connection.reply(blockReply(1));
        assertFalse(clock.isArmed());

        Thread.sleep(2);
        agent.fetchBlock(point(2), 100);
        assertTrue(clock.isArmed());
        assertTrue(clock.lastProgressNanos() > firstArmed, "re-armed at the new write");
        long armed = clock.lastProgressNanos();
        agent.fetchBlock(point(3), 100);
        assertEquals(armed, clock.lastProgressNanos(), "a write while armed is not progress");

        connection.channel.close();
        assertFalse(clock.isArmed());
    }

    // --- helpers ---

    private static LeiosFetchAbortedException aborted(CompletableFuture<LeiosRawCbor> future) {
        assertTrue(future.isCompletedExceptionally(), "expected the request to have failed");
        ExecutionException error = assertThrows(ExecutionException.class, future::get);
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

    private Connection connect(PipelinedLeiosFetchAgent agent, VersionTable versions,
                               ChannelOutboundHandlerAdapter... extra) {
        return connect(agent, wired(new HandshakeAgent(versions), agent), extra);
    }

    /** A new connection that shares {@code handshake}, as reconnects of one NodeClient do. */
    private Connection connect(PipelinedLeiosFetchAgent agent, HandshakeAgent handshake,
                               ChannelOutboundHandlerAdapter... extra) {
        Connection connection = new Connection(agent, handshake, extra);
        connections.add(connection);
        return connection;
    }

    /** Passes handshake results to the agent as NodeClient does, with the channel they arrived on. */
    private static HandshakeAgent wired(HandshakeAgent handshake, PipelinedLeiosFetchAgent agent) {
        handshake.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
                agent.setProtocolVersion(handshake.getResponseChannel(), handshake.getProtocolVersion());
            }

            @Override
            public void handshakeError(Reason reason) {
                agent.setProtocolVersion(handshake.getResponseChannel(), handshake.getProtocolVersion());
            }
        });
        return handshake;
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

        Connection(PipelinedLeiosFetchAgent agent, HandshakeAgent handshake, ChannelOutboundHandlerAdapter... extra) {
            this.handshake = handshake;
            channel = new EmbeddedChannel();
            channel.pipeline().addLast(extra);
            channel.pipeline().addLast(new MiniProtoRequestDataEncoder(),
                    new MiniProtoStreamingByteToMessageDecoder(agent),
                    new MiniProtoClientInboundHandler(handshake, new Agent[]{agent}));
            handshake.setChannel(channel);
            agent.setChannel(channel); //as Session.start does, before the handshake
        }

        void acceptHandshake(long version) {
            handshake.reset();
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

    /** An agent with a hook between the handler's channel check and the reply's dispatch. */
    private static final class HookedAgent extends PipelinedLeiosFetchAgent {
        Runnable beforeDecode;

        @Override
        public Message deserializeResponse(byte[] bytes) {
            Runnable hook = beforeDecode;
            beforeDecode = null;
            if (hook != null)
                hook.run();
            return super.deserializeResponse(bytes);
        }
    }

    /** A handshake agent with a hook between the handler's channel check and the response's processing. */
    private static final class HookedHandshakeAgent extends HandshakeAgent {
        Runnable beforeDecode;

        HookedHandshakeAgent(VersionTable versions) {
            super(versions);
        }

        @Override
        public Message deserializeResponse(byte[] bytes) {
            Runnable hook = beforeDecode;
            beforeDecode = null;
            if (hook != null)
                hook.run();
            return super.deserializeResponse(bytes);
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
