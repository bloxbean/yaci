package com.bloxbean.cardano.yaci.core.util;

import co.nstant.in.cbor.CborDecoder;
import co.nstant.in.cbor.CborException;
import co.nstant.in.cbor.decoder.ArrayDecoder;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.Number;
import co.nstant.in.cbor.model.RationalNumber;
import co.nstant.in.cbor.model.Special;
import co.nstant.in.cbor.model.Tag;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/** Decodes consecutive nested arrays without consuming one Java stack frame per array. */
public final class ArrayCborDecoder extends CborDecoder {
    private final PushbackInputStream input;
    private final ArrayLengthDecoder lengths;
    // Keep allocation bounded even for an untrusted declared length.
    private int maxArrayPreallocationSize = 4096;
    // Tag 30 (rational number) is decoded here instead of by the library, which counts the BREAK of an
    // indefinite-length array as an element and so rejects #6.30([_ n, d]).
    private boolean decodeRationalNumbers = true;

    @Override
    public void setMaxPreallocationSize(int size) {
        super.setMaxPreallocationSize(size);
        maxArrayPreallocationSize = size;
    }

    @Override
    public boolean isAutoDecodeRationalNumbers() {
        return decodeRationalNumbers;
    }

    @Override
    public void setAutoDecodeRationalNumbers(boolean autoDecodeRationalNumbers) {
        this.decodeRationalNumbers = autoDecodeRationalNumbers;
    }

    public ArrayCborDecoder(InputStream input) {
        this(new PushbackInputStream(input));
    }

    private ArrayCborDecoder(PushbackInputStream input) {
        super(input);
        this.input = input;
        this.lengths = new ArrayLengthDecoder(this, input);
        super.setAutoDecodeRationalNumbers(false);
    }

    public static List<DataItem> decode(byte[] bytes) throws CborException {
        return new ArrayCborDecoder(new ByteArrayInputStream(bytes)).decode();
    }

    @Override
    public DataItem decodeNext() throws CborException {
        Deque<Frame> arrays = null;
        try {
            while (true) {
                int symbol = input.read();
                DataItem item;
                if (symbol == -1) {
                    if (arrays == null || arrays.isEmpty()) {
                        return null;
                    }
                    throw new CborException("Unexpected end of stream");
                }
                if ((symbol >>> 5) == 4) {
                    long length = lengths.length(symbol);
                    Array array = length >= 0 ? new Array((int) Math.min(length,
                            maxArrayPreallocationSize > 0 ? Math.min(maxArrayPreallocationSize, 4096) : 4096))
                            : new Array();
                    array.setChunked(length == -1);
                    if (length > 0 || (length == -1 && isAutoDecodeInfinitiveArrays())) {
                        if (arrays == null) {
                            arrays = new ArrayDeque<>();
                        }
                        arrays.push(new Frame(array, length));
                        continue;
                    }
                    item = array;
                } else {
                    input.unread(symbol);
                    // Maps, tags and scalar semantics remain those of the library. Its calls
                    // back into decodeNext also use this iterative array implementation.
                    item = rationalNumber(super.decodeNext());
                }
                while (arrays != null && !arrays.isEmpty()) {
                    Frame frame = arrays.peek();
                    frame.array.add(item);
                    if (frame.remaining == -1) {
                        if (!Special.BREAK.equals(item)) {
                            break;
                        }
                    } else if (--frame.remaining != 0) {
                        break;
                    }
                    item = arrays.pop().array;
                }
                if (arrays == null || arrays.isEmpty()) {
                    return item;
                }
            }
        } catch (IOException e) {
            throw new CborException(e);
        }
    }

    /**
     * Same result and checks as the library's rational number decoding, except that the elements are counted
     * without the BREAK of an indefinite-length array. That framing is kept, so re-encoding writes it again.
     * The library attaches the tag it has just read at the end of an item's tag chain; tag 30 there marks
     * a rational number.
     */
    private DataItem rationalNumber(DataItem item) throws CborException {
        if (!decodeRationalNumbers || item == null || !item.hasTag() || item instanceof RationalNumber) {
            return item;
        }
        Tag outer = item.getTag();
        while (outer.hasTag()) {
            outer = outer.getTag();
        }
        if (outer.getValue() != 30) {
            return item;
        }
        if (!(item instanceof Array)) {
            throw new CborException("Error decoding RationalNumber: not an array");
        }
        Array array = (Array) item;
        List<DataItem> items = CborSerializationUtil.arrayItems(array);
        if (items.size() != 2) {
            throw new CborException("Error decoding RationalNumber: array size is not 2");
        }
        if (!(items.get(0) instanceof Number)) {
            throw new CborException("Error decoding RationalNumber: first data item is not a number");
        }
        if (!(items.get(1) instanceof Number)) {
            throw new CborException("Error decoding RationalNumber: second data item is not a number");
        }
        RationalNumber rational = new RationalNumber((Number) items.get(0), (Number) items.get(1));
        if (array.isChunked()) {
            rational.setChunked(true);
            rational.add(Special.BREAK);
        }
        return rational;
    }

    private static final class Frame {
        private final Array array;
        private long remaining;

        private Frame(Array array, long remaining) {
            this.array = array;
            this.remaining = remaining;
        }
    }

    private static final class ArrayLengthDecoder extends ArrayDecoder {
        private ArrayLengthDecoder(CborDecoder decoder, InputStream input) {
            super(decoder, input);
        }

        private long length(int symbol) throws CborException {
            return getLength(symbol);
        }
    }
}
