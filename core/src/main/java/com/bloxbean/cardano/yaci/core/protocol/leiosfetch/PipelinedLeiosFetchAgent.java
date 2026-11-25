package com.bloxbean.cardano.yaci.core.protocol.leiosfetch;

import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.StallClock;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosProtocolConstants;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosTxBitmap;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockRequest;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxsRequest;
import io.netty.channel.Channel;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * LeiosFetch on the main connection, pipelined like the Haskell client {@code leiosFetchClientPeerPipelined}
 * (ADR 0018 D3).
 * <ul>
 *   <li><b>Requests.</b> Each request gets its own future. Requests are written in the order submitted, while at most
 *       {@code maxInFlight} requests and {@code maxInFlightBytes} of expected reply bytes are outstanding (defaults
 *       150 and 5 MB, Haskell's limits). One request is always allowed. Replies match requests in FIFO order.</li>
 *   <li><b>Per EB.</b> {@link #fetchBlock} requests the EB. When it arrives, {@link #fetchBlockTxs} requests all its
 *       transaction batches at once.</li>
 *   <li><b>Generations.</b> Each connection the agent is attached to ({@link #setChannel}) gets its own
 *       {@link LeiosFetchGeneration}: its FIFO, writes, readiness and abort. A reply never completes a request of
 *       another connection (I-Generation).</li>
 *   <li><b>Handshake gate.</b> Nothing is written before the current connection's handshake has accepted N2N V15 or
 *       later, not app-layer (ADR 0016 D4a's rule), and nothing until a request is submitted. A peer that does not run
 *       LeiosFetch never sees protocol 19.</li>
 *   <li><b>Stalls.</b> {@link #getStallClock()} tells a watchdog how long the peer has made no LeiosFetch progress
 *       while requests are outstanding.</li>
 * </ul>
 * Threading (ADR 0018 D1, I-NoWait): a generation's state is touched only on its connection's event loop, and nothing
 * here blocks. Public methods may be called from any thread; they hop onto the loop. A future completes on the loop,
 * so a caller must not block on it there.
 */
@Slf4j
public class PipelinedLeiosFetchAgent extends Agent<LeiosFetchAgentListener> implements LeiosFetchSegmentObserver {
    public static final int DEFAULT_MAX_IN_FLIGHT = 150;
    public static final long DEFAULT_MAX_IN_FLIGHT_BYTES = 5L * 1024 * 1024;

    /** One transactions request of an EB: the transactions it selects, and the bytes they add up to. */
    public record TxsBatch(LeiosTxBitmap bitmap, long expectedBytes) {
    }

    private final int maxInFlight;
    private final long maxInFlightBytes;
    /** The generation of the connection the agent is attached to; null before the first. */
    private volatile LeiosFetchGeneration current;
    private volatile int maxDepthReached;

    public PipelinedLeiosFetchAgent() {
        this(DEFAULT_MAX_IN_FLIGHT, DEFAULT_MAX_IN_FLIGHT_BYTES);
    }

    /**
     * @param maxInFlight      the most requests written and not yet answered
     * @param maxInFlightBytes the most expected reply bytes of those requests; one request is always allowed
     */
    public PipelinedLeiosFetchAgent(int maxInFlight, long maxInFlightBytes) {
        super(true);
        if (maxInFlight < 1)
            throw new IllegalArgumentException("maxInFlight must be at least 1, was " + maxInFlight);
        if (maxInFlightBytes < 1)
            throw new IllegalArgumentException("maxInFlightBytes must be at least 1, was " + maxInFlightBytes);
        this.maxInFlight = maxInFlight;
        this.maxInFlightBytes = maxInFlightBytes;
        this.currentState = LeiosFetchState.StIdle;
    }

    /**
     * Requests an endorser block.
     *
     * @param expectedBytes the reply bytes expected, counted against the byte cap until the reply is drained
     * @return the EB's bytes as received; fails with {@link LeiosFetchAbortedException} if the connection generation
     * ends first
     */
    public CompletableFuture<LeiosRawCbor> fetchBlock(LeiosPoint point, long expectedBytes) {
        return submit(List.of(new LeiosFetchRequest(new MsgLeiosBlockRequest(point), expectedBytes))).get(0);
    }

    /**
     * Requests all the transaction batches of one EB at once. They join the queue together and are written in order.
     *
     * @return one future per batch, in batch order, each completing with that batch's transaction list as received
     */
    public List<CompletableFuture<LeiosRawCbor>> fetchBlockTxs(LeiosPoint point, List<TxsBatch> batches) {
        List<LeiosFetchRequest> requests = new ArrayList<>(batches.size());
        for (TxsBatch batch : batches) {
            if (batch.bitmap().isEmpty())
                throw new IllegalArgumentException("An empty transactions bitmap requests nothing");
            requests.add(new LeiosFetchRequest(new MsgLeiosBlockTxsRequest(point, batch.bitmap()),
                    batch.expectedBytes()));
        }
        return submit(requests);
    }

    /**
     * Aborts the current generation and closes its connection, for example when a watchdog finds it stalled. Every
     * pending request fails; the connection's owner reconnects as after any other close.
     */
    public void abort(String reason) {
        LeiosFetchGeneration generation = current;
        if (generation != null)
            generation.runOnLoop(() -> generation.abort(reason));
    }

    /** Starts a new generation for a new connection; the previous one, if still live, ends. */
    @Override
    public synchronized void setChannel(Channel channel) {
        LeiosFetchGeneration previous = current;
        super.setChannel(channel);
        if (channel == null || (previous != null && previous.channel == channel))
            return; //detached (Session.dispose): the generation ends when its channel closes
        LeiosFetchGeneration next = new LeiosFetchGeneration(this, channel, maxInFlight, maxInFlightBytes);
        current = next;
        channel.closeFuture().addListener(closed -> next.runOnLoop(next::closed));
        if (previous != null)
            previous.runOnLoop(() -> previous.end("Replaced by a new connection", false));
    }

    /** The handshake of the current connection completed (null: it failed); opens or closes the gate. */
    @Override
    public void setProtocolVersion(AcceptVersion version) {
        super.setProtocolVersion(version);
        LeiosFetchGeneration generation = current;
        if (generation != null)
            generation.runOnLoop(() -> generation.handshakeDone(version));
    }

    @Override
    public void receiveResponse(Message message) {
        LeiosFetchGeneration generation = current;
        if (generation == null || generation.channel != getChannel()) {
            log.debug("Dropping a LeiosFetch reply of an earlier connection");
            return;
        }
        generation.runOnLoop(() -> generation.replyReceived(message));
    }

    @Override
    public void segmentReceived(Channel channel) {
        LeiosFetchGeneration generation = current;
        if (generation != null && generation.channel == channel)
            generation.stallClock.bytesReceived(System.nanoTime());
    }

    @Override
    public Message deserializeResponse(byte[] bytes) {
        return LeiosFetchStateBase.deserialize(bytes);
    }

    /** Ends the current generation: every pending request fails. The connection itself is left to its owner. */
    @Override
    public void shutdown() {
        LeiosFetchGeneration generation = current;
        if (generation != null)
            generation.runOnLoop(() -> generation.end("LeiosFetch is shutting down", false));
    }

    @Override
    public int getProtocolId() {
        return LeiosProtocolConstants.LEIOS_FETCH_PROTOCOL_ID;
    }

    @Override
    public boolean isDone() {
        return false;
    }

    /** Requests are written by their generation, never by the base class's polling. */
    @Override
    protected Message buildNextMessage() {
        return null;
    }

    /** Replies are handled by {@link #receiveResponse}, never by the base class. */
    @Override
    protected void processResponse(Message message) {
    }

    /**
     * ADR 0016 D4a's rule, which ADR 0018 D3 keeps: LeiosFetch is used only after a handshake accepted N2N V15 or
     * later, not app-layer.
     *
     * @return null if the version allows LeiosFetch, else why it does not
     */
    public static String versionProblem(AcceptVersion accepted) {
        if (accepted == null || accepted.getVersionData() == null)
            return "the handshake accepted no version";
        long version = accepted.getVersionNumber();
        if (version < N2NVersionTableConstant.PROTOCOL_V15)
            return "the peer accepted version " + version + ", before V15";
        if (N2NVersionTableConstant.isAppLayerVersion(version))
            return "the peer accepted app-layer version " + version;
        return null;
    }

    /** True once the current connection's handshake allowed LeiosFetch, until its generation ends. */
    public boolean isReady() {
        LeiosFetchGeneration generation = current;
        return generation != null && generation.isReady();
    }

    /**
     * The most requests in flight at once since the last {@link #resetMaxDepthReached()}, over all connections: a
     * sync that cannot keep the pipeline full shows here.
     */
    public int getMaxDepthReached() {
        return maxDepthReached;
    }

    public void resetMaxDepthReached() {
        maxDepthReached = 0;
    }

    /** The current connection's LeiosFetch stall clock, or null before the first connection. */
    public StallClock getStallClock() {
        LeiosFetchGeneration generation = current;
        return generation != null ? generation.stallClock : null;
    }

    /**
     * Requests written on the current connection and not yet answered, abandoned ones included. Read it on the
     * connection's event loop.
     */
    public int getInFlightCount() {
        LeiosFetchGeneration generation = current;
        return generation != null ? generation.inFlightCount() : 0;
    }

    /** The expected reply bytes of {@link #getInFlightCount()}'s requests. Read it on the connection's event loop. */
    public long getInFlightBytes() {
        LeiosFetchGeneration generation = current;
        return generation != null ? generation.inFlightBytes() : 0;
    }

    /** Requests submitted and not yet written on the current connection. Read it on the connection's event loop. */
    public int getWaitingCount() {
        LeiosFetchGeneration generation = current;
        return generation != null ? generation.waitingCount() : 0;
    }

    /** Called by a generation, on its loop, after each write. */
    void depthReached(int depth) {
        if (depth > maxDepthReached)
            maxDepthReached = depth;
    }

    /** Called by a generation, on its loop: writes on that generation's own connection only. */
    void write(Channel channel, Message message) {
        writeMessage(channel, message, null);
    }

    private List<CompletableFuture<LeiosRawCbor>> submit(List<LeiosFetchRequest> requests) {
        List<CompletableFuture<LeiosRawCbor>> replies = requests.stream().map(LeiosFetchRequest::reply).toList();
        LeiosFetchGeneration generation = current;
        if (generation == null) {
            failAll(requests, "No connection");
            return replies;
        }
        if (!generation.runOnLoop(() -> generation.submit(requests)))
            failAll(requests, "The connection's event loop is shut down");
        return replies;
    }

    private static void failAll(List<LeiosFetchRequest> requests, String reason) {
        requests.forEach(request -> request.reply().completeExceptionally(
                new LeiosFetchAbortedException(reason, false)));
    }
}
