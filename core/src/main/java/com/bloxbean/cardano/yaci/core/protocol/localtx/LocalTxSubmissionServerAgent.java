package com.bloxbean.cardano.yaci.core.protocol.localtx;

import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.LocalClose;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.State;
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgAcceptTx;
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgDone;
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgSubmitTx;
import com.bloxbean.cardano.yaci.core.protocol.localtx.serializers.LocalTxSubmissionSerializers;
import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider;
import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider.SubmitResult;
import io.netty.channel.Channel;
import lombok.extern.slf4j.Slf4j;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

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
public class LocalTxSubmissionServerAgent extends Agent<LocalTxSubmissionListener> {
    private final LocalTxSubmissionProvider provider;
    private final Executor executor;

    /** Set once the connection is gone, so a provider answer completing afterwards writes nothing. */
    private boolean disconnected;

    public LocalTxSubmissionServerAgent(LocalTxSubmissionProvider provider, Executor executor) {
        super(false);
        this.provider = Objects.requireNonNull(provider, "provider");
        this.executor = Objects.requireNonNull(executor, "executor");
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
        Channel channel = getChannel();
        int eraIndex = message.getEraIndex();
        byte[] tx = message.getTxnBytes();
        try {
            executor.execute(() -> {
                SubmitResult result;
                try {
                    result = provider.submit(eraIndex, tx);
                } catch (RuntimeException | Error e) {
                    onEventLoop(channel, () -> fail("a local tx submission provider call failed", e));
                    return;
                }
                onEventLoop(channel, () -> answer(result));
            });
        } catch (RejectedExecutionException e) {
            fail("the provider executor rejected the call", e);
        }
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

    private void onEventLoop(Channel channel, Runnable task) {
        Runnable locked = () -> {
            synchronized (this) {
                task.run();
            }
        };
        if (channel == null || channel.eventLoop().isShuttingDown()) {
            locked.run(); // nothing will be written
            return;
        }
        try {
            channel.eventLoop().execute(locked);
        } catch (RejectedExecutionException e) {
            locked.run();
        }
    }

    /** Moves the state as the message is sent, then writes it; called on the event loop. */
    private void reply(Message message) {
        if (disconnected) {
            return;
        }
        sendRequest(message);
        writeMessage(getChannel(), message, null);
    }

    private void violation(String what) {
        log.warn("Local tx submission protocol violation, closing the connection: {}", what);
        close("a local tx submission protocol violation: " + what);
    }

    private void fail(String what, Throwable cause) {
        log.error("Closing the connection: {}", what, cause);
        close(what);
    }

    private void close(String cause) {
        Channel channel = getChannel();
        if (channel != null) {
            LocalClose.mark(channel, cause);
            channel.close();
        }
    }

    @Override
    public synchronized void disconnected() {
        disconnected = true;
        super.disconnected();
    }

    @Override
    public synchronized void reset() {
        currentState = LocalTxSubmissionState.Idle;
    }
}
