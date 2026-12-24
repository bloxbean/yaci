package com.bloxbean.cardano.yaci.helper;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.Map;
import co.nstant.in.cbor.model.SimpleValue;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.common.GenesisConfig;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.model.serializers.ByronBlockSerializer;
import com.bloxbean.cardano.yaci.core.model.serializers.ByronEbBlockSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * A synthetic block for range tests: its BlockFetch bytes ({@code [era, block]}), the wrapped header a ChainSync
 * roll forward carries, and its place on a chain. Babbage blocks are built from scratch; Byron main blocks are a real
 * mainnet block with its header's parent, slot and difficulty replaced; Byron epoch-boundary blocks are minimal. The
 * hashes are those Yaci's serializers compute, so a block's header and its body agree.
 */
record RangeTestBlock(Point point, long blockNo, String prevHash, byte[] blockBytes, byte[] wrappedHeader,
                      boolean byron) {

    String hash() {
        return point.getHash();
    }

    /** A Babbage block. {@code variant} makes a sibling (a fork block) with the same number and slot. */
    static RangeTestBlock babbage(long blockNo, long slot, String prevHash, long bodySize, int variant) {
        Array body = new Array();
        body.add(new UnsignedInteger(blockNo));
        body.add(new UnsignedInteger(slot));
        body.add(prevHash != null ? new ByteString(HexUtil.decodeHexString(prevHash)) : SimpleValue.NULL);
        body.add(new ByteString(bytes(32, variant)));
        body.add(new ByteString(bytes(32, 1)));
        body.add(new Array().add(new ByteString(bytes(64, 2))).add(new ByteString(bytes(80, 3))));
        body.add(new UnsignedInteger(bodySize));
        body.add(new ByteString(bytes(32, 4)));
        body.add(new Array().add(new ByteString(bytes(32, 5))).add(new UnsignedInteger(1))
                .add(new UnsignedInteger(100)).add(new ByteString(bytes(64, 6))));
        body.add(new Array().add(new UnsignedInteger(8)).add(new UnsignedInteger(0)));
        Array header = new Array().add(body).add(new ByteString(bytes(448, 7)));
        byte[] headerBytes = CborSerializationUtil.serialize(header);

        Array block = new Array().add(header).add(new Array()).add(new Array()).add(new Map()).add(new Array());
        byte[] blockBytes = CborSerializationUtil.serialize(new Array().add(new UnsignedInteger(6)).add(block));
        String hash = BlockSerializer.INSTANCE.deserialize(blockBytes).getHeader().getHeaderBody().getBlockHash();

        ByteString wrapped = new ByteString(headerBytes);
        wrapped.setTag(24);
        byte[] wrappedHeader = CborSerializationUtil.serialize(new Array().add(new UnsignedInteger(5)).add(wrapped));
        return new RangeTestBlock(new Point(slot, hash), blockNo, prevHash, blockBytes, wrappedHeader, false);
    }

    /**
     * A real post-Byron block, as BlockFetch serves it ({@code [era, [header, ...]]}): its roll forward carries the
     * header's original bytes, so both hash alike.
     */
    static RangeTestBlock fromBlockBytes(byte[] blockBytes) {
        var header = BlockSerializer.INSTANCE.deserialize(blockBytes).getHeader().getHeaderBody();
        int era = blockBytes[1] & 0xFF; //0x82, the era (a one-byte integer), the block's array head, the header
        int headerStart = 3;
        java.io.ByteArrayInputStream in = new java.io.ByteArrayInputStream(blockBytes, headerStart,
                blockBytes.length - headerStart);
        try {
            new co.nstant.in.cbor.CborDecoder(in).decodeNext();
        } catch (co.nstant.in.cbor.CborException e) {
            throw new IllegalStateException(e);
        }
        int headerEnd = blockBytes.length - in.available();
        ByteString wrapped = new ByteString(Arrays.copyOfRange(blockBytes, headerStart, headerEnd));
        wrapped.setTag(24);
        byte[] wrappedHeader = CborSerializationUtil.serialize(new Array().add(new UnsignedInteger(era - 1))
                .add(wrapped));
        return new RangeTestBlock(new Point(header.getSlot(), header.getBlockHash()), header.getBlockNumber(),
                header.getPrevHash(), blockBytes, wrappedHeader, false);
    }

    /** A Byron main block at {@code epoch}/{@code slotInEpoch} with the given difficulty. */
    static RangeTestBlock byronMain(long epoch, long slotInEpoch, long difficulty, String prevHash) {
        Array envelope = (Array) CborSerializationUtil.deserializeOne(byronTemplate());
        Array main = (Array) envelope.getDataItems().get(1);
        Array header = (Array) main.getDataItems().get(0);
        header.getDataItems().set(1, new ByteString(HexUtil.decodeHexString(prevHash)));
        Array consensus = (Array) header.getDataItems().get(3);
        consensus.getDataItems().set(0,
                new Array().add(new UnsignedInteger(epoch)).add(new UnsignedInteger(slotInEpoch)));
        consensus.getDataItems().set(2, new Array().add(new UnsignedInteger(BigInteger.valueOf(difficulty))));
        byte[] blockBytes = CborSerializationUtil.serialize(envelope);
        ByronMainBlock parsed = ByronBlockSerializer.INSTANCE.deserialize(blockBytes);
        long slot = GenesisConfig.getInstance().absoluteSlot(Era.Byron, epoch, slotInEpoch);
        return new RangeTestBlock(new Point(slot, parsed.getHeader().getBlockHash()), difficulty, prevHash, blockBytes,
                byronWrappedHeader(1, header), true);
    }

    /** A Byron epoch-boundary block: it shares its predecessor's difficulty and the first slot of its epoch. */
    static RangeTestBlock byronBoundary(long epoch, long difficulty, String prevHash) {
        Array header = new Array()
                .add(new UnsignedInteger(764824073))
                .add(new ByteString(HexUtil.decodeHexString(prevHash)))
                .add(new ByteString(bytes(32, 9)))
                .add(new Array().add(new UnsignedInteger(epoch))
                        .add(new Array().add(new UnsignedInteger(BigInteger.valueOf(difficulty)))))
                .add(new Array().add(new Map()));
        Array block = new Array().add(header).add(new Array()).add(new Array().add(new Map()));
        byte[] blockBytes = CborSerializationUtil.serialize(new Array().add(new UnsignedInteger(0)).add(block));
        ByronEbBlock parsed = ByronEbBlockSerializer.INSTANCE.deserialize(blockBytes);
        long slot = GenesisConfig.getInstance().absoluteSlot(Era.Byron, epoch, 0);
        return new RangeTestBlock(new Point(slot, parsed.getHeader().getBlockHash()), difficulty, prevHash, blockBytes,
                byronWrappedHeader(0, header), true);
    }

    private static byte[] byronWrappedHeader(int kind, Array header) {
        ByteString headerBytes = new ByteString(CborSerializationUtil.serialize(header));
        headerBytes.setTag(24);
        Array prefixAndHeader = new Array()
                .add(new Array().add(new UnsignedInteger(kind)).add(new UnsignedInteger(0)))
                .add(headerBytes);
        return CborSerializationUtil.serialize(new Array().add(new UnsignedInteger(0)).add(prefixAndHeader));
    }

    private static byte[] template;

    private static synchronized byte[] byronTemplate() {
        if (template == null) {
            for (String base : new String[]{"../core/src/test/resources/block", "core/src/test/resources/block"}) {
                Path path = Path.of(base, "byron-main.txt");
                if (Files.exists(path)) {
                    try {
                        template = HexUtil.decodeHexString(Files.readString(path).trim());
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
            if (template == null)
                throw new IllegalStateException("byron-main.txt not found");
        }
        return template.clone();
    }

    private static byte[] bytes(int length, int seed) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) seed);
        return bytes;
    }

    /** A hash no block has. */
    static String unknownHash() {
        return "ab".repeat(32);
    }
}
