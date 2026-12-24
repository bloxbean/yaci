package com.bloxbean.cardano.yaci.core.protocol.localstate.queries;

import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.QueryResult;

import java.util.Map;

/** @param outputs each found input with its output's CBOR, unparsed */
public record UtxoByTxInQueryResult(Map<TransactionInput, byte[]> outputs) implements QueryResult {
}
