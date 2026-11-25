package com.bloxbean.cardano.yaci.core.protocol.leiosfetch;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockRequest;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxsRequest;

import java.util.concurrent.CompletableFuture;

/**
 * One request of {@link PipelinedLeiosFetchAgent}: the message to write, the reply bytes it expects (the credit it
 * holds against the byte cap while written and unanswered), and the future its reply completes.
 */
record LeiosFetchRequest(Message message, long expectedBytes, CompletableFuture<LeiosRawCbor> reply) {

    LeiosFetchRequest(Message message, long expectedBytes) {
        this(message, Math.max(0, expectedBytes), new CompletableFuture<>());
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
