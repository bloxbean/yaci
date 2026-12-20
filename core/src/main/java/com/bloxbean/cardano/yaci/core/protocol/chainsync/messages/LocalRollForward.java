package com.bloxbean.cardano.yaci.core.protocol.chainsync.messages;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.LocalRollForwardSerializer;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
public class LocalRollForward implements Message {
    private ByronEbBlock byronEbBlock;
    private ByronMainBlock byronBlock;
    private Block block;
    private Tip tip;
    /** The block item exactly as it goes on the wire; set only on the server side, see {@link #ofRawBlock}. */
    private byte[] rawBlock;

    /** A RollForward as a client decodes it. */
    public LocalRollForward(ByronEbBlock byronEbBlock, ByronMainBlock byronBlock, Block block, Tip tip) {
        this.byronEbBlock = byronEbBlock;
        this.byronBlock = byronBlock;
        this.block = block;
        this.tip = tip;
    }

    /**
     * A RollForward a server sends: {@code serialize()} writes {@code [2, wrappedBlock, tip]} with
     * {@code wrappedBlock} copied byte-for-byte, so it must already be one complete CBOR data item.
     */
    public static LocalRollForward ofRawBlock(byte[] wrappedBlock, Tip tip) {
        LocalRollForward rollForward = new LocalRollForward(null, null, null, tip);
        rollForward.rawBlock = java.util.Objects.requireNonNull(wrappedBlock, "wrappedBlock");
        return rollForward;
    }

    @Override
    public byte[] serialize() {
        return LocalRollForwardSerializer.INSTANCE.serialize(this);
    }

    @Override
    public String toString() {
        return "RollForward{" +
                "block=" + block +
                ", tip=" + tip +
                '}';
    }
}
