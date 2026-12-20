package com.bloxbean.cardano.yaci.core.protocol.localtx;

import com.bloxbean.cardano.yaci.core.protocol.N2CServerAgent;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.State;
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgAcceptTx;
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgDone;
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgSubmitTx;
import com.bloxbean.cardano.yaci.core.protocol.localtx.serializers.LocalTxSubmissionSerializers;
import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider;
import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider.SubmitResult;
import lombok.extern.slf4j.Slf4j;

import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * The server (responder) side of the local tx submission mini-protocol (6), for one node-to-client connection.
 * <p>
 * A {@code SubmitTx} is handed to the {@link LocalTxSubmissionProvider} on {@code executor}, never on the connection's
 * event loop; the {@code AcceptTx} or {@code RejectTx} is then written from the channel's event loop, where all
 * protocol state lives. The transaction bytes reach the provider exactly as they were inside CBOR tag 24, and the
 * provider's era error goes into the reject unchanged.
 * <p>
 * As cardano-node does, the connection is closed on a protocol violation (a message the client has no agency for,
 * such as a second {@code SubmitTx} while one is pending, or one that does not decode). A provider answer that
 * arrives after the connection is gone is dropped.
 */
@Slf4j
public class LocalTxSubmissionServerAgent extends N2CServerAgent<LocalTxSubmissionListener> {
    private final LocalTxSubmissionProvider provider;

    public LocalTxSubmissionServerAgent(LocalTxSubmissionProvider provider, Executor executor) {
        super("local tx submission", executor);
        this.provider = Objects.requireNonNull(provider, "provider");
        this.currentState = LocalTxSubmissionState.Idle;
    }

    @Override
    public int getProtocolId() {
        return 6;
    }

    @Override
    public boolean isDone() {
        return currentState == LocalTxSubmissionState.Done;
    }

    /** Replies are written when the provider's work completes, never pulled by the inbound handler. */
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
        State state = currentState;
        if (message == null) {
            violation("a local tx submission message that does not decode");
            return;
        }
        // the client must have agency, and may only send SubmitTx or Done
        if (!state.hasAgency(true) || !(message instanceof MsgSubmitTx || message instanceof MsgDone)) {
            violation(message.getClass().getSimpleName() + " in state " + state);
            return;
        }
        currentState = state.nextState(message);

        if (message instanceof MsgSubmitTx submit) {
            submit(submit);
        }
    }

    private void submit(MsgSubmitTx message) {
        int eraIndex = message.getEraIndex();
        byte[] tx = message.getTxnBytes();
        offEventLoop(() -> provider.submit(eraIndex, tx), this::answer, null);
    }

    /** Called on the event loop. */
    private void answer(SubmitResult result) {
        if (result instanceof SubmitResult.Accepted) {
            reply(new MsgAcceptTx());
        } else if (result instanceof SubmitResult.Rejected rejected && rejected.eraErrorCbor() != null) {
            reply(LocalTxSubmissionSerializers.MsgRejectTxSerializer.INSTANCE
                    .rejection(rejected.eraIndex(), rejected.eraErrorCbor()));
        } else {
            fail("the provider returned no submit result", null);
        }
    }

    @Override
    public synchronized void reset() {
        currentState = LocalTxSubmissionState.Idle;
    }
}
