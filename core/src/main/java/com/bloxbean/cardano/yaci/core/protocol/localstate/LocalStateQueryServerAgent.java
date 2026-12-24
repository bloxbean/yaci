package com.bloxbean.cardano.yaci.core.protocol.localstate;

import com.bloxbean.cardano.yaci.core.protocol.N2CServerAgent;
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
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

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
public class LocalStateQueryServerAgent extends N2CServerAgent<LocalStateQueryListener> {
    private final LocalStateProvider provider;

    /** The acquired snapshot; read and written on the event loop only. */
    private LedgerSnapshot snapshot;
    /** A query is running on the executor against {@link #snapshot}; event loop only. */
    private boolean queryInFlight;
    /**
     * A snapshot released (disconnect, reset) while a query was still running on it: closed only once that query
     * returns, as a database-backed snapshot must never be closed under a running read. Event loop only.
     */
    private LedgerSnapshot closeAfterQuery;

    public LocalStateQueryServerAgent(LocalStateProvider provider, Executor executor) {
        super("local state query", executor);
        this.provider = Objects.requireNonNull(provider, "provider");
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
        switch (result) {
            case AcquireResult.Acquired(LedgerSnapshot acquiredSnapshot) -> {
                if (isDisconnected() || currentState != LocalStateQueryState.Acquiring) {
                    closeOnExecutor(acquiredSnapshot);
                    return;
                }
                snapshot = acquiredSnapshot;
                reply(new MsgAcquired());
            }
            case AcquireResult.Failure(MsgFailure.Reason reason) -> reply(new MsgFailure(reason));
            case null -> fail("the provider returned no acquire result", null);
        }
    }

    private void query(MsgQuery msgQuery) {
        AcceptVersion version = getProtocolVersion();
        RawQuery raw = (RawQuery) msgQuery.getQuery();
        ServerQuery query;
        try {
            query = ServerQueryDecoder.decode(raw.getQuery(), version);
        } catch (UnknownQueryException e) {
            unknownQuery(raw, e);
            return;
        }
        LedgerSnapshot held = snapshot;
        queryInFlight = true;
        offEventLoop(() -> {
            try {
                return new Answer(QueryResultEncoder.encodeBytes(query, held, version), null);
            } catch (UnknownQueryException e) {
                return new Answer(null, e);
            }
        }, answer -> {
            if (answer.unknown() != null) {
                unknownQuery(raw, answer.unknown());
            } else {
                reply(MsgResult.of(answer.result()));
            }
        }, this::queryReturned);
    }

    /** A query's encoded result, or why this server does not answer it. Equality and text follow the result's bytes. */
    record Answer(byte[] result, UnknownQueryException unknown) {

        @Override
        public boolean equals(Object o) {
            return o instanceof Answer(byte[] otherResult, UnknownQueryException otherUnknown)
                    && Arrays.equals(result, otherResult)
                    && Objects.equals(unknown, otherUnknown);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(result) + Objects.hashCode(unknown);
        }

        @Override
        public String toString() {
            return "Answer[result=" + (result != null ? HexUtil.encodeHexString(result) : "null")
                    + ", unknown=" + unknown + "]";
        }
    }

    /** As cardano-node does for a query it cannot decode: close the connection; the query is logged as received. */
    private void unknownQuery(RawQuery raw, UnknownQueryException e) {
        byte[] received = raw.getBytes();
        String hex = received != null ? HexUtil.encodeHexString(received) : e.queryHex();
        log.warn("Closing the connection on a local state query this server does not answer ({}): {}",
                e.getMessage(), hex);
        close("an unknown local state query");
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
            executor().execute(() -> closeQuietly(held));
        } catch (RejectedExecutionException _) {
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

    @Override
    public synchronized void disconnected() {
        releaseSnapshot();
        super.disconnected();
    }

    @Override
    public synchronized void reset() {
        releaseSnapshot();
        currentState = LocalStateQueryState.Idle;
    }
}
