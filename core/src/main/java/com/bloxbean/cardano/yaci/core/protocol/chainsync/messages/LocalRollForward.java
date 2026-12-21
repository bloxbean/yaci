package com.bloxbean.cardano.yaci.core.protocol.chainsync.messages;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.LocalRollForwardSerializer;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.Objects;

@Getter
@NoArgsConstructor
public class LocalRollForward implements Message {
    private ByronEbBlock byronEbBlock;
    private ByronMainBlock byronBlock;
    private Block block;
    private Tip tip;
    /** The block as stored, the MsgBlock payload {@code [era, block]}; set only on the server side, see {@link #ofRawBlock}. */
    private byte[] rawBlock;

    /** A RollForward as a client decodes it. */
    public LocalRollForward(ByronEbBlock byronEbBlock, ByronMainBlock byronBlock, Block block, Tip tip) {
        this.byronEbBlock = byronEbBlock;
        this.byronBlock = byronBlock;
        this.block = block;
        this.tip = tip;
    }

    /**
     * A RollForward a server sends. {@code wrappedBlock} is the era-wrapped block {@code [era, block]} as block-fetch
     * stores it (a node-to-node MsgBlock's payload, without its tag 24); {@code serialize()} writes
     * {@code [2, tag24(bstr(wrappedBlock)), tip]} with those bytes copied byte-for-byte inside the tag.
     */
    public static LocalRollForward ofRawBlock(byte[] wrappedBlock, Tip tip) {
        LocalRollForward rollForward = new LocalRollForward(null, null, null, tip);
        rollForward.rawBlock = Objects.requireNonNull(wrappedBlock, "wrappedBlock");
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
