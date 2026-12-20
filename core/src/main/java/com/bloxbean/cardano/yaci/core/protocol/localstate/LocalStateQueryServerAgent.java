package com.bloxbean.cardano.yaci.core.protocol.localstate;

import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.LocalClose;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.State;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.RawQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.*;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.AcquireTarget;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.LedgerSnapshot;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.LocalStateProvider;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.LocalStateProvider.AcquireResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.QueryResultEncoder;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.ServerQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.ServerQueryDecoder;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.UnknownQueryException;
import io.netty.channel.Channel;
import lombok.extern.slf4j.Slf4j;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The server (responder) side of the local state query mini-protocol (7), for one node-to-client connection.
 * <p>
 * The client acquires a {@link LedgerSnapshot} from the {@link LocalStateProvider}, queries it and releases it. Provider
 * and snapshot calls run on {@code executor}, never on the connection's event loop, so a slow lookup holds up only
 * its own connection; the reply is then written from the channel's event loop, where all protocol state lives.
 * <p>
 * As cardano-node does, the connection is closed on a protocol violation (a message the client has no agency for, or
 * one that does not decode) and on a query this server does not answer; the latter is logged with the query's hex.
 * The held snapshot is closed on release, re-acquire and disconnect.
 */
@Slf4j
public class LocalStateQueryServerAgent extends Agent<LocalStateQueryListener> {
    private final LocalStateProvider provider;
    private final Executor executor;

    /** The acquired snapshot; read and written on the event loop only. */
    private LedgerSnapshot snapshot;
    /** Set once the connection is gone, so a provider call completing afterwards closes what it acquired. */
    private boolean disconnected;
    /** A query is running on the executor against {@link #snapshot}; event loop only. */
    private boolean queryInFlight;
    /**
     * A snapshot released (disconnect, reset) while a query was still running on it: closed only once that query
     * returns, as a database-backed snapshot must never be closed under a running read. Event loop only.
     */
    private LedgerSnapshot closeAfterQuery;

    public LocalStateQueryServerAgent(LocalStateProvider provider, Executor executor) {
        super(false);
        this.provider = Objects.requireNonNull(provider, "provider");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.currentState = LocalStateQueryState.Idle;
    }

    @Override
    public int getProtocolId() {
        return 7;
    }

    @Override
    public boolean isDone() {
        return currentState == LocalStateQueryState.Done;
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
            violation("a local state query message that does not decode");
            return;
        }
        // the client must have agency, and the message must be one it may send in this state
        if (!state.hasAgency(true) || !state.allowedMessageTypes().contains(message.getClass())) {
            violation(message.getClass().getSimpleName() + " in state " + state);
            return;
        }
        currentState = state.nextState(message);

        if (message instanceof MsgAcquire acquire) {
            acquire(target(acquire.getPoint(), acquire.isImmutableTip()));
        } else if (message instanceof MsgReAcquire reAcquire) {
            releaseSnapshot();
            acquire(target(reAcquire.getPoint(), reAcquire.isImmutableTip()));
        } else if (message instanceof MsgQuery query) {
            query(query);
        } else if (message instanceof MsgRelease) {
            releaseSnapshot();
        } else if (message instanceof MsgDone) {
            releaseSnapshot();
        }
    }

    private static AcquireTarget target(Point point, boolean immutableTip) {
        if (point != null) {
            return new AcquireTarget.SpecificPoint(point);
        }
        return immutableTip ? new AcquireTarget.ImmutableTip() : new AcquireTarget.VolatileTip();
    }

    private void acquire(AcquireTarget target) {
        offEventLoop(() -> provider.acquire(target), this::acquired, null);
    }

    private void acquired(AcquireResult result) {
        if (result instanceof AcquireResult.Acquired acquired) {
            if (disconnected || currentState != LocalStateQueryState.Acquiring) {
                closeQuietly(acquired.snapshot());
                return;
            }
            snapshot = acquired.snapshot();
            reply(new MsgAcquired());
        } else if (result instanceof AcquireResult.Failure failure) {
            reply(new MsgFailure(failure.reason()));
        } else {
            fail("the provider returned no acquire result", null);
        }
    }

    private void query(MsgQuery msgQuery) {
        AcceptVersion version = getProtocolVersion();
        ServerQuery query;
        try {
            query = ServerQueryDecoder.decode(((RawQuery) msgQuery.getQuery()).getQuery(), version);
        } catch (UnknownQueryException e) {
            log.warn("Closing the connection on a local state query this server does not answer: {}", e.queryHex());
            close("an unknown local state query");
            return;
        }
        LedgerSnapshot held = snapshot;
        queryInFlight = true;
        offEventLoop(() -> QueryResultEncoder.encodeBytes(query, held, version),
                bytes -> reply(MsgResult.of(bytes)), this::queryReturned);
    }

    /** The query no longer touches its snapshot (it returned or failed): a close deferred meanwhile runs now. */
    private void queryReturned() {
        queryInFlight = false;
        LedgerSnapshot deferred = closeAfterQuery;
        closeAfterQuery = null;
        if (deferred != null) {
            closeOnExecutor(deferred);
        }
    }

    /**
     * Runs {@code work} on the executor, then on the event loop {@code returned} (if any; on success and on failure
     * alike) followed by {@code then} with the result.
     */
    private <T> void offEventLoop(Supplier<T> work, Consumer<T> then, Runnable returned) {
        Channel channel = getChannel();
        try {
            executor.execute(() -> {
                T result;
                try {
                    result = work.get();
                } catch (RuntimeException | Error e) {
                    onEventLoop(channel, () -> {
                        if (returned != null) returned.run();
                        fail("a local state provider call failed", e);
                    });
                    return;
                }
                onEventLoop(channel, () -> {
                    if (returned != null) returned.run();
                    then.accept(result);
                });
            });
        } catch (RejectedExecutionException e) {
            if (returned != null) returned.run(); // the work never ran
            fail("the provider executor rejected the call", e);
        }
    }

    private void onEventLoop(Channel channel, Runnable task) {
        Runnable locked = () -> {
            synchronized (this) {
                task.run();
            }
        };
        if (channel == null || channel.eventLoop().isShuttingDown()) {
            locked.run(); // nothing will be written; still release what the task holds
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

    /**
     * Drops the held snapshot and closes it, or, while a query still runs on it, leaves the close to
     * {@link #queryReturned()}. Release and re-acquire cannot arrive mid-query (the client has no agency in Querying:
     * they are violations), so only a disconnect or a reset gets here with a query in flight.
     */
    private void releaseSnapshot() {
        LedgerSnapshot held = snapshot;
        snapshot = null;
        if (held == null) {
            return;
        }
        if (queryInFlight) {
            closeAfterQuery = held;
        } else {
            closeOnExecutor(held);
        }
    }

    private void closeOnExecutor(LedgerSnapshot held) {
        try {
            executor.execute(() -> closeQuietly(held));
        } catch (RejectedExecutionException e) {
            closeQuietly(held);
        }
    }

    private static void closeQuietly(LedgerSnapshot s) {
        try {
            s.close();
        } catch (RuntimeException e) {
            log.warn("Closing a ledger snapshot failed", e);
        }
    }

    private void violation(String what) {
        log.warn("Local state query protocol violation, closing the connection: {}", what);
        close("a local state query protocol violation: " + what);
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
        releaseSnapshot();
        super.disconnected();
    }

    @Override
    public synchronized void reset() {
        releaseSnapshot();
        currentState = LocalStateQueryState.Idle;
    }
}
