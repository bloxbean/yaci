package com.bloxbean.cardano.yaci.core.protocol.leiosfetch;

import com.bloxbean.cardano.yaci.core.protocol.LocalClose;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.StallClock;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxsRequest;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosFetchError;
import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;

/**
 * The LeiosFetch state of one connection of {@link PipelinedLeiosFetchAgent} (ADR 0018 D3, "Generations").
 * <ul>
 *   <li><b>Phase:</b> {@code AWAITING_HANDSHAKE}, then {@code READY} once this connection's handshake has accepted
 *       N2N V15 or later, not app-layer; {@code ENDED} is terminal. Nothing is written before {@code READY}.</li>
 *   <li><b>Waiting:</b> requests submitted and not yet written, in submission order. A request given up while it
 *       waits (its reply future completed, or its {@code wanted} check false) stays here until the writer reaches it
 *       and skips it: it is settled as unwritten, never written.</li>
 *   <li><b>FIFO:</b> requests written and not yet answered, in write order. The peer answers in order, so a reply
 *       belongs to the head; there are no request ids.</li>
 *   <li><b>Credit:</b> the expected reply bytes of the FIFO. A request is written only while the FIFO is under both
 *       caps, count and bytes; an empty FIFO always admits one, so an oversized reply still makes progress.</li>
 *   <li><b>End:</b> the phase becomes {@code ENDED} <i>before</i> any future fails, so a caller reacting to a failure
 *       cannot write here again.</li>
 *   <li><b>Abandoned requests:</b> a written request cannot be taken back. If its caller gives up, or the generation
 *       ends, it stays in the FIFO with its credit until its reply is drained and discarded, or the connection
 *       closes.</li>
 * </ul>
 * A generation is confined to its channel's event loop: every method runs there ({@link #runOnLoop}), except
 * {@link #isReady()}, which any thread may read.
 */
@Slf4j
final class LeiosFetchGeneration {
    enum Phase { AWAITING_HANDSHAKE, READY, ENDED }

    final Channel channel;
    final StallClock stallClock = new StallClock();

    private final PipelinedLeiosFetchAgent agent;
    private final int maxInFlight;
    private final long maxInFlightBytes;
    private final ArrayDeque<LeiosFetchRequest> waiting = new ArrayDeque<>();
    private final ArrayDeque<LeiosFetchRequest> fifo = new ArrayDeque<>();
    private long fifoBytes;
    /** True while {@link #writeWhileCapsAllow()} runs. */
    private boolean writing;
    /** Written on the loop; volatile so {@link #isReady()} can be read from any thread. */
    private volatile Phase phase = Phase.AWAITING_HANDSHAKE;
    /** Why the generation ended; set just before {@code phase} becomes {@code ENDED}. */
    private String endReason;
    /** The node-to-node version this connection's handshake accepted, once {@code READY}. */
    private long acceptedVersion;

    LeiosFetchGeneration(PipelinedLeiosFetchAgent agent, Channel channel, int maxInFlight, long maxInFlightBytes) {
        this.agent = agent;
        this.channel = channel;
        this.maxInFlight = maxInFlight;
        this.maxInFlightBytes = maxInFlightBytes;
    }

    /**
     * Runs {@code task} on this generation's event loop: at once if already there, else queued.
     *
     * @return false if the loop is shut down and the task will never run
     */
    boolean runOnLoop(Runnable task) {
        EventLoop loop = channel.eventLoop();
        if (loop.inEventLoop()) {
            task.run();
            return true;
        }
        try {
            loop.execute(task);
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    /** This connection's handshake completed with {@code accepted}, or failed (null). */
    void handshakeDone(AcceptVersion accepted) {
        if (phase != Phase.AWAITING_HANDSHAKE)
            return;
        String problem = PipelinedLeiosFetchAgent.versionProblem(accepted);
        if (problem != null) {
            end("LeiosFetch is not used on this connection: " + problem, false);
            return;
        }
        acceptedVersion = accepted.getVersionNumber();
        phase = Phase.READY;
        writeWhileCapsAllow();
    }

    /** Queues {@code requests} together, in order, and writes what the caps allow. */
    void submit(List<LeiosFetchRequest> requests) {
        if (phase == Phase.ENDED) {
            requests.forEach(request -> {
                fail(request, false);
                request.settle();
            });
            return;
        }
        waiting.addAll(requests);
        writeWhileCapsAllow();
    }

    /** A reply that arrived on this generation's channel ({@link MsgLeiosFetchError} if it could not be decoded). */
    void replyReceived(Message reply) {
        if (phase == Phase.ENDED) {
            //the FIFO cannot be trusted any more: drain its head and discard the reply
            if (!fifo.isEmpty())
                release(fifo.poll());
            return;
        }
        if (reply instanceof MsgLeiosFetchError error) {
            abort("an undecodable reply: " + error.getCause());
            return;
        }
        LeiosFetchRequest head = fifo.peek();
        if (head == null) {
            abort("a reply " + name(reply) + " with no request in flight");
            return;
        }
        LeiosRawCbor payload = head.payloadOf(reply);
        if (payload == null) {
            abort("a reply " + name(reply) + " to the request " + name(head.message()));
            return;
        }
        try {
            release(fifo.poll());
        } finally {
            try {
                head.reply().complete(payload); //a no-op if its caller gave up: the reply is drained and discarded
            } finally {
                writeWhileCapsAllow();
            }
        }
    }

    /** Ends this generation and closes its connection: the FIFO cannot be resynchronised. */
    void abort(String reason) {
        if (phase == Phase.ENDED)
            return;
        LocalClose.mark(channel, "LeiosFetch aborted: " + reason); //this side closes it: not a peer's close (V6)
        log.warn("LeiosFetch aborted, closing the connection: {}", reason);
        end("LeiosFetch aborted: " + reason, true);
    }

    /**
     * Ends this generation: nothing more is written, and every pending future fails. Written requests stay in the
     * FIFO with their credit until their replies are drained or the connection closes.
     */
    void end(String reason, boolean closeChannel) {
        if (phase == Phase.ENDED)
            return;
        endReason = reason;
        phase = Phase.ENDED; //terminal first: a caller reacting to a failure below cannot write here
        //both groups are taken before any future fails: a failure callback may close the channel and clear the FIFO
        List<LeiosFetchRequest> notWritten = new ArrayList<>(waiting);
        List<LeiosFetchRequest> written = new ArrayList<>(fifo);
        waiting.clear();
        notWritten.forEach(request -> {
            fail(request, false);
            request.settle(); //never written: it holds nothing
        });
        written.forEach(request -> fail(request, true)); //settled when drained, or when the connection closes
        if (closeChannel)
            channel.close();
    }

    /** The connection closed: the generation ends, and the credit of its written requests is released. */
    void closed() {
        end("The connection closed", false);
        fifo.forEach(LeiosFetchRequest::settle);
        fifo.clear();
        fifoBytes = 0;
        stallClock.disarm();
    }

    boolean isReady() {
        return phase == Phase.READY;
    }

    int inFlightCount() {
        return fifo.size();
    }

    long inFlightBytes() {
        return fifoBytes;
    }

    int waitingCount() {
        return waiting.size();
    }

    /**
     * The writer. Not reentrant: a call from inside it (a {@code wanted} check or a failure callback that submits,
     * replies or ends) returns at once, and the outer pass goes on with what that call changed.
     */
    private void writeWhileCapsAllow() {
        if (writing)
            return;
        writing = true;
        try {
            while (phase == Phase.READY && !waiting.isEmpty()) {
                LeiosFetchRequest next = waiting.peek();
                if (next.reply().isDone()) { //given up before it was written: nothing to send
                    dropUnwritten(next);
                    continue;
                }
                //asked before the caps: an unwanted head must not hold back a smaller request behind it
                boolean wanted = next.stillWanted(); //the caller's code: it may have changed anything here
                if (phase != Phase.READY || waiting.peek() != next || next.reply().isDone())
                    continue; //looked at again as it now is
                if (!wanted) {
                    dropUnwritten(next);
                    continue;
                }
                if (!fitsCaps(next))
                    return;
                if (!channel.isActive()) { //closing; nothing more can be written on it
                    end("The connection is not active", false);
                    return;
                }
                waiting.poll();
                write(next);
            }
        } finally {
            writing = false;
        }
    }

    /** The waiting head is not written: it fails if it has not, and settles once as unwritten. */
    private void dropUnwritten(LeiosFetchRequest request) {
        waiting.poll();
        request.reply().completeExceptionally(new CancellationException("Not wanted any more: not written"));
        request.settle();
    }

    private boolean fitsCaps(LeiosFetchRequest next) {
        if (fifo.isEmpty())
            return true;
        return fifo.size() < maxInFlight && fifoBytes <= maxInFlightBytes
                && next.expectedBytes() <= maxInFlightBytes - fifoBytes;
    }

    private void write(LeiosFetchRequest request) {
        stallClock.requestWritten(System.nanoTime());
        fifo.add(request);
        fifoBytes += request.expectedBytes();
        agent.depthReached(fifo.size());
        try {
            agent.write(channel, request.message() instanceof MsgLeiosBlockTxsRequest txs
                    ? txs.forVersion(acceptedVersion) : request.message());
        } catch (RuntimeException e) {
            //whether the peer got any of it is unknown: the FIFO cannot be trusted
            abort("a write failed: " + e);
        }
    }

    private void release(LeiosFetchRequest request) {
        fifoBytes -= request.expectedBytes();
        if (fifo.isEmpty())
            stallClock.disarm();
        request.settle(); //its reply is in (or was drained and discarded): it holds nothing on the connection
    }

    private void fail(LeiosFetchRequest request, boolean written) {
        request.reply().completeExceptionally(new LeiosFetchAbortedException(endReason, written));
    }

    private static String name(Message message) {
        return message == null ? "null" : message.getClass().getSimpleName();
    }
}
