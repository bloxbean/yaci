package com.bloxbean.cardano.yaci.core.protocol.localtxmonitor;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.N2CServerAgent;
import com.bloxbean.cardano.yaci.core.protocol.State;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgAcquire;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgAcquired;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgAwaitAcquire;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgDone;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgGetSizes;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgHasTx;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgNextTx;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgRelease;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgReplyGetSizes;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgReplyHasTx;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgReplyNextTx;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.LocalTxMonitorProvider;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.MempoolSnapshot;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.MempoolSnapshot.MempoolTx;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The server (responder) side of the local tx monitor mini-protocol (9), for one node-to-client connection.
 * <p>
 * {@code Acquire} takes the provider's current mempool snapshot (a provider call, made on {@code executor}); the
 * client then walks it with {@code NextTx}, {@code HasTx} and {@code GetSizes}, all answered from that snapshot on
 * the event loop. An {@code Acquire} sent while a snapshot is held is {@code AwaitAcquire}: it is parked on the
 * provider's {@link LocalTxMonitorProvider#changedAfter} future, holding no thread, and answered from the event loop
 * once the mempool has changed. {@code HasTx} matches the 32-byte transaction id only, whatever era the client asked
 * in. Transaction bytes are sent as stored.
 * <p>
 * As cardano-node does, the connection is closed on a protocol violation, which includes any message sent while a
 * parked {@code AwaitAcquire} is pending (the server has agency then).
 */
@Slf4j
public class LocalTxMonitorServerAgent extends N2CServerAgent<LocalTxMonitorListener> {
    private final LocalTxMonitorProvider provider;

    /** The snapshot the client holds, and how many of its transactions {@code NextTx} has handed out. */
    private MempoolSnapshot acquired;
    private int nextTx;

    /** The wait currently parked on a provider future, if any. */
    private Parked parked;

    public LocalTxMonitorServerAgent(LocalTxMonitorProvider provider, Executor executor) {
        super("local tx monitor", executor);
        this.provider = Objects.requireNonNull(provider, "provider");
        this.currentState = LocalTxMonitorState.Idle;
    }

    @Override
    public int getProtocolId() {
        return 9;
    }

    @Override
    public boolean isDone() {
        return currentState == LocalTxMonitorState.Done;
    }

    /** Replies are written as requests are answered, never pulled by the inbound handler. */
    @Override
    protected Message buildNextMessage() {
        return null;
    }

    @Override
    protected void processResponse(Message message) {
        // handled in receiveResponse, which needs the state the message arrived in
    }

    @Override
    public synchronized void receiveResponse(Message message) {
        LocalTxMonitorState state = (LocalTxMonitorState) currentState;
        if (message == null) {
            violation("a local tx monitor message that does not decode");
            return;
        }
        if (!state.hasAgency(true)) {
            violation(message.getClass().getSimpleName() + " while the server has agency (" + state + ")");
            return;
        }

        if (message instanceof MsgAcquire) {
            // the wire has one shape for both: in Acquired it can only be AwaitAcquire
            if (state == LocalTxMonitorState.Idle) {
                currentState = state.nextState(message);
                acquire();
            } else {
                currentState = state.nextState(new MsgAwaitAcquire());
                awaitAcquire();
            }
        } else if (state == LocalTxMonitorState.Idle && message instanceof MsgDone) {
            currentState = state.nextState(message);
        } else if (state == LocalTxMonitorState.Acquired && message instanceof MsgRelease) {
            currentState = state.nextState(message);
            acquired = null;
        } else if (state == LocalTxMonitorState.Acquired
                && (message instanceof MsgNextTx || message instanceof MsgHasTx || message instanceof MsgGetSizes)) {
            currentState = state.nextState(message);
            answer(message);
        } else {
            violation(message.getClass().getSimpleName() + " in state " + state);
        }
    }

    private void acquire() {
        offEventLoop(provider::current, this::acquiredSnapshot, null);
    }

    /** Called on the event loop with a snapshot the provider produced. */
    private void acquiredSnapshot(MempoolSnapshot snapshot) {
        if (snapshot == null) {
            fail("the provider returned no mempool snapshot", null);
            return;
        }
        acquired = snapshot;
        nextTx = 0;
        reply(new MsgAcquired(snapshot.slot()));
    }

    private void awaitAcquire() {
        long version = acquired.version();
        // the provider call runs on the executor; the future it returns is then waited on without any thread
        offEventLoop(() -> provider.changedAfter(version), this::park, null);
    }

    /** Called on the event loop. */
    private void park(CompletableFuture<MempoolSnapshot> change) {
        if (change == null) {
            fail("the provider returned no change future", null);
            return;
        }
        if (isDisconnected()) {
            return;
        }
        // The future may outlive this connection (it lasts until the mempool next changes, and may be shared). The
        // callback therefore reaches the agent, and through it the channel, only via a holder that disconnected()
        // empties: a dropped connection leaves one small object behind, not the channel.
        Parked wait = new Parked(this);
        parked = wait;
        change.whenComplete((snapshot, error) -> {
            LocalTxMonitorServerAgent agent = wait.take();
            if (agent != null) {
                agent.postToEventLoop(() -> agent.changed(wait, snapshot, error));
            }
        });
    }

    /** Called on the event loop when the parked future completes. */
    private void changed(Parked wait, MempoolSnapshot snapshot, Throwable error) {
        if (parked != wait) {
            return; // the connection was reset or has moved on
        }
        parked = null;
        if (error != null) {
            fail("the provider's mempool change future failed", error);
        } else {
            acquiredSnapshot(snapshot);
        }
    }

    private void answer(Message message) {
        if (message instanceof MsgNextTx) {
            if (nextTx < acquired.txs().size()) {
                MempoolTx tx = acquired.txs().get(nextTx++);
                reply(new MsgReplyNextTx(tx.eraIndex(), tx.txCbor()));
            } else {
                reply(new MsgReplyNextTx());
            }
        } else if (message instanceof MsgHasTx hasTx) {
            reply(new MsgReplyHasTx(contains(hasTx.getTxnId())));
        } else {
            // word32 on the wire: the ints carry the bit pattern and the serializer reads them as unsigned
            reply(new MsgReplyGetSizes(word32(acquired.capacityBytes()), word32(acquired.sizeBytes()),
                    acquired.txs().size()));
        }
    }

    private boolean contains(String txIdHex) {
        byte[] id = HexUtil.decodeHexString(txIdHex);
        if (id.length != 32) {
            return false;
        }
        for (MempoolTx tx : acquired.txs()) {
            if (Arrays.equals(tx.txId(), id)) {
                return true;
            }
        }
        return false;
    }

    private static int word32(long value) {
        if (value < 0 || value > 0xFFFF_FFFFL) {
            throw new IllegalStateException("not a word32: " + value);
        }
        return (int) value;
    }

    @Override
    public synchronized void disconnected() {
        releaseParked();
        super.disconnected();
    }

    @Override
    public synchronized void reset() {
        releaseParked();
        currentState = LocalTxMonitorState.Idle;
        acquired = null;
        nextTx = 0;
    }

    private void releaseParked() {
        if (parked != null) {
            parked.take();
            parked = null;
        }
    }

    /** The agent reference a parked wait's callback holds; emptied when the wait is over or the connection is gone. */
    private static final class Parked {
        private final AtomicReference<LocalTxMonitorServerAgent> agent;

        Parked(LocalTxMonitorServerAgent agent) {
            this.agent = new AtomicReference<>(agent);
        }

        LocalTxMonitorServerAgent take() {
            return agent.getAndSet(null);
        }
    }
}
