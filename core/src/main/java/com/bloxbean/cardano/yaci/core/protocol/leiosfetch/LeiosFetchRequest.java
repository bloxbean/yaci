package com.bloxbean.cardano.yaci.core.protocol.leiosfetch;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockRequest;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxsRequest;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;

/**
 * One request of {@link PipelinedLeiosFetchAgent}: the message to write, the reply bytes it expects (the credit it
 * holds against the byte cap while written and unanswered), and the future its reply completes.
 * <p>
 * {@code settled}, if set, is told once, with {@code expectedBytes}, when the request no longer holds anything on the
 * connection: its reply was received (or drained and discarded), the connection closed, or it was never written. A
 * caller's own budget releases a written request's credit there, also when it gave up the request (ADR 0018 D5).
 */
record LeiosFetchRequest(Message message, long expectedBytes, CompletableFuture<LeiosRawCbor> reply,
                         LongConsumer settled, AtomicBoolean done) {

    LeiosFetchRequest(Message message, long expectedBytes) {
        this(message, expectedBytes, null);
    }

    LeiosFetchRequest(Message message, long expectedBytes, LongConsumer settled) {
        this(message, Math.max(0, expectedBytes), new CompletableFuture<>(), settled, new AtomicBoolean());
    }

    /** The request no longer holds anything on the connection: tells {@code settled}, once. */
    void settle() {
        if (settled == null || !done.compareAndSet(false, true))
            return;
        try {
            settled.accept(expectedBytes);
        } catch (RuntimeException e) { //a caller's hook never stops replies, writes or other settlements
            org.slf4j.LoggerFactory.getLogger(LeiosFetchRequest.class).warn("A LeiosFetch settle hook failed", e);
        }
    }

    /** The payload of {@code reply} if it answers this request, else null. */
    LeiosRawCbor payloadOf(Message reply) {
        if (message instanceof MsgLeiosBlockRequest && reply instanceof MsgLeiosBlock block)
            return block.getEndorserBlock();
        if (message instanceof MsgLeiosBlockTxsRequest && reply instanceof MsgLeiosBlockTxs txs)
            return txs.getTxList();
        return null;
    }
}
