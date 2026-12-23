package com.bloxbean.cardano.yaci.core.protocol.txsubmission;

import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.messges.*;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.model.TxSubmissionRequest;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import io.netty.channel.Channel;
import lombok.extern.slf4j.Slf4j;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

import static com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant.PROTOCOL_V16;

@Slf4j
public class TxSubmissionAgent extends Agent<TxSubmissionListener> {
    private static final int DEFAULT_MAX_QUEUE_SIZE = 1000;

    // txs should be stored in a thread-safe, ordered (tx dependency/chaining) data structure.
    private final ConcurrentLinkedQueue<TxSubmissionRequest> txs;
    /**
     * Is the queue of TX received from client
     */
    private final ConcurrentLinkedQueue<TxId> pendingTxIds;
    /**
     * It's the temporary list of TX ids requested from Server
     */
    private final ConcurrentLinkedQueue<TxId> requestedTxIds;

    // A body can be requested once per announcement, even across separate RequestTxs messages.
    private final Set<TxId> bodiesRequested = new HashSet<>();

    // Ouroboros TxOutboundV_2 permits smaller local windows than the remote request.
    private static final int WINDOW = 10;
    private int requested;
    private final int maxQueueSize;

    public TxSubmissionAgent() {
        this(true);
    }

    public TxSubmissionAgent(boolean isClient) {
        this(isClient, DEFAULT_MAX_QUEUE_SIZE);
    }

    public TxSubmissionAgent(boolean isClient, int maxQueueSize) {
        super(isClient);
        this.currentState = TxSubmissionState.Init;
        this.txs = new ConcurrentLinkedQueue<>();
        this.pendingTxIds = new ConcurrentLinkedQueue<>();
        this.requestedTxIds = new ConcurrentLinkedQueue<>();
        this.maxQueueSize = maxQueueSize;
    }

    @Override
    public int getProtocolId() {
        return 4;
    }

    @Override
    public Message buildNextMessage() {
        switch ((TxSubmissionState) currentState) {
            case Init:
                return new Init();
            case TxIdsNonBlocking:
            case TxIdsBlocking:
                return getReplyTxIds();
            case Txs:
                return getReplyTxs();
            default:
                return null;
        }
    }

    private Optional<TxSubmissionRequest> findTxIdAndHash(TxId id) {
        var hash = HexUtil.encodeHexString(id.getTxId());
        return txs.stream().filter(tx -> tx.getTxBodyType().getEra() == id.getEra()
                && tx.getTxHash().equalsIgnoreCase(hash)).findFirst();
    }

    private synchronized ReplyTxIds getReplyTxIds() {
        var reply = new ReplyTxIds();
        for (var tx : txs) {
            if (reply.getTxIdAndSizeMap().size() >= requested) break;
            var id = new TxId(tx.getTxBodyType().getEra(), HexUtil.decodeHexString(tx.getTxHash()));
            if (pendingTxIds.contains(id)) continue;
            pendingTxIds.add(id);
            reply.addTxId(id, tx.getTxnBytes().length);
        }
        requested = 0;
        return reply;
    }

    private ReplyTxs getReplyTxs() {
        if (requestedTxIds.isEmpty())
            return new ReplyTxs();

        ReplyTxs replyTxs = new ReplyTxs();
        requestedTxIds.forEach(txId -> findTxIdAndHash(txId).ifPresent(txSubmissionRequest ->
                replyTxs.addTx(new Tx(txSubmissionRequest.getTxBodyType().getEra(), txSubmissionRequest.getTxnBytes()))
        ));
        // A body request does not acknowledge an ID. Keep its position until the peer acks it.
        requestedTxIds.clear();

        log.info("Sending {} Tx(s) to upstream node", replyTxs.getTxns().size());
        return replyTxs;
    }

    @Override
    public void processResponse(Message message) {
        if (message == null) return;

        if (message instanceof Init) {
            log.warn("init");
        } else if (message instanceof RequestTxIds) {
            var requestTxIds = (RequestTxIds) message;
            acceptWindow(requestTxIds);
            if (requestTxIds.isBlocking()) {
                if (log.isDebugEnabled())
                    log.debug("RequestTxIds - Blocking, ack: {}, req: {}", requestTxIds.getAckTxIds(), requestTxIds.getReqTxIds());
                handleRequestTxIdsBlocking(requestTxIds);
            } else {
                if (log.isDebugEnabled())
                    log.debug("RequestTxIds - NonBlocking, ack: {}, req: {}", requestTxIds.getAckTxIds(), requestTxIds.getReqTxIds());
                handleRequestTxIdsNonBlocking(requestTxIds);
            }
        } else if (message instanceof RequestTxs) {
            handleRequestTxs((RequestTxs) message);
        }
    }

    @Override
    public synchronized void receiveResponse(Channel source, Message message) {
        if (source != getChannel() || isDone()) return;
        try {
            super.receiveResponse(message);
        } catch (IllegalArgumentException violation) {
            if (!isDone()) throw violation; // unrelated listener exception
            log.warn("Closing TxSubmission2 connection: {}", violation.getMessage());
        }
    }

    private IllegalArgumentException protocolError(String reason) {
        // Agent already moved to the reply state. Fence queued writes before the asynchronous close.
        currentState = TxSubmissionState.Done;
        Channel channel = getChannel();
        if (channel != null)
            channel.close();
        return new IllegalArgumentException(reason);
    }

    private void handleRequestTxs(RequestTxs requestTxs) {
        for (TxId id : requestTxs.getTxIds()) {
            if (!pendingTxIds.contains(id) || !bodiesRequested.add(id))
                throw protocolError("Requested duplicate or unannounced transaction");
        }
        requestedTxIds.clear();
        requestedTxIds.addAll(requestTxs.getTxIds());
        getAgentListeners().forEach(listener -> listener.handleRequestTxs(requestTxs));
    }

    private void handleRequestTxIdsNonBlocking(RequestTxIds requestTxIds) {
        getAgentListeners().forEach(listener -> listener.handleRequestTxIdsNonBlocking(requestTxIds));
    }

    private void handleRequestTxIdsBlocking(RequestTxIds requestTxIds) {
        getAgentListeners().forEach(listener -> listener.handleRequestTxIdsBlocking(requestTxIds));
    }

    private void acceptWindow(RequestTxIds message) {
        int ack = Short.toUnsignedInt(message.getAckTxIds());
        int count = Short.toUnsignedInt(message.getReqTxIds());
        int outstanding = pendingTxIds.size() - ack;
        if (outstanding < 0 || message.isBlocking() != (outstanding == 0)
                || count == 0 && (message.isBlocking() || ack == 0))
            throw protocolError("Invalid transaction acknowledgement or blocking mode");
        int room = WINDOW - outstanding;
        var version = getProtocolVersion();
        if (count > room && (version == null || version.getVersionNumber() < PROTOCOL_V16))
            throw protocolError("Request exceeds transaction window");
        for (int i = 0; i < ack; i++) {
            TxId id = pendingTxIds.remove();
            bodiesRequested.remove(id);
            findTxIdAndHash(id).ifPresent(txs::remove);
        }
        requested = Math.min(count, room);
    }

    /**
     * Enqueue a transaction for submission to the upstream node.
     *
     * @return true if the transaction was enqueued, false if rejected (closed, queue full or duplicate)
     */
    public boolean enqueueTransaction(String txHash, byte[] txBytes, TxBodyType txBodyType) {
        boolean shouldWake;
        synchronized (this) {
            if (isDone()) return false;
            if (txs.size() >= maxQueueSize) {
                log.warn("Tx queue full ({}/{}), rejecting: {}", txs.size(), maxQueueSize, txHash);
                return false;
            }
            if (txs.stream().anyMatch(req -> req.getTxHash().equalsIgnoreCase(txHash))) {
                return false; // duplicate
            }
            txs.add(TxSubmissionRequest.builder().txHash(txHash).txnBytes(txBytes).txBodyType(txBodyType).build());
            shouldWake = TxSubmissionState.TxIdsBlocking.equals(currentState) && txs.size() == 1;
        }
        log.info("Transaction enqueued: {}, total txs in queue: {}", txHash, txs.size());
        if (shouldWake) {
            Channel ch = getChannel();
            if (ch != null && ch.isActive()) {
                ch.eventLoop().execute(this::sendNextMessage);
            }
        }
        return true;
    }

    public boolean hasPendingTx() {
        return txs.size() > pendingTxIds.size();
    }

    public int getQueueSize() {
        return txs.size();
    }

    @Override
    public boolean isDone() {
        return this.currentState == TxSubmissionState.Done;
    }

    @Override
    public void reset() {
        requested = 0;
        txs.clear();
        pendingTxIds.clear();
        bodiesRequested.clear();
        requestedTxIds.clear();
        this.currentState = TxSubmissionState.Init;
    }
}
