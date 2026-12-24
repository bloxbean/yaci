package com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import com.bloxbean.cardano.yaci.core.common.EraUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.model.serializers.ByronBlockSerializer;
import com.bloxbean.cardano.yaci.core.model.serializers.ByronEbBlockSerializer;
import com.bloxbean.cardano.yaci.core.protocol.Serializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.LocalRollForward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;

import java.io.ByteArrayOutputStream;
import java.util.List;

import static com.bloxbean.cardano.yaci.core.util.CborSerializationUtil.toInt;

public enum LocalRollForwardSerializer implements Serializer<LocalRollForward> {
    INSTANCE;

    public LocalRollForward deserialize(byte[] bytes) {
        Array contentArr = (Array)CborSerializationUtil.deserializeOne(bytes);
        List<DataItem> contentDI = contentArr.getDataItems();
        int rollForwardType = toInt(contentDI.get(0));

        ByteString blockContent = (ByteString) contentDI.get(1);
        byte[] blockBytes = blockContent.getBytes();
        int eraValue = EraUtil.getEraValue(blockBytes);
        Era era = EraUtil.getEra(eraValue);

        Block block = null;
        ByronEbBlock byronEbBlock = null;
        ByronMainBlock byronMainBlock = null;
        if (era == Era.Byron) {
            if (eraValue == 0) {
                byronEbBlock = ByronEbBlockSerializer.INSTANCE.deserialize(blockBytes);
            } else {
                byronMainBlock = ByronBlockSerializer.INSTANCE.deserialize(blockBytes);
            }
        } else {
            block = BlockSerializer.INSTANCE.deserialize(blockBytes);
        }

        Tip tip = TipSerializer.INSTANCE.deserializeDI(contentDI.get(2));
        return new LocalRollForward(byronEbBlock, byronMainBlock, block, tip);
    }

    /**
     * Writes {@code [2, tag24(bstr(block)), tip]}, the form cardano-node sends, with the block copied byte-for-byte
     * from {@link LocalRollForward#getRawBlock()} inside the tag: a block is served as stored, never decoded and
     * re-encoded, so it stays byte-identical to what the producer signed and hashed.
     */
    @Override
    public byte[] serialize(LocalRollForward object) {
        byte[] block = object.getRawBlock();
        if (block == null)
            throw new IllegalArgumentException("A LocalRollForward is written only from its raw block bytes");
        if (object.getTip() == null)
            throw new IllegalArgumentException("A LocalRollForward needs a tip");
        byte[] tip = CborSerializationUtil.serialize(TipSerializer.INSTANCE.serializeDI(object.getTip()));
        ByteArrayOutputStream out = new ByteArrayOutputStream(16 + block.length + tip.length);
        out.write(0x83); // array(3)
        out.write(0x02); // MsgRollForward
        out.write(0xd8);
        out.write(0x18); // tag 24: CBOR-in-CBOR
        writeByteStringHeader(out, block.length);
        out.writeBytes(block);
        out.writeBytes(tip);
        return out.toByteArray();
    }

    /** A definite-length byte string header (major type 2) in its shortest form, as cardano-node writes it. */
    private static void writeByteStringHeader(ByteArrayOutputStream out, int length) {
        if (length < 24) {
            out.write(0x40 | length);
        } else if (length < 0x100) {
            out.write(0x58);
            out.write(length);
        } else if (length < 0x10000) {
            out.write(0x59);
            out.write(length >> 8);
            out.write(length);
        } else {
            out.write(0x5a);
            out.write(length >>> 24);
            out.write(length >> 16);
            out.write(length >> 8);
            out.write(length);
        }
    }

    /** No data-item form: it would re-encode the block. Use {@link #serialize(LocalRollForward)}. */
    @Override
    public DataItem serializeDI(LocalRollForward object) {
        throw new UnsupportedOperationException("LocalRollForward is serialized from raw block bytes only");
    }
}
