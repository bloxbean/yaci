package com.bloxbean.cardano.yaci.core.model.serializers;

import co.nstant.in.cbor.CborException;
import co.nstant.in.cbor.model.MajorType;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Datum;
import com.bloxbean.cardano.yaci.core.model.Redeemer;
import com.bloxbean.cardano.yaci.core.model.RedeemerTag;
import com.bloxbean.cardano.yaci.core.model.Witnesses;
import com.bloxbean.cardano.yaci.core.model.serializers.util.CborSlice;
import com.bloxbean.cardano.yaci.core.util.CborLoader;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Plutus data the client library's PlutusData model cannot read, although the ledger accepts it. Yaci uses that
 * model only for the optional JSON, so such data must keep its source bytes and hash and must not fail the block.
 */
class DatumConversionFallbackTest {
    private static final String BLOCK = "block/preprod292683.txt";

    // #6.102([alternative, fields]) whose outer array is indefinite-length, alone and nested.
    private static final String[] UNREADABLE = {
            "d8669f0080ff",               // Constr 0 []
            "d8669f188080ff",             // Constr 128 []
            "d8669f009f01ffff",           // Constr 0 [1], both arrays indefinite
            "d87981d8669f0080ff",         // Constr 0 [Constr 0 []]: nested in a compact constructor
            "9f01d8669f0080ffff",         // nested in an indefinite list
            "a141aad8669f0080ff"          // nested as a map value
    };

    // Readable by the client library: these keep their JSON.
    private static final String[] READABLE = {
            "d866820080",                 // Constr 0 [], definite general form
            "d86682009fff",               // general form with indefinite fields only
            "d87a9f01ff"                  // Constr 1 [1], compact form, indefinite
    };

    @Test
    void unreadableDatumKeepsItsBytesAndHashButHasNoJson() throws Exception {
        for (String hex : UNREADABLE) {
            byte[] bytes = HexUtil.decodeHexString(hex);
            for (Datum datum : new Datum[]{Datum.fromCbor(bytes),
                    Datum.from(CborSerializationUtil.deserializeOne(bytes))}) {
                assertThat(datum.getCbor()).as(hex).isEqualTo(hex);
                assertThat(datum.getHash()).as(hex).isEqualTo(Datum.cborToHash(bytes));
                assertThat(datum.getJson()).as(hex).isNull();
                assertThat(datum.getParseError()).as(hex).contains("Datum JSON conversion failed");
            }
        }
    }

    // Well-formed CBOR the client library rejects with a runtime exception rather than a CborDeserializationException.
    private static final String CONSTR_FIELDS_NOT_A_LIST = "d866820000"; // 102([0, 0])

    // Two-byte simple values below 32 (f8 00 to f8 1f, RFC 8949 section 3.3), alone and nested. The ledger never
    // accepts them in Plutus data; Yaci stores them like any other value the client library cannot convert.
    private static final String[] TWO_BYTE_SIMPLE = {"f815", "f81f", "81f815"};

    // Broken framing: truncated, a BREAK closing a definite array, a missing BREAK.
    private static final String[] MALFORMED = {"d8669f0080", "8101ff", "9f01"};

    @Test
    void wellFormedDataTheClientLibraryRejectsAtRuntimeKeepsItsBytes() throws Exception {
        byte[] bytes = HexUtil.decodeHexString(CONSTR_FIELDS_NOT_A_LIST);
        Datum datum = Datum.fromCbor(bytes);
        assertThat(datum.getCbor()).isEqualTo(CONSTR_FIELDS_NOT_A_LIST);
        assertThat(datum.getHash()).isEqualTo(Datum.cborToHash(bytes));
        assertThat(datum.getJson()).isNull();
        assertThat(datum.getParseError()).isEqualTo("Datum JSON conversion failed: ClassCastException");

        Block block = BlockSerializer.INSTANCE.deserialize(DatumMetadataIsolationTest.blockWithData(
                CborLoader.getHexBytes(BLOCK), CONSTR_FIELDS_NOT_A_LIST, "a10000"));
        Datum witnessDatum = block.getTransactionWitness().get(0).getDatums().get(0);
        assertThat(witnessDatum.getCbor()).isEqualTo(CONSTR_FIELDS_NOT_A_LIST);
        assertThat(witnessDatum.getParseError()).isEqualTo("Datum JSON conversion failed: ClassCastException");
    }

    @Test
    void twoByteSimpleValuesAreStoredWithAParseError() throws Exception {
        byte[] original = CborLoader.getHexBytes(BLOCK);
        for (String hex : TWO_BYTE_SIMPLE) {
            byte[] bytes = HexUtil.decodeHexString(hex);
            Datum datum = Datum.fromCbor(bytes);
            assertThat(datum.getCbor()).as(hex).isEqualTo(hex);
            assertThat(datum.getHash()).as(hex).isEqualTo(Datum.cborToHash(bytes));
            assertThat(datum.getJson()).as(hex).isNull();
            assertThat(datum.getParseError()).as(hex).contains("Datum JSON conversion failed");

            Witnesses witness = WitnessesSerializer.INSTANCE.deserialize(HexUtil.decodeHexString("a10481" + hex));
            assertThat(witness.getDatums()).extracting(Datum::getCbor).as(hex).containsExactly(hex);

            Block block = BlockSerializer.INSTANCE.deserialize(withFirstWitness(original, "a10481" + hex));
            Datum witnessDatum = block.getTransactionWitness().get(0).getDatums().get(0);
            assertThat(witnessDatum.getCbor()).as(hex).isEqualTo(hex);
            assertThat(witnessDatum.getParseError()).as(hex).isNotNull();
        }
    }

    @Test
    void malformedCborIsStillRejected() throws Exception {
        byte[] original = CborLoader.getHexBytes(BLOCK);
        for (String hex : MALFORMED) {
            assertThatThrownBy(() -> Datum.fromCbor(HexUtil.decodeHexString(hex)))
                    .as(hex).isInstanceOf(CborException.class);
            assertThatThrownBy(() -> WitnessesSerializer.INSTANCE.deserialize(HexUtil.decodeHexString("a10481" + hex)))
                    .as(hex).isInstanceOf(Exception.class);
            assertThatThrownBy(() -> BlockSerializer.INSTANCE.deserialize(withFirstWitness(original, "a10481" + hex)))
                    .as(hex).isInstanceOf(Exception.class);
        }
    }

    @Test
    void readableGeneralFormsStillHaveJson() throws Exception {
        for (String hex : READABLE) {
            Datum datum = Datum.fromCbor(HexUtil.decodeHexString(hex));
            assertThat(datum.getCbor()).isEqualTo(hex);
            assertThat(datum.getJson()).as(hex).contains("\"constructor\"");
            assertThat(datum.getParseError()).as(hex).isNull();
        }
    }

    @Test
    void witnessDatumDoesNotFailTheBlock() throws Exception {
        byte[] original = CborLoader.getHexBytes(BLOCK);
        Block expected = BlockSerializer.INSTANCE.deserialize(original);
        for (String hex : UNREADABLE) {
            Block block = BlockSerializer.INSTANCE.deserialize(
                    DatumMetadataIsolationTest.blockWithData(original, hex, "a10000"));

            assertSameTransactions(expected, block);
            Datum datum = block.getTransactionWitness().get(0).getDatums().get(0);
            assertThat(datum.getCbor()).as(hex).isEqualTo(hex);
            assertThat(datum.getHash()).as(hex).isEqualTo(Datum.cborToHash(HexUtil.decodeHexString(hex)));
            assertThat(datum.getJson()).as(hex).isNull();
            assertThat(datum.getParseError()).as(hex).isNotNull();
        }
    }

    @Test
    void redeemerDataDoesNotFailTheBlockInEitherRedeemerFormat() throws Exception {
        byte[] original = CborLoader.getHexBytes(BLOCK);
        Block expected = BlockSerializer.INSTANCE.deserialize(original);
        for (String hex : UNREADABLE) {
            String[] witnesses = {
                    // {4: [data], 5: [[spend, 0, data, [7, 9]]]}
                    "a20481" + hex + "05818400" + "00" + hex + "820709",
                    // {5: {[mint, 3]: [data, [7, 9]]}}
                    "a105a1820103" + "82" + hex + "820709"
            };
            for (String witnessHex : witnesses) {
                Block block = BlockSerializer.INSTANCE.deserialize(withFirstWitness(original, witnessHex));

                assertSameTransactions(expected, block);
                Witnesses witness = block.getTransactionWitness().get(0);
                assertThat(witness.getRedeemers()).as(witnessHex).hasSize(1);
                Redeemer redeemer = witness.getRedeemers().get(0);
                assertThat(redeemer.getTag()).isEqualTo(witnessHex.startsWith("a2") ? RedeemerTag.Spend : RedeemerTag.Mint);
                assertThat(redeemer.getIndex()).isEqualTo(witnessHex.startsWith("a2") ? 0 : 3);
                assertThat(redeemer.getExUnits().getMem()).isEqualTo(7);
                assertThat(redeemer.getExUnits().getSteps()).isEqualTo(9);
                assertThat(redeemer.getData().getCbor()).as(witnessHex).isEqualTo(hex);
                assertThat(redeemer.getData().getHash()).isEqualTo(Datum.cborToHash(HexUtil.decodeHexString(hex)));
                assertThat(redeemer.getData().getJson()).isNull();
                assertThat(redeemer.getData().getParseError()).isNotNull();
                for (Datum datum : witness.getDatums()) {
                    assertThat(datum.getCbor()).isEqualTo(hex);
                    assertThat(datum.getHash()).isEqualTo(Datum.cborToHash(HexUtil.decodeHexString(hex)));
                }
            }
        }
    }

    @Test
    void readableSiblingKeepsItsJsonNextToAnUnreadableDatum() throws Exception {
        byte[] original = CborLoader.getHexBytes(BLOCK);
        String unreadable = UNREADABLE[0];
        String readable = READABLE[0];
        Block block = BlockSerializer.INSTANCE.deserialize(
                withFirstWitness(original, "a10482" + unreadable + readable));

        List<Datum> datums = block.getTransactionWitness().get(0).getDatums();
        assertThat(datums).extracting(Datum::getCbor).containsExactly(unreadable, readable);
        assertThat(datums.get(0).getJson()).isNull();
        assertThat(datums.get(1).getJson()).contains("\"constructor\"");
        assertThat(datums.get(1).getParseError()).isNull();
    }

    private static void assertSameTransactions(Block expected, Block actual) {
        assertThat(actual.getHeader().getHeaderBody().getBlockHash())
                .isEqualTo(expected.getHeader().getHeaderBody().getBlockHash());
        assertThat(actual.getTransactionBodies()).hasSize(expected.getTransactionBodies().size());
        for (int i = 0; i < expected.getTransactionBodies().size(); i++) {
            assertThat(actual.getTransactionBodies().get(i).getTxHash())
                    .isEqualTo(expected.getTransactionBodies().get(i).getTxHash());
        }
        assertThat(actual.getTransactionWitness()).hasSize(expected.getTransactionWitness().size());
    }

    private static byte[] withFirstWitness(byte[] block, String witnessHex) throws Exception {
        CborSlice root = CborSlice.of(block);
        CborSlice witness = root.items(MajorType.ARRAY).get(1).items(MajorType.ARRAY)
                .get(2).items(MajorType.ARRAY).get(0);
        return root.replacing(Arrays.asList(witness), Arrays.asList(HexUtil.decodeHexString(witnessHex)));
    }
}
