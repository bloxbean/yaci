package com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model;

import java.math.BigInteger;
import java.util.OptionalLong;

/**
 * One era of the hard-fork interpreter (GetInterpreter): where it starts, where it ends and its parameters.
 *
 * @param start  first bound of the era
 * @param end    bound that closes the era, or {@code null} for the open, current era
 * @param params era parameters
 */
public record EraSummary(Bound start, Bound end, EraParams params) {

    /**
     * A point where an era starts or ends.
     *
     * @param time  the integer cardano-node sends as relative time (its unit is pinned by the golden transcript)
     * @param slot  absolute slot
     * @param epoch epoch number
     */
    public record Bound(BigInteger time, long slot, long epoch) {
    }

    /**
     * @param epochSize     slots per epoch
     * @param slotLengthMs  slot length in milliseconds
     * @param safeZone      slots after the ledger tip in which the era cannot end; empty when the safe zone is
     *                      unsafe/indefinite
     * @param genesisWindow genesis window in slots
     */
    public record EraParams(long epochSize, long slotLengthMs, OptionalLong safeZone, long genesisWindow) {
    }
}
