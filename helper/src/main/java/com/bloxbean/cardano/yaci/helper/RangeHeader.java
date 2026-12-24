package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.common.GenesisConfig;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.core.model.byron.ByronBlockHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbHead;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.RollForward;

import java.util.Objects;

/**
 * A block's place on a range's path (ADR 0018 D4): its point, its block number, its parent's hash and its body size.
 * <ul>
 *   <li>In Byron the block number is the {@code difficulty}: an epoch-boundary block shares its predecessor's.</li>
 *   <li>Byron headers give no body size, so it is 0 there and Byron windows are bounded by count.</li>
 *   <li>Points are computed as {@code BlockfetchAgent} computes them, so a header and its body compare equal.</li>
 * </ul>
 */
record RangeHeader(Point point, long blockNo, String prevHash, long bodySize, boolean epochBoundary) {

    String hash() {
        return point.getHash();
    }

    long slot() {
        return point.getSlot();
    }

    boolean is(Point other) {
        return other != null && point.getSlot() == other.getSlot() && Objects.equals(point.getHash(), other.getHash());
    }

    /** The header of a ChainSync roll forward, in whichever era it is. */
    static RangeHeader of(RollForward forward) {
        if (forward.getBlockHeader() != null)
            return of(forward.getBlockHeader().getHeaderBody());
        if (forward.getByronBlockHead() != null)
            return of(forward.getByronBlockHead());
        if (forward.getByronEbHead() != null)
            return of(forward.getByronEbHead());
        throw new IllegalArgumentException("A roll forward without a header");
    }

    static RangeHeader of(HeaderBody body) {
        return new RangeHeader(new Point(body.getSlot(), body.getBlockHash()), body.getBlockNumber(),
                body.getPrevHash(), body.getBlockBodySize(), false);
    }

    static RangeHeader of(ByronBlockHead head) {
        long slot = GenesisConfig.getInstance().absoluteSlot(Era.Byron,
                head.getConsensusData().getSlotId().getEpoch(), head.getConsensusData().getSlotId().getSlot());
        return new RangeHeader(new Point(slot, head.getBlockHash()),
                head.getConsensusData().getDifficulty().longValueExact(), head.getPrevBlock(), 0, false);
    }

    static RangeHeader of(ByronEbHead head) {
        long slot = GenesisConfig.getInstance().absoluteSlot(Era.Byron, head.getConsensusData().getEpoch(), 0);
        return new RangeHeader(new Point(slot, head.getBlockHash()),
                head.getConsensusData().getDifficulty().longValueExact(), head.getPrevBlock(), 0, true);
    }
}
