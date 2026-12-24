package com.bloxbean.cardano.yaci.core.protocol.localstate.queries;

import com.bloxbean.cardano.yaci.core.protocol.localstate.api.QueryResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary;

import java.util.List;

public record InterpreterQueryResult(List<EraSummary> eras) implements QueryResult {
}
