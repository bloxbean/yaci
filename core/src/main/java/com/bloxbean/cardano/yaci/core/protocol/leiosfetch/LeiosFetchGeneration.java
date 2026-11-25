package com.bloxbean.cardano.yaci.core.protocol.leiosfetch;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.StallClock;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosFetchError;
import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

/**
 * The LeiosFetch state of one connection of {@link PipelinedLeiosFetchAgent} (ADR 0018 D3, "Generations").
 * <ul>
 *   <li><b>Waiting:</b> requests submitted and not yet written, in submission order.</li>
 *   <li><b>FIFO:</b> requests written and not yet answered, in write order. The peer answers in order, so a reply
 *       belongs to the head; there are no request ids.</li>
 *   <li><b>Credit:</b> the expected reply bytes of the FIFO. A request is written only while the FIFO is under both
 *       caps, count and bytes; an empty FIFO always admits one, so an oversized reply still makes progress.</li>
 *   <li><b>Handshake gate:</b> nothing is written before this connection's handshake has accepted N2N V15 or later,
 *       not app-layer. Any other outcome ends the generation without touching the connection.</li>
 *   <li><b>Terminal:</b> once ended, nothing more is written, and every future still pending has failed. The end is
 *       recorded <i>before</i> the futures fail, so a caller reacting to a failure cannot write here again.</li>
 *   <li><b>Abandoned requests:</b> a written request cannot be taken back. If its caller gives up, or the generation
 *       ends, it stays in the FIFO with its credit until its reply is drained and discarded, or the connection
 *       closes.</li>
 * </ul>
 * A generation is confined to its channel's event loop: every method runs there ({@link #runOnLoop}).
 */
@Slf4j
final class LeiosFetchGeneration {
    final Channel channel;
    final StallClock stallClock = new StallClock();

    private final PipelinedLeiosFetchAgent agent;
    private final int maxInFlight;
    private final long maxInFlightBytes;
    private final ArrayDeque<LeiosFetchRequest> waiting = new ArrayDeque<>();
    private final ArrayDeque<LeiosFetchRequest> fifo = new ArrayDeque<>();
    private long fifoBytes;
    private boolean handshakeAccepted;
    /** Why the generation ended; null while it is live. */
    private String endReason;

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

    /** The handshake of this connection completed with {@code accepted}, or failed (null). */
    void handshakeDone(AcceptVersion accepted) {
        if (handshakeAccepted || endReason != null)
            return;
        String problem = PipelinedLeiosFetchAgent.versionProblem(accepted);
        if (problem != null) {
            end("LeiosFetch is not used on this connection: " + problem, false);
            return;
        }
        handshakeAccepted = true;
        writeWhileCapsAllow();
    }

    /** Queues {@code requests} together, in order, and writes what the caps allow. */
    void submit(List<LeiosFetchRequest> requests) {
        if (endReason != null) {
            requests.forEach(request -> fail(request, false));
            return;
        }
        waiting.addAll(requests);
        writeWhileCapsAllow();
    }

    /** A reply for this connection was received (a {@link MsgLeiosFetchError} if it could not be decoded). */
    void replyReceived(Message reply) {
        if (endReason != null) {
            //ended: the FIFO cannot be trusted any more; drain it and discard the reply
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
        release(fifo.poll());
        head.reply().complete(payload); //a no-op if its caller gave up: the reply is drained and discarded
        writeWhileCapsAllow();
    }

    /** Ends this generation and closes its connection: the FIFO cannot be resynchronised. */
    void abort(String reason) {
        if (endReason != null)
            return;
        log.warn("LeiosFetch aborted, closing the connection: {}", reason);
        end("LeiosFetch aborted: " + reason, true);
    }

    /**
     * Ends this generation: nothing more is written, and every pending future fails. Written requests stay in the
     * FIFO with their credit until their replies are drained or the connection closes.
     */
    void end(String reason, boolean closeChannel) {
        if (endReason != null)
            return;
        endReason = reason; //terminal first: a caller reacting to a failure below cannot write here
        List<LeiosFetchRequest> notWritten = new ArrayList<>(waiting);
        waiting.clear();
        notWritten.forEach(request -> fail(request, false));
        new ArrayList<>(fifo).forEach(request -> fail(request, true));
        if (closeChannel)
            channel.close();
    }

    /** The connection closed: the generation ends, and the credit of its written requests is released. */
    void closed() {
        end("The connection closed", false);
        fifo.clear();
        fifoBytes = 0;
        stallClock.disarm();
    }

    boolean isReady() {
        return handshakeAccepted && endReason == null;
    }

    boolean isEnded() {
        return endReason != null;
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

    private void writeWhileCapsAllow() {
        if (!isReady())
            return;
        while (!waiting.isEmpty()) {
            LeiosFetchRequest next = waiting.peek();
            if (next.reply().isDone()) { //given up before it was written: nothing to send
                waiting.poll();
                continue;
            }
            if (!fitsCaps(next))
                return;
            waiting.poll();
            write(next);
        }
    }

    private boolean fitsCaps(LeiosFetchRequest next) {
        return fifo.isEmpty()
                || (fifo.size() < maxInFlight && fifoBytes + next.expectedBytes() <= maxInFlightBytes);
    }

    private void write(LeiosFetchRequest request) {
        stallClock.requestWritten(System.nanoTime());
        fifo.add(request);
        fifoBytes += request.expectedBytes();
        agent.depthReached(fifo.size());
        agent.write(channel, request.message());
    }

    private void release(LeiosFetchRequest request) {
        fifoBytes -= request.expectedBytes();
        if (fifo.isEmpty())
            stallClock.disarm();
    }

    private void fail(LeiosFetchRequest request, boolean written) {
        request.reply().completeExceptionally(new LeiosFetchAbortedException(endReason, written));
    }

    private static String name(Message message) {
        return message == null ? "null" : message.getClass().getSimpleName();
    }
}
