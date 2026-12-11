package com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages;

import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosTxBitmap;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.serializers.LeiosFetchSerializers;

import java.util.Objects;

public class MsgLeiosBlockTxsRequest implements Message {
    /** The prototype uses integer masks. V16 uses eight bytes per sparse bitmap window. */
    public enum BitmapEncoding { UINT64, BYTE_STRING }

    private final BitmapEncoding encoding;
    private final LeiosPoint point;
    private final LeiosTxBitmap bitmap;

    public MsgLeiosBlockTxsRequest(LeiosPoint point, LeiosTxBitmap bitmap) {
        this(point, bitmap, BitmapEncoding.UINT64);
    }

    public MsgLeiosBlockTxsRequest(LeiosPoint point, LeiosTxBitmap bitmap, BitmapEncoding encoding) {
        this.encoding = Objects.requireNonNull(encoding, "encoding");
        this.point = Objects.requireNonNull(point, "point");
        this.bitmap = Objects.requireNonNull(bitmap, "bitmap");
    }

    public BitmapEncoding getEncoding() {
        return encoding;
    }

    /**
     * The request as it is written on a connection whose handshake accepted {@code n2nVersion}: from N2N V16 the
     * bitmap's windows are eight-byte strings, before it (the Musashi prototype) integers. A request made before its
     * connection's handshake is built with the default encoding and converted when written.
     *
     * @param n2nVersion the accepted node-to-node version
     * @return this request, or a copy with the encoding of that version
     */
    public MsgLeiosBlockTxsRequest forVersion(long n2nVersion) {
        BitmapEncoding wanted = n2nVersion >= N2NVersionTableConstant.PROTOCOL_V16
                ? BitmapEncoding.BYTE_STRING : BitmapEncoding.UINT64;
        return wanted == encoding ? this : new MsgLeiosBlockTxsRequest(point, bitmap, wanted);
    }

    public LeiosPoint getPoint() {
        return point;
    }

    public LeiosTxBitmap getBitmap() {
        return bitmap;
    }

    @Override
    public byte[] serialize() {
        return LeiosFetchSerializers.MsgLeiosBlockTxsRequestSerializer.INSTANCE.serialize(this);
    }
}
