package com.bloxbean.cardano.yaci.core.protocol.chainsync.n2c;

import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.LocalClose;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.State;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.AwaitReply;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.ChainSyncMsgDone;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.FindIntersect;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.IntersectFound;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.IntersectNotFound;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.LocalRollForward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.RequestNext;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Rollbackward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.ChainSyncServerAgent;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import io.netty.channel.Channel;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Server side of local (node-to-client) chain sync, mini-protocol 5, for one connection: serves full blocks from a
 * {@link ChainState}, as Ogmios's health loop and chain-sync clients need.
 * <p>
 * It follows the node-to-node {@link ChainSyncServerAgent}: the same intersection, the same handling of pipelined
 * {@code RequestNext} (each gets exactly one RollForward/RollBackward, in order, with at most one AwaitReply for the
 * oldest), the same tracking of the client's chain and rollback to the newest of its points still on ours (ADR 0015),
 * and replies written only on the event loop. It differs in what it sends and in one failure:
 * <ul>
 *     <li>a RollForward carries the stored block ({@link ChainState#getBlock}, {@code [era, block]} as block-fetch
 *     stores it) copied byte-for-byte inside {@code tag24(bstr)}, as cardano-node sends it;</li>
 *     <li>a next block whose body is no longer stored (pruned) closes the connection with a WARN naming the point,
 *     where waiting would leave the client stuck behind a block it can never get.</li>
 * </ul>
 * Origin is always on the chain, so {@code FindIntersect [Origin]} is found even on an empty chain, with the tip
 * {@code [[], 0]}, as cardano-node answers.
 * <p>
 * ChainState is read on the event loop, as the node-to-node server does, and on the thread that calls
 * {@link #onNewDataAvailable()}; it is not read through the server's provider executor. A {@code ChainState} served
 * this way must therefore answer fast and never block: a slow read stalls every connection on the same event loop.
 */
@Slf4j
public class LocalChainSyncServerAgent extends Agent<LocalChainSyncAgentListener> {
    private static final int MAX_CLIENT_CHAIN_POINTS = ChainSyncServerAgent.MAX_CLIENT_CHAIN_POINTS;

    private final ChainState chainState;
    // Points on the client's chain, oldest first: those from FindIntersect, then each block sent. Guarded by this.
    private final Deque<Point> clientChain = new ArrayDeque<>();
    private final Queue<Message> pendingResponses = new ConcurrentLinkedQueue<>();
    private volatile Point lastSentPoint; // the client's read pointer; null right after an intersection
    private volatile boolean clientAtTip; // AwaitReply sent for the oldest unanswered RequestNext
    private int unansweredRequests;

    public LocalChainSyncServerAgent(ChainState chainState) {
        super(false);
        this.chainState = Objects.requireNonNull(chainState, "chainState");
        this.currentState = LocalChainSyncState.Idle;
    }

    @Override
    public int getProtocolId() {
        return 5;
    }

    @Override
    public boolean isDone() {
        return currentState == LocalChainSyncState.Done;
    }

    @Override
    protected Message buildNextMessage() {
        return pendingResponses.poll();
    }

    /** Agency is derived from what the server owes, as single-request transitions cannot represent pipelining. */
    @Override
    public synchronized void receiveResponse(Message message) {
        if (isDone())
            return;
        State oldState = currentState;
        if (message instanceof ChainSyncMsgDone) {
            log.debug("Local chain sync client sent MsgDone");
            currentState = LocalChainSyncState.Done;
            pendingResponses.clear();
        } else {
            processResponse(message);
            updateState();
        }
        getAgentListeners().forEach(listener -> listener.onStateUpdate(oldState, currentState));
    }

    @Override
    protected void processResponse(Message message) {
        if (message instanceof FindIntersect findIntersect) {
            handleFindIntersect(findIntersect);
        } else if (message instanceof RequestNext) {
            unansweredRequests++;
            answerPendingRequests();
        } else {
            protocolViolation(message == null ? "an undecodable message"
                    : "unexpected " + message.getClass().getSimpleName());
        }
    }

    /** Writes every queued reply, on the event loop only, so a reply queued off-loop never overtakes a later one. */
    @Override
    public synchronized void sendNextMessage() {
        Channel channel = getChannel();
        if (channel != null && channel.eventLoop() != null && !channel.eventLoop().inEventLoop()) {
            channel.eventLoop().execute(this::sendNextMessage);
            return;
        }
        if (isDone())
            return;
        Message response;
        while ((response = buildNextMessage()) != null)
            writeMessage(response, null);
        updateState();
    }

    /** Called when the chain changes: answers, in order, the requests waiting at the tip. */
    @Override
    public synchronized void onNewDataAvailable() {
        if (isDone() || unansweredRequests == 0)
            return;
        try {
            answerPendingRequests();
            sendNextMessage();
        } catch (RuntimeException e) {
            log.error("Local chain sync: error handling new data", e);
        }
    }

    @Override
    public synchronized void disconnected() {
        currentState = LocalChainSyncState.Done;
        pendingResponses.clear();
        super.disconnected();
    }

    @Override
    public synchronized void reset() {
        currentState = LocalChainSyncState.Idle;
        clientChain.clear();
        pendingResponses.clear();
        lastSentPoint = null;
        clientAtTip = false;
        unansweredRequests = 0;
    }

    public Point getLastSentPoint() {
        return lastSentPoint;
    }

    public boolean isClientAtTip() {
        return clientAtTip;
    }

    private void updateState() {
        if (isDone())
            return;
        Message next = pendingResponses.peek();
        if (next instanceof IntersectFound || next instanceof IntersectNotFound)
            currentState = LocalChainSyncState.Intersect;
        else if (next != null)
            currentState = LocalChainSyncState.CanAwait;
        else if (unansweredRequests > 0)
            currentState = LocalChainSyncState.MustReply;
        else
            currentState = LocalChainSyncState.Idle;
    }

    private void handleFindIntersect(FindIntersect findIntersect) {
        if (unansweredRequests > 0) {
            protocolViolation("FindIntersect with " + unansweredRequests + " RequestNext unanswered");
            return;
        }
        clientAtTip = false;
        ChainTip chainTip = chainState.getTip();
        Point[] offered = findIntersect.getPoints() == null ? new Point[0] : findIntersect.getPoints();
        Point intersection = null;
        for (Point point : offered) {
            if (point != null && onChain(point)) {
                intersection = point;
                break;
            }
        }
        Tip tip = tipOf(chainTip);
        if (intersection == null) {
            // The client's read pointer does not move, so the tracked chain stays as it is (ADR 0015 D1)
            pendingResponses.add(new IntersectNotFound(tip));
            return;
        }
        long intersectionSlot = intersection.getSlot();
        List<Point> older = Arrays.stream(offered)
                .filter(point -> point != null && point.getSlot() < intersectionSlot)
                .sorted(Comparator.comparingLong(Point::getSlot))
                .toList();
        clientChain.clear();
        int first = Math.max(0, older.size() - (MAX_CLIENT_CHAIN_POINTS - 1));
        clientChain.addAll(older.subList(first, older.size()));
        clientChain.addLast(intersection);
        lastSentPoint = null; // the next RequestNext is answered with a RollBackward to the intersection
        pendingResponses.add(new IntersectFound(intersection, tip));
    }

    private void answerPendingRequests() {
        while (unansweredRequests > 0 && !isDone()) {
            if (!answerOldestRequest())
                break;
        }
    }

    /** @return true if the oldest unanswered request got its RollForward/RollBackward, false if it has to wait */
    private boolean answerOldestRequest() {
        if (clientChain.isEmpty()) {
            // No FindIntersect yet: the read pointer starts at origin, and the first reply rolls the client back to it
            clientChain.addLast(Point.ORIGIN);
            lastSentPoint = null;
        }
        if (lastSentPoint == null || !onChain(lastSentPoint))
            return rollBack();
        ChainTip chainTip = chainState.getTip();
        if (chainTip == null || isAtTip(lastSentPoint, chainTip))
            return awaitReply(); // nothing stored yet, or the client has the tip
        Point next = chainState.findNextBlock(lastSentPoint);
        // Announce only blocks up to the advertised tip, as the node-to-node server does
        if (next == null || next.getSlot() > chainTip.getSlot())
            return awaitReply();

        byte[] block = next.getHash() == null ? null : chainState.getBlock(HexUtil.decodeHexString(next.getHash()));
        if (block == null || block.length == 0) {
            log.warn("Local chain sync: the next block for client {}, slot {} hash {}, is not stored (pruned?). "
                            + "Closing the connection.", remote(), next.getSlot(), next.getHash());
            closeConnection("the next block, slot " + next.getSlot() + " hash " + next.getHash() + ", is not stored");
            return false;
        }
        enqueueReply(LocalRollForward.ofRawBlock(block, tipOf(chainTip)));
        lastSentPoint = next;
        clientChain.addLast(next);
        while (clientChain.size() > MAX_CLIENT_CHAIN_POINTS)
            clientChain.removeFirst();
        return true;
    }

    /** RollBackward to the newest point of the client's chain still on ours (ADR 0015 D2), or close (D3). */
    private boolean rollBack() {
        while (!clientChain.isEmpty() && !onChain(clientChain.peekLast()))
            clientChain.removeLast();
        Point target = clientChain.peekLast();
        if (target == null) {
            log.error("None of the points known to be on the chain of local chain sync client {} is on ours. "
                    + "Closing the connection.", remote());
            closeConnection("no point of the client's chain is on ours");
            return false;
        }
        log.info("Local chain sync: rolling client {} back to {}", remote(), target);
        enqueueReply(new Rollbackward(target, tipOf(chainState.getTip())));
        lastSentPoint = target;
        return true;
    }

    private boolean awaitReply() {
        if (!clientAtTip) { // at most one AwaitReply, for the oldest unanswered request
            clientAtTip = true;
            pendingResponses.add(new AwaitReply());
        }
        return false;
    }

    private void enqueueReply(Message reply) {
        pendingResponses.add(reply);
        unansweredRequests--;
        clientAtTip = false;
    }

    private void protocolViolation(String what) {
        log.warn("Local chain sync protocol violation by client {}, closing the connection: {}", remote(), what);
        closeConnection("a local chain sync protocol violation: " + what);
    }

    private void closeConnection(String cause) {
        currentState = LocalChainSyncState.Done;
        pendingResponses.clear();
        Channel channel = getChannel();
        if (channel != null) {
            LocalClose.mark(channel, cause);
            channel.close();
        }
    }

    private Object remote() {
        Channel channel = getChannel();
        return channel != null ? channel.remoteAddress() : "unknown";
    }

    /** Origin is on every chain, an empty one included; other points while {@link ChainState#hasPoint} says so. */
    private boolean onChain(Point point) {
        return point.getHash() == null || chainState.hasPoint(point);
    }

    private static boolean isAtTip(Point point, ChainTip tip) {
        return point.getSlot() == tip.getSlot() && point.getHash() != null && tip.getBlockHash() != null
                && point.getHash().equalsIgnoreCase(HexUtil.encodeHexString(tip.getBlockHash()));
    }

    private static Tip tipOf(ChainTip chainTip) {
        if (chainTip == null || chainTip.getBlockHash() == null)
            return new Tip(Point.ORIGIN, 0);
        return new Tip(new Point(chainTip.getSlot(), HexUtil.encodeHexString(chainTip.getBlockHash())),
                chainTip.getBlockNumber());
    }
}
