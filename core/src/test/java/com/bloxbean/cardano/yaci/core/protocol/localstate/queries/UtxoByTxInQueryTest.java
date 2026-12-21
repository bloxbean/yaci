package com.bloxbean.cardano.yaci.core.protocol.localstate.queries;

import co.nstant.in.cbor.model.DataItem;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2CVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.ServerQuery;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class UtxoByTxInQueryTest {
    private static final AcceptVersion V23 =
            new AcceptVersion(N2CVersionTableConstant.PROTOCOL_V23, new N2CVersionData(1, false));
    private static final AcceptVersion V16 =
            new AcceptVersion(N2CVersionTableConstant.PROTOCOL_V16, new N2CVersionData(1, false));
    private static final String H1 = "11".repeat(32);
    private static final String H2 = "22".repeat(32);

    private static Set<TransactionInput> unsorted() {
        Set<TransactionInput> s = new LinkedHashSet<>();
        s.add(new TransactionInput(H2, 0));
        s.add(new TransactionInput(H1, 5));
        s.add(new TransactionInput(H1, 1));
        return s;
    }

    private static String in(String hash, int ix) {
        return "82" + "5820" + hash + String.format("%02x", ix);
    }

    @Test
    void encodesSortedInputSet() {
        // [0, [0, [6, [15, 258([ [H1,1], [H1,5], [H2,0] ])]]]]
        String expected = "82" + "00" + "82" + "00" + "82" + "06" + "82" + "0f"
                + "d90102" + "83" + in(H1, 1) + in(H1, 5) + in(H2, 0);

        DataItem di = new UtxoByTxInQuery(Era.Conway, unsorted()).serialize(V23);

        assertThat(HexUtil.encodeHexString(CborSerializationUtil.serialize(di))).isEqualTo(expected);
    }

    /**
     * Haskell's derived Ord on TxIn: hash bytes compared unsigned (a byte 0x80 or above sorts after 0x7f, where a
     * signed Java byte would put it first), then the index as a number (256 after 255, though its CBOR is longer).
     */
    @Test
    void sortsHashUnsignedThenIndexNumerically() {
        String low = "7f" + "00".repeat(31);
        String high = "80" + "00".repeat(31);
        Set<TransactionInput> inputs = new LinkedHashSet<>();
        inputs.add(new TransactionInput(high, 0));
        inputs.add(new TransactionInput(low, 256));
        inputs.add(new TransactionInput(low, 255));
        inputs.add(new TransactionInput(low, 1));

        String expected = "d90102" + "84"
                + "82" + "5820" + low + "01"
                + "82" + "5820" + low + "18ff"
                + "82" + "5820" + low + "190100"
                + "82" + "5820" + high + "00";

        DataItem di = new UtxoByTxInQuery(Era.Conway, inputs).serialize(V23);
        assertThat(HexUtil.encodeHexString(CborSerializationUtil.serialize(di))).endsWith(expected);

        // the server decodes the set into the same order, from the one comparator both sides share
        assertThat(new ServerQuery.UtxoByTxIn(Era.Conway, inputs).inputs()).containsExactly(
                new TransactionInput(low, 1), new TransactionInput(low, 255), new TransactionInput(low, 256),
                new TransactionInput(high, 0));
    }

    @Test
    void omitsTagBeforeV17() {
        DataItem di = new UtxoByTxInQuery(Era.Conway, unsorted()).serialize(V16);
        assertThat(HexUtil.encodeHexString(CborSerializationUtil.serialize(di)))
                .contains("0f" + "83" + in(H1, 1));
    }

    @Test
    void decodesOutputsKeepingRawCbor() {
        String output = "a2" + "00" + "581d60" + "00".repeat(28) + "01" + "1a000f4240";
        // [4, [ {[H1,1]: output} ]]
        String result = "8204" + "81" + "a1" + in(H1, 1) + output;

        UtxoByTxInQueryResult r = new UtxoByTxInQuery(Era.Conway, unsorted())
                .deserializeResult(V23, CborSerializationUtil.deserialize(HexUtil.decodeHexString(result)));

        assertThat(r.outputs()).hasSize(1);
        byte[] bytes = r.outputs().get(new TransactionInput(H1, 1));
        assertThat(HexUtil.encodeHexString(bytes)).isEqualTo(output);
    }

    @Test
    void decodesEmptyMap() {
        UtxoByTxInQueryResult r = new UtxoByTxInQuery(Era.Conway, Set.of())
                .deserializeResult(V23, CborSerializationUtil.deserialize(HexUtil.decodeHexString("8204" + "81" + "a0")));
        assertThat(r.outputs()).isEmpty();
    }

    private String roundTrip(String output) {
        String result = "8204" + "81" + "a1" + in(H1, 1) + output;
        UtxoByTxInQueryResult r = new UtxoByTxInQuery(Era.Conway, unsorted())
                .deserializeResult(V23, CborSerializationUtil.deserialize(HexUtil.decodeHexString(result)));
        return HexUtil.encodeHexString(r.outputs().get(new TransactionInput(H1, 1)));
    }

    @Test
    void keepsUnsortedMapKeysOfTheOutput() {
        // post-Alonzo output map with keys in order 1, 0 (canonical order would be 0, 1)
        String output = "a2" + "01" + "1a000f4240" + "00" + "581d60" + "00".repeat(28);
        assertThat(roundTrip(output)).isEqualTo(output);
    }

    @Test
    void keepsIndefiniteLengthArrayInTheOutput() {
        // legacy output [addr, [coin, {}]] with the value as an indefinite-length array
        String output = "82" + "581d60" + "00".repeat(28) + "9f" + "1a000f4240" + "a0" + "ff";
        assertThat(roundTrip(output)).isEqualTo(output);
    }
}
