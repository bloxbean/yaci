package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;

/**
 * A block BlockFetch delivered for a range, in the model it was read in (exactly one of the three is set), with its
 * {@link RangeHeader} for verification against the expected point (ADR 0018 I-Range), and its bytes as sent: a
 * listener exception on it becomes an {@code onParsingError} carrying them, as {@code BlockfetchAgent} builds it today.
 */
record RangeBlock(RangeHeader header, byte[] bytes, Block block, ByronMainBlock byronBlock,
                  ByronEbBlock byronEbBlock) {

    static RangeBlock of(Block block, byte[] bytes) {
        return new RangeBlock(RangeHeader.of(block.getHeader().getHeaderBody()), bytes, block, null, null);
    }

    static RangeBlock of(ByronMainBlock block, byte[] bytes) {
        return new RangeBlock(RangeHeader.of(block.getHeader()), bytes, null, block, null);
    }

    static RangeBlock of(ByronEbBlock block, byte[] bytes) {
        return new RangeBlock(RangeHeader.of(block.getHeader()), bytes, null, null, block);
    }

    int size() {
        return bytes != null ? bytes.length : 0;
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

    /**
     * The {@code onParsingError} for a listener exception on this block, as {@code BlockfetchAgent} makes it: the
     * block's bytes, and its number read from a post-Byron header (none for Byron).
     */
    BlockParseRuntimeException parsingError(RuntimeException e) {
        return new BlockParseRuntimeException(block != null ? header.blockNo() : null, bytes, e);
    }
}
