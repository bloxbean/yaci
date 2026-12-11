package com.bloxbean.cardano.yaci.core.protocol.leiosfetch;

import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.LocalClose;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.StallClock;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2NVersionData;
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
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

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
 *       {@link LeiosFetchGeneration}: its FIFO, writes, readiness and abort. Replies and handshake results are
 *       matched by the channel they arrived on, so one connection's never reaches another's requests
 *       (I-Generation).</li>
 *   <li><b>Handshake gate.</b> Nothing is written before the connection's own handshake has accepted N2N V15 or
 *       later, not app-layer (ADR 0016 D4a's rule), and nothing until a request is submitted. A peer that does not
 *       run LeiosFetch never sees protocol 19.</li>
 *   <li><b>Stalls.</b> {@link #getStallClock()} tells a watchdog how long the peer has made no LeiosFetch progress
 *       while requests are outstanding.</li>
 * </ul>
 * Results come only through the futures: listeners get {@code onDisconnect} from the base class and nothing else, and
 * {@code currentState} stays {@code StIdle} (the FIFO is the protocol state).
 * <p>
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
    /** The generation that admits new requests: that of the attached connection; null when detached. */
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
        return fetchBlock(point, expectedBytes, null, null);
    }

    /**
     * As {@link #fetchBlock(LeiosPoint, long)}; {@code settled} is told, once, with {@code expectedBytes}, when the
     * request no longer holds anything on the connection: answered (or drained and discarded after its caller gave
     * up), the connection closed, or never written. A caller's budget releases the request's credit there (D5).
     */
    public CompletableFuture<LeiosRawCbor> fetchBlock(LeiosPoint point, long expectedBytes, LongConsumer settled) {
        return fetchBlock(point, expectedBytes, settled, null);
    }

    /**
     * As {@link #fetchBlock(LeiosPoint, long, LongConsumer)}; {@code wanted} (null: always) is asked on the
     * connection's event loop right before the request is written: false, and it is not written; it fails with a
     * {@link java.util.concurrent.CancellationException} and is settled as unwritten. It must return at once: no
     * blocking, no call back into this agent. A throw, of any kind, counts as false.
     */
    public CompletableFuture<LeiosRawCbor> fetchBlock(LeiosPoint point, long expectedBytes, LongConsumer settled,
                                                      BooleanSupplier wanted) {
        return submit(List.of(new LeiosFetchRequest(new MsgLeiosBlockRequest(point), expectedBytes, settled,
                wanted))).get(0);
    }

    /**
     * Requests all the transaction batches of one EB at once. They join the queue together and are written in order.
     *
     * @return one future per batch, in batch order, each completing with that batch's transaction list as received
     */
    public List<CompletableFuture<LeiosRawCbor>> fetchBlockTxs(LeiosPoint point, List<TxsBatch> batches) {
        return fetchBlockTxs(point, batches, null, null);
    }

    /** As {@link #fetchBlockTxs(LeiosPoint, List)}; {@code settled} is told once per batch request, as for blocks. */
    public List<CompletableFuture<LeiosRawCbor>> fetchBlockTxs(LeiosPoint point, List<TxsBatch> batches,
                                                               LongConsumer settled) {
        return fetchBlockTxs(point, batches, settled, null);
    }

    /** As {@link #fetchBlockTxs(LeiosPoint, List, LongConsumer)}, each request asking {@code wanted} as for blocks. */
    public List<CompletableFuture<LeiosRawCbor>> fetchBlockTxs(LeiosPoint point, List<TxsBatch> batches,
                                                               LongConsumer settled, BooleanSupplier wanted) {
        List<LeiosFetchRequest> requests = new ArrayList<>(batches.size());
        for (TxsBatch batch : batches) {
            if (batch.bitmap().isEmpty())
                throw new IllegalArgumentException("An empty transactions bitmap requests nothing");
            requests.add(new LeiosFetchRequest(new MsgLeiosBlockTxsRequest(point, batch.bitmap()),
                    batch.expectedBytes(), settled, wanted));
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

    /**
     * Attaches the agent to a new connection, with a new generation, or detaches it (null; {@code Session.dispose}
     * detaches before it closes). The previous generation stops admitting requests at once and ends on its loop; its
     * close listener still releases its credit.
     */
    @Override
    public void setChannel(Channel channel) {
        LeiosFetchGeneration previous;
        synchronized (this) {
            previous = current;
            if (previous != null && previous.channel == channel)
                return;
            super.setChannel(channel);
            current = channel != null ? newGeneration(channel) : null;
        }
        //outside the monitor: ending runs callers' failure callbacks
        if (previous != null) {
            String reason = channel != null ? "Replaced by a new connection" : "Detached from the connection";
            previous.runOnLoop(() -> previous.end(reason, false));
        }
    }

    /**
     * The handshake on {@code source} completed (null version: it failed). Opens or closes the gate of that
     * connection's generation only; a result for any other connection is ignored.
     */
    @Override
    public void setProtocolVersion(Channel source, AcceptVersion version) {
        super.setProtocolVersion(version);
        LeiosFetchGeneration generation = current;
        if (generation != null && source != null && generation.channel == source)
            generation.runOnLoop(() -> generation.handshakeDone(version));
        else
            log.debug("Ignoring a handshake result for a connection that is not the current one");
    }

    /**
     * Records the version only: the gate opens through {@link #setProtocolVersion(Channel, AcceptVersion)}, which
     * names the connection.
     */
    @Override
    public void setProtocolVersion(AcceptVersion version) {
        super.setProtocolVersion(version);
    }

    /** A reply that arrived on {@code source}: it goes to that connection's generation if it is the current one. */
    @Override
    public void receiveResponse(Channel source, Message message) {
        LeiosFetchGeneration generation = current;
        if (generation == null || generation.channel != source) {
            log.debug("Dropping a LeiosFetch reply of a connection that is not the current one");
            return;
        }
        generation.runOnLoop(() -> generation.replyReceived(message));
    }

    /** For callers that do not know the source; the inbound handler always uses the two-argument form. */
    @Override
    public void receiveResponse(Message message) {
        receiveResponse(getChannel(), message);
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

    /**
     * Ends the current generation: every pending request fails, and later requests on this connection fail at once.
     * The connection itself is left to its owner, and replies still arriving on it are drained.
     */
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

    /** Replies are handled by {@link #receiveResponse(Channel, Message)}, never by the base class. */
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
        if (!(accepted.getVersionData() instanceof N2NVersionData))
            return "the handshake accepted no node-to-node version data";
        long version = accepted.getVersionNumber();
        if (version < N2NVersionTableConstant.PROTOCOL_V15)
            return "the peer accepted version " + version + ", before V15";
        if (N2NVersionTableConstant.isAppLayerVersion(version))
            return "the peer accepted app-layer version " + version;
        return null;
    }

    /**
     * True if this side closed the current connection (a LeiosFetch abort, or any agent's failed write), not the peer:
     * the cause is kept on the channel ({@link LocalClose}). Any thread.
     */
    public boolean closedLocally() {
        LeiosFetchGeneration generation = current;
        return generation != null && LocalClose.causeOf(generation.channel) != null;
    }

    /** True once the current connection's handshake allowed LeiosFetch, until its generation ends. Any thread. */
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

    /** The current connection's LeiosFetch stall clock, or null when detached. */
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

    /**
     * Requests submitted and not yet written on the current connection, including any given up that the writer has not
     * reached yet. Read it on the connection's event loop.
     */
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

    private LeiosFetchGeneration newGeneration(Channel channel) {
        LeiosFetchGeneration generation = new LeiosFetchGeneration(this, channel, maxInFlight, maxInFlightBytes);
        channel.closeFuture().addListener(closed -> generation.runOnLoop(generation::closed));
        return generation;
    }

    private List<CompletableFuture<LeiosRawCbor>> submit(List<LeiosFetchRequest> requests) {
        List<CompletableFuture<LeiosRawCbor>> replies = requests.stream().map(LeiosFetchRequest::reply).toList();
        LeiosFetchGeneration generation = current;
        if (generation == null)
            failAll(requests, "No connection");
        else if (!generation.runOnLoop(() -> generation.submit(requests)))
            failAll(requests, "The connection's event loop is shut down");
        return replies;
    }

    private static void failAll(List<LeiosFetchRequest> requests, String reason) {
        requests.forEach(request -> {
            request.reply().completeExceptionally(new LeiosFetchAbortedException(reason, false));
            request.settle();
        });
    }
}
