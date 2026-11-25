package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;

/**
 * A block BlockFetch delivered for a range, in the model it was read in (exactly one of the three is set), with its
 * {@link RangeHeader} for verification against the expected point (ADR 0018 I-Range), and its size as sent.
 */
record RangeBlock(RangeHeader header, int size, Block block, ByronMainBlock byronBlock, ByronEbBlock byronEbBlock) {

    static RangeBlock of(Block block, int size) {
        return new RangeBlock(RangeHeader.of(block.getHeader().getHeaderBody()), size, block, null, null);
    }

    static RangeBlock of(ByronMainBlock block, int size) {
        return new RangeBlock(RangeHeader.of(block.getHeader()), size, null, block, null);
    }

    static RangeBlock of(ByronEbBlock block, int size) {
        return new RangeBlock(RangeHeader.of(block.getHeader()), size, null, null, block);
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
