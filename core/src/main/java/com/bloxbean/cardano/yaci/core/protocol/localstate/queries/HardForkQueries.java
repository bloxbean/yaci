package com.bloxbean.cardano.yaci.core.protocol.localstate.queries;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.UnsignedInteger;

/** Shared request shape of the QueryHardFork queries. */
final class HardForkQueries {
    private HardForkQueries() {
    }

    /** {@code [0, [2, [subQuery]]]}: BlockQuery, QueryHardFork, 0 GetInterpreter or 1 GetCurrentEra. */
    static Array hardFork(int subQuery) {
        Array sub = new Array();
        sub.add(new UnsignedInteger(subQuery));

        Array hardFork = new Array();
        hardFork.add(new UnsignedInteger(2));
        hardFork.add(sub);

        Array block = new Array();
        block.add(new UnsignedInteger(0));
        block.add(hardFork);
        return block;
    }
}
