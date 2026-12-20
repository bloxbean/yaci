package com.bloxbean.cardano.yaci.core.protocol.localstate.queries;

import co.nstant.in.cbor.model.DataItem;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2CVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * QueryHardFork (GetInterpreter, GetCurrentEra) and GetLedgerTip. Request shapes are the spec appendix's, with the
 * appendix's length-first notation read as plain CBOR arrays. Result shapes are hand-built here and are re-pointed at
 * bytes recorded from cardano-node (plan Task 3/6).
 */
class HardForkQueriesTest {
    private static final AcceptVersion V23 =
            new AcceptVersion(N2CVersionTableConstant.PROTOCOL_V23, new N2CVersionData(1, false));

    private static String hex(DataItem di) {
        return HexUtil.encodeHexString(CborSerializationUtil.serialize(di));
    }

    private static DataItem[] result(String hex) {
        return CborSerializationUtil.deserialize(HexUtil.decodeHexString(hex));
    }

    @Test
    void currentEraEncodesAsSpec() {
        // [0, [2, [1]]]: BlockQuery, QueryHardFork, GetCurrentEra; not wrapped in QueryIfCurrent
        assertThat(hex(new CurrentEraQuery().serialize(V23))).isEqualTo("82" + "00" + "82" + "02" + "81" + "01");
    }

    @Test
    void interpreterEncodesAsSpec() {
        // [0, [2, [0]]]: BlockQuery, QueryHardFork, GetInterpreter
        assertThat(hex(new InterpreterQuery().serialize(V23))).isEqualTo("82" + "00" + "82" + "02" + "81" + "00");
    }

    @Test
    void ledgerTipWrapsInQueryIfCurrentConway() {
        // [0, [0, [6, [0]]]]
        assertThat(hex(new LedgerTipQuery(Era.Conway).serialize(V23)))
                .isEqualTo("82" + "00" + "82" + "00" + "82" + "06" + "81" + "00");
    }

    @Test
    void currentEraDecodesUintEraIndex() {
        // [4, 6]
        CurrentEraQueryResult r = new CurrentEraQuery().deserializeResult(V23, result("8204" + "06"));
        assertThat(r.era()).isEqualTo(Era.Conway);
    }

    @Test
    void interpreterDecodesClosedAndOpenEras() {
        String byron = "83" + "83" + "00" + "00" + "00"            // start [0,0,0]
                + "83" + "1a" + "0001e240" + "1a" + "00015f90" + "01"  // end [123456, 90000, 1]
                + "84" + "1a" + "00004e20" + "1a" + "00004e20" + "82" + "00" + "1a" + "00004e20" + "1a" + "00004e20"; // params, safeZone [0, 20000]
        String conway = "83" + "83" + "1b" + "0000000000989680" + "1a" + "0000ffff" + "02"  // start
                + "f6"                                                                        // open end: null
                + "84" + "19" + "5460" + "19" + "03e8" + "81" + "01" + "1a" + "0001a5e0";   // params, safeZone [1] = unsafe
        DataItem[] di = result("8204" + "82" + byron + conway);

        InterpreterQueryResult r = new InterpreterQuery().deserializeResult(V23, di);

        assertThat(r.eras()).hasSize(2);
        EraSummary first = r.eras().get(0);
        assertThat(first.start().time()).isEqualTo(BigInteger.ZERO);
        assertThat(first.end().time()).isEqualTo(BigInteger.valueOf(123456));
        assertThat(first.end().slot()).isEqualTo(90000);
        assertThat(first.end().epoch()).isEqualTo(1);
        assertThat(first.params().epochSize()).isEqualTo(20000);
        assertThat(first.params().slotLengthMs()).isEqualTo(20000);
        assertThat(first.params().safeZone()).hasValue(20000);
        assertThat(first.params().genesisWindow()).isEqualTo(20000);

        EraSummary last = r.eras().get(1);
        assertThat(last.start().time()).isEqualTo(BigInteger.valueOf(10_000_000));
        assertThat(last.start().slot()).isEqualTo(65535);
        assertThat(last.start().epoch()).isEqualTo(2);
        assertThat(last.end()).isNull();
        assertThat(last.params().epochSize()).isEqualTo(21600);
        assertThat(last.params().slotLengthMs()).isEqualTo(1000);
        assertThat(last.params().safeZone()).isEmpty();
        assertThat(last.params().genesisWindow()).isEqualTo(108000);
    }

    @Test
    void interpreterToleratesExtraSafeZoneItems() {
        String era = "83" + "83" + "000000" + "f6"
                + "84" + "01" + "01" + "83" + "00" + "05" + "07" + "01";
        InterpreterQueryResult r = new InterpreterQuery().deserializeResult(V23, result("8204" + "81" + era));
        assertThat(r.eras().get(0).params().safeZone()).hasValue(5);
    }

    @Test
    void ledgerTipDecodesPointInsideQueryIfCurrentRight() {
        // [4, [[slot 4, h'11..']]]
        String tip = "8204" + "81" + "82" + "04" + "5820" + "11".repeat(32);
        LedgerTipQueryResult r = new LedgerTipQuery(Era.Conway).deserializeResult(V23, result(tip));
        assertThat(r.point().getSlot()).isEqualTo(4);
        assertThat(r.point().getHash()).isEqualTo("11".repeat(32));
    }

    @Test
    void ledgerTipAtOriginIsEmptyArray() {
        LedgerTipQueryResult r = new LedgerTipQuery(Era.Conway).deserializeResult(V23, result("8204" + "81" + "80"));
        assertThat(r.point()).isSameAs(Point.ORIGIN);
    }
}
