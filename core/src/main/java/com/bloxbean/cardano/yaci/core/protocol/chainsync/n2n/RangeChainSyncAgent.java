package com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n;

import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.AwaitReply;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.FindIntersect;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.IntersectFound;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.IntersectNotFound;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.RequestNext;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.RollForward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Rollbackward;
import lombok.extern.slf4j.Slf4j;

/**
 * The ChainSync client of a windowed block range (ADR 0018 D4): it reads headers only, on the range's own
 * connection, and sends nothing on its own schedule.
 * <ul>
 *   <li>{@link #findIntersect} classifies a range endpoint or positions the read pointer; it is sent only when
 *       nothing is outstanding.</li>
 *   <li>{@link #requestNext} pipelines {@code RequestNext}; the caller decides how many, so no request passes the
 *       range's last block.</li>
 *   <li>Every reply decodes the same in any state, so the agent counts outstanding requests instead of tracking a
 *       protocol state. {@code MsgAwaitReply} answers nothing: its request stays outstanding.</li>
 * </ul>
 * Listeners run on the connection's event loop, never under this agent's lock.
 */
@Slf4j
public class RangeChainSyncAgent extends Agent<RangeChainSyncListener> {
    private int outstanding;
    private boolean intersecting;
    private volatile long receivedBytes;

    public RangeChainSyncAgent() {
        super(true);
        this.currentState = ChainSyncState.Idle;
    }

    @Override
    public int getProtocolId() {
        return 2;
    }

    @Override
    public boolean isDone() {
        return false;
    }

    @Override
    protected Message buildNextMessage() {
        return null;
    }

    @Override
    protected void processResponse(Message message) {
        //not used: receiveResponse reports every reply
    }

    /** Nothing is sent on the connection's schedule: only {@link #findIntersect} and {@link #requestNext} send. */
    @Override
    public void sendNextMessage() {
    }

    @Override
    public Message deserializeResponse(byte[] bytes) {
        receivedBytes += bytes.length; //only the connection's event loop writes it
        return ChainSyncState.Idle.handleInbound(bytes);
    }

    /** The bytes of every ChainSync reply received by this agent, over all its connections (a metric). */
    public long getReceivedBytes() {
        return receivedBytes;
    }

    /**
     * Sends {@code FindIntersect}.
     *
     * @throws IllegalStateException if a request is outstanding
     */
    public void findIntersect(Point... points) {
        synchronized (this) {
            if (outstanding > 0 || intersecting)
                throw new IllegalStateException("FindIntersect while ChainSync requests are outstanding");
            intersecting = true;
        }
        writeMessage(new FindIntersect(points), null);
    }

    /** Sends {@code count} more {@code RequestNext}, pipelined. Ignored while a {@code FindIntersect} is out. */
    public void requestNext(int count) {
        synchronized (this) {
            if (intersecting || count <= 0)
                return;
            outstanding += count;
        }
        for (int i = 0; i < count; i++)
            writeMessage(new RequestNext(), null);
    }

    /** The {@code RequestNext} sent and not yet answered by a roll forward or backward. */
    public synchronized int getOutstanding() {
        return outstanding;
    }

    /** True if no request of any kind is outstanding. */
    public synchronized boolean isIdle() {
        return outstanding == 0 && !intersecting;
    }

    @Override
    public void receiveResponse(Message message) {
        if (message instanceof IntersectFound found) {
            settleIntersect();
            getAgentListeners().forEach(l -> l.intersectFound(found.getPoint(), found.getTip()));
        } else if (message instanceof IntersectNotFound notFound) {
            settleIntersect();
            getAgentListeners().forEach(l -> l.intersectNotFound(notFound.getTip()));
        } else if (message instanceof AwaitReply) {
            getAgentListeners().forEach(RangeChainSyncListener::awaitReply);
        } else if (message instanceof RollForward forward) {
            settleRequest();
            getAgentListeners().forEach(l -> l.rollForward(forward));
        } else if (message instanceof Rollbackward backward) {
            settleRequest();
            getAgentListeners().forEach(l -> l.rollBackward(backward.getPoint(), backward.getTip()));
        } else if (message == null) { //the shared decoder logged it and returned nothing
            getAgentListeners().forEach(RangeChainSyncListener::unreadableReply);
        } else {
            log.warn("Unexpected ChainSync message on a range connection: {}", message.getClass().getSimpleName());
            getAgentListeners().forEach(RangeChainSyncListener::unreadableReply);
        }
    }

    private synchronized void settleIntersect() {
        intersecting = false;
    }

    private synchronized void settleRequest() {
        outstanding = Math.max(0, outstanding - 1);
    }

    /** A new connection: nothing is outstanding on it. */
    @Override
    public synchronized void reset() {
        outstanding = 0;
        intersecting = false;
        this.currentState = ChainSyncState.Idle;
    }
}
