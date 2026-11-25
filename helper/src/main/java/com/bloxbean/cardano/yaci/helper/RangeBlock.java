package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;

/**
 * A block BlockFetch delivered for a range, in the model it was read in (exactly one of the three is set), with its
 * {@link RangeHeader} for verification against the expected point (ADR 0018 I-Range).
 */
record RangeBlock(RangeHeader header, Block block, ByronMainBlock byronBlock, ByronEbBlock byronEbBlock) {

    static RangeBlock of(Block block) {
        return new RangeBlock(RangeHeader.of(block.getHeader().getHeaderBody()), block, null, null);
    }

    static RangeBlock of(ByronMainBlock block) {
        return new RangeBlock(RangeHeader.of(block.getHeader()), null, block, null);
    }

    static RangeBlock of(ByronEbBlock block) {
        return new RangeBlock(RangeHeader.of(block.getHeader()), null, null, block);
    }

    /** Hands the block on as {@code BlockfetchAgent} would have. */
    void deliverTo(BlockfetchAgentListener listener) {
        if (block != null)
            listener.blockFound(block);
        else if (byronBlock != null)
            listener.byronBlockFound(byronBlock);
        else
            listener.byronEbBlockFound(byronEbBlock);
    }
}
