package com.bloxbean.cardano.yaci.core.protocol.localstate.queries;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.QueryResult;

/** @param point the ledger tip; {@link Point#ORIGIN} at origin */
public record LedgerTipQueryResult(Point point) implements QueryResult {
}
