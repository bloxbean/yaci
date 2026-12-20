package com.bloxbean.cardano.yaci.core.protocol.localstate.queries;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Query;

/** QueryHardFork GetCurrentEra: {@code [0, [2, [1]]]}. Not wrapped in QueryIfCurrent. */
public class CurrentEraQuery implements Query<CurrentEraQueryResult> {

    @Override
    public DataItem serialize(AcceptVersion protocolVersion) {
        return HardForkQueries.hardFork(1);
    }

    @Override
    public CurrentEraQueryResult deserializeResult(AcceptVersion protocolVersion, DataItem[] di) {
        // [4, eraIndex]; result shape pinned by golden transcript (plan Task 3/6)
        DataItem era = ((Array) di[0]).getDataItems().get(1);
        return new CurrentEraQueryResult(Era.fromInt(((UnsignedInteger) era).getValue().intValue()));
    }
}
