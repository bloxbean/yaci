package com.bloxbean.cardano.yaci.core.util;

import co.nstant.in.cbor.CborException;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.RationalNumber;
import co.nstant.in.cbor.model.Special;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.exception.CborRuntimeException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An indefinite-length array (0x9f ... 0xff) is decoded with the closing BREAK kept as its last element, so that
 * re-encoding reproduces the source bytes. {@link CborSerializationUtil#arrayItems(Array)} gives the elements
 * without it, and tag 30 (rational number) accepts both framings.
 */
class IndefiniteLengthArrayCborTest {

    @Test
    void definiteArrayItemsAreReturnedUnchanged() {
        Array array = (Array) decode("820102");

        assertThat(CborSerializationUtil.arrayItems(array)).isSameAs(array.getDataItems())
                .containsExactly(new UnsignedInteger(1), new UnsignedInteger(2));
    }

    @Test
    void indefiniteArrayItemsExcludeTheBreak() {
        Array array = (Array) decode("9f0102ff");

        assertThat(array.isChunked()).isTrue();
        assertThat(array.getDataItems()).containsExactly(new UnsignedInteger(1), new UnsignedInteger(2), Special.BREAK);
        assertThat(CborSerializationUtil.arrayItems(array))
                .containsExactly(new UnsignedInteger(1), new UnsignedInteger(2));
    }

    @Test
    void arrayItemsDoesNotChangeTheArrayOrItsEncoding() {
        for (String hex : new String[]{"9f0102ff", "9f01d81845d8799f01ffff", "9f9f0102ff9f03ffff", "9fff", "80"}) {
            Array array = (Array) decode(hex);
            int size = array.getDataItems().size();

            CborSerializationUtil.arrayItems(array);

            assertThat(array.getDataItems()).hasSize(size);
            assertThat(encode(array)).as(hex).isEqualTo(hex);
        }
    }

    @Test
    void emptyIndefiniteArrayHasNoItems() {
        assertThat(CborSerializationUtil.arrayItems((Array) decode("9fff"))).isEmpty();
    }

    @Test
    void nestedIndefiniteArrays() {
        Array outer = (Array) decode("9f9f0102ff9f03ffff");

        List<DataItem> items = CborSerializationUtil.arrayItems(outer);
        assertThat(items).hasSize(2);
        assertThat(CborSerializationUtil.arrayItems((Array) items.get(0)))
                .containsExactly(new UnsignedInteger(1), new UnsignedInteger(2));
        assertThat(CborSerializationUtil.arrayItems((Array) items.get(1))).containsExactly(new UnsignedInteger(3));
    }

    @Test
    void onlyTheClosingBreakOfAnIndefiniteArrayIsRemoved() {
        // A definite array built in code is never trimmed, even if its last element is a BREAK.
        Array built = new Array().add(new UnsignedInteger(1)).add(Special.BREAK);

        assertThat(CborSerializationUtil.arrayItems(built)).hasSize(2);
    }

    @Test
    void definiteRationalNumber() {
        DataItem item = decode("d81e82011864");

        assertThat(item).isInstanceOf(RationalNumber.class);
        assertThat(CborSerializationUtil.toUnitInterval(item).getNumerator()).isEqualTo(BigInteger.ONE);
        assertThat(CborSerializationUtil.toUnitInterval(item).getDenominator()).isEqualTo(BigInteger.valueOf(100));
        assertThat(encode(item)).isEqualTo("d81e82011864");
    }

    @Test
    void indefiniteRationalNumber() {
        DataItem item = decode("d81e9f011864ff");

        assertThat(item).isInstanceOf(RationalNumber.class);
        assertThat(CborSerializationUtil.toUnitInterval(item).getNumerator()).isEqualTo(BigInteger.ONE);
        assertThat(CborSerializationUtil.toUnitInterval(item).getDenominator()).isEqualTo(BigInteger.valueOf(100));
        assertThat(encode(item)).isEqualTo("d81e9f011864ff");
    }

    @Test
    void rationalNumbersInsideArraysAndMaps() {
        Array array = (Array) decode("9fd81e9f0102ffd81e820304ff");
        assertThat(CborSerializationUtil.arrayItems(array)).allMatch(i -> i instanceof RationalNumber);

        co.nstant.in.cbor.model.Map map = (co.nstant.in.cbor.model.Map) decode("a101d81e9f0102ff");
        assertThat(map.get(new UnsignedInteger(1))).isInstanceOf(RationalNumber.class);
    }

    @Test
    void rationalNumberMustHaveTwoElements() {
        assertThatThrownBy(() -> decode("d81e9f010203ff")).isInstanceOf(CborRuntimeException.class)
                .hasRootCauseMessage("Error decoding RationalNumber: array size is not 2");
        assertThatThrownBy(() -> decode("d81e83010203")).isInstanceOf(CborRuntimeException.class)
                .hasRootCauseMessage("Error decoding RationalNumber: array size is not 2");
    }

    @Test
    void rationalNumberDecodingCanBeTurnedOff() throws CborException {
        ArrayCborDecoder decoder =
                new ArrayCborDecoder(new ByteArrayInputStream(HexUtil.decodeHexString("d81e82011864")));
        decoder.setAutoDecodeRationalNumbers(false);

        DataItem item = decoder.decodeNext();

        assertThat(decoder.isAutoDecodeRationalNumbers()).isFalse();
        assertThat(item).isNotInstanceOf(RationalNumber.class).isInstanceOf(Array.class);
        assertThat(item.getTag().getValue()).isEqualTo(30);
    }

    private static DataItem decode(String hex) {
        return CborSerializationUtil.deserializeOne(HexUtil.decodeHexString(hex));
    }

    private static String encode(DataItem item) {
        return HexUtil.encodeHexString(CborSerializationUtil.serialize(item, false));
    }
}
