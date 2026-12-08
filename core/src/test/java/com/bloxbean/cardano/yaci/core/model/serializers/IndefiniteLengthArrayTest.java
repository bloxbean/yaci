package com.bloxbean.cardano.yaci.core.model.serializers;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.Map;
import co.nstant.in.cbor.model.SimpleValue;
import co.nstant.in.cbor.model.Special;
import co.nstant.in.cbor.model.UnicodeString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.model.AuxData;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Redeemer;
import com.bloxbean.cardano.yaci.core.model.RedeemerTag;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionInput;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.core.model.Witnesses;
import com.bloxbean.cardano.yaci.core.model.certs.PoolRegistration;
import com.bloxbean.cardano.yaci.core.model.certs.RegCert;
import com.bloxbean.cardano.yaci.core.model.serializers.governance.ProposalProcedureSerializer;
import com.bloxbean.cardano.yaci.core.model.serializers.governance.VotingProceduresSerializer;
import com.bloxbean.cardano.yaci.core.util.CborLoader;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CBOR arrays may be written definite-length ({@code 0x80..0x9b} + count) or indefinite-length ({@code 0x9f} ...
 * {@code 0xff}); RFC 8949 section 3.2.2 makes the two equivalent and the ledger accepts both. Each structure here is
 * parsed in both framings and must give the same result.
 *
 * <p>The {@code devnet-indefinite-*} blocks were produced by a Conway devnet node from transactions accepted by the
 * node, each with one structure written indefinite-length.
 */
class IndefiniteLengthArrayTest {
    private static final ByteString ADDRESS = bytes(0x60, 28, 0x01);       // enterprise address, testnet
    private static final ByteString REWARD_ACCOUNT = bytes(0xe0, 28, 0x02); // stake key address, testnet
    private static final ByteString KEY_HASH = bytes(28, 0x11);
    private static final ByteString POOL_KEY_HASH = bytes(28, 0x22);
    private static final ByteString SCRIPT_HASH = bytes(28, 0x33);
    private static final ByteString HASH32 = bytes(32, 0x44);
    private static final ByteString VRF_KEY_HASH = bytes(32, 0x55);
    private static final DataItem KEY_CRED = array(uint(0), KEY_HASH);
    private static final DataItem SCRIPT_CRED = array(uint(1), SCRIPT_HASH);
    private static final DataItem ANCHOR = array(text("https://example.com/anchor.json"), HASH32);
    private static final DataItem GOV_ACTION_ID = array(HASH32, uint(0));

    // -- devnet blocks -----------------------------------------------------------------------------------------

    @Test
    void devnetIndefiniteInlineDatumOption() {
        // output: {0: address, 1: 5000000, 2: [_ 1, 24(h'd8799f01ff')]}
        TransactionBody tx = tx("devnet-indefinite-datum-option-381.txt",
                "ed2823101e006923a76d376efc60439db7deec5b4ded74df8774dc51ceb004db");

        TransactionOutput output = tx.getOutputs().get(0);
        assertThat(output.getInlineDatum()).isEqualTo("d8799f01ff");
        assertThat(output.getDatumHash()).isNull();
        assertThat(output.getAmounts().get(0).getQuantity()).isEqualTo(BigInteger.valueOf(5_000_000));
    }

    @Test
    void devnetIndefiniteLegacyOutput() {
        // second output: [_ address, 983800000]
        TransactionBody tx = tx("devnet-indefinite-legacy-output-463.txt",
                "0208603fde21a2c116ef0af73341cd735e73e3556d45a63fe69bfa8223f735e0");

        TransactionOutput output = tx.getOutputs().get(1);
        assertThat(output.getAddress()).isEqualTo("addr_test1vpwrnakhgxr442ge9e4hf6v94cd4tyjpcnkg8xt7u4rfaqgejztpv");
        assertThat(output.getAmounts().get(0).getQuantity()).isEqualTo(BigInteger.valueOf(983_800_000));
        assertThat(output.getDatumHash()).isNull();
    }

    @Test
    void devnetIndefinitePoolMargin() {
        // pool registration margin: 30([_ 1, 20])
        TransactionBody tx = tx("devnet-indefinite-pool-margin-3989.txt",
                "d26103c3893969414d88be0e17d01a9a62fbbf06b8f7a2e6d02ebe1c6a7096d5");

        PoolRegistration poolRegistration = (PoolRegistration) tx.getCertificates().get(0);
        assertThat(poolRegistration.getPoolParams().getOperator())
                .isEqualTo("4929a4345f429c90ec22fa8e433557df36147f373e23572f4b88e7af");
        assertThat(poolRegistration.getPoolParams().getMargin().getNumerator()).isEqualTo(BigInteger.ONE);
        assertThat(poolRegistration.getPoolParams().getMargin().getDenominator()).isEqualTo(BigInteger.valueOf(20));
        assertThat(poolRegistration.getPoolParams().getCost()).isEqualTo(BigInteger.valueOf(170_000_000));
    }

    @Test
    void devnetIndefiniteTransactionInput() {
        // input: [_ h'fd74...', 0]
        TransactionBody tx = tx("devnet-indefinite-tx-input-4015.txt",
                "b31ebaa61e8a565f5378c4d1d226c0d0c814c40882067dc7ca13e8886d06388a");

        TransactionInput input = tx.getInputs().iterator().next();
        assertThat(input.getTransactionId())
                .isEqualTo("fd741b9b4d76ebb8b9b793ed46c044ac353f971931bb7582a4da30c3fce3e3ec");
        assertThat(input.getIndex()).isZero();
    }

    @Test
    void devnetIndefiniteVkeyWitness() {
        // vkey witness: [_ vkey, signature]
        Block block = block("devnet-indefinite-vkey-witness-4024.txt");
        int index = txIndex(block, "b7200d8e0c422cdfd944b2ba2d886377fec01549c81c57d47c57326b4ee593ce");

        var witness = block.getTransactionWitness().get(index).getVkeyWitnesses().get(0);
        assertThat(witness.getKey()).isEqualTo("dd3c847bb59ddfb944631ac1fa274a32fb8a4630f7576937318e96b8b4280c0f");
        assertThat(witness.getSignature()).startsWith("67f4a20b8cf2e1bf").hasSize(128);
    }

    @Test
    void devnetIndefiniteConwayCertificate() {
        // certificate: [_ 7, [_ 0, h'78e7...'], 2000000]
        TransactionBody tx = tx("devnet-indefinite-reg-cert-4033.txt",
                "136e720951f024cf860142c77bcc9424b433094befb3e7141d7aba4c372bec7a");

        RegCert regCert = (RegCert) tx.getCertificates().get(0);
        assertThat(regCert.getStakeCredential().getHash())
                .isEqualTo("78e713b3d57ae52af5881e9c59af2b7afe8e0e50e5d52665ab98e8ff");
        assertThat(regCert.getCoin()).isEqualTo(BigInteger.valueOf(2_000_000));
    }

    // -- outputs and inputs ------------------------------------------------------------------------------------

    @Test
    void datumOption() {
        DataItem inline = CborSerializationUtil.deserializeOne(HexUtil.decodeHexString("8201d81845d8799f01ff"));
        TransactionOutput output = assertSameAsDefinite(TransactionOutputSerializer.INSTANCE::deserializeDI,
                map(uint(0), ADDRESS, uint(1), uint(5_000_000), uint(2), inline));
        assertThat(output.getInlineDatum()).isEqualTo("d8799f01ff");

        output = assertSameAsDefinite(TransactionOutputSerializer.INSTANCE::deserializeDI,
                map(uint(0), ADDRESS, uint(1), uint(5_000_000), uint(2), array(uint(0), HASH32)));
        assertThat(output.getDatumHash()).isEqualTo(HexUtil.encodeHexString(HASH32.getBytes()));
    }

    @Test
    void datumOptionFromTheIssueReport() {
        // The same option written definite-length, with a widened variant head, and indefinite-length
        for (String datumOption : new String[]{"8201d81845d8799f01ff", "821801d81845d8799f01ff",
                "9f01d81845d8799f01ffff"}) {
            DataItem output = map(uint(0), ADDRESS, uint(1), uint(5_000_000), uint(2),
                    CborSerializationUtil.deserializeOne(HexUtil.decodeHexString(datumOption)));

            assertThat(TransactionOutputSerializer.INSTANCE.deserializeDI(output).getInlineDatum()).as(datumOption)
                    .isEqualTo("d8799f01ff");
        }
    }

    @Test
    void legacyOutput() {
        assertSameAsDefinite(TransactionOutputSerializer.INSTANCE::deserializeDI, array(ADDRESS, uint(5_000_000)));

        TransactionOutput output = assertSameAsDefinite(TransactionOutputSerializer.INSTANCE::deserializeDI,
                array(ADDRESS, array(uint(2_000_000), map(SCRIPT_HASH, map(new ByteString("token".getBytes()),
                        uint(10)))), HASH32));
        assertThat(output.getDatumHash()).isEqualTo(HexUtil.encodeHexString(HASH32.getBytes()));
        assertThat(output.getAmounts()).hasSize(2);
    }

    @Test
    void transactionInput() {
        TransactionInput input = assertSameAsDefinite(TransactionInputSerializer.INSTANCE::deserializeDI,
                array(HASH32, uint(3)));
        assertThat(input.getIndex()).isEqualTo(3);
    }

    // -- witnesses ---------------------------------------------------------------------------------------------

    @Test
    void vkeyAndBootstrapWitnesses() {
        Witnesses witnesses = assertSameAsDefinite(WitnessesSerializer.INSTANCE::deserializeDI, map(
                uint(0), array(array(bytes(32, 0x61), bytes(64, 0x62))),
                uint(2), array(array(bytes(32, 0x63), bytes(64, 0x64), bytes(32, 0x65), bytes(1, 0xa0)))));
        assertThat(witnesses.getVkeyWitnesses()).hasSize(1);
        assertThat(witnesses.getBootstrapWitnesses()).hasSize(1);
    }

    @Test
    void nativeScriptWitnesses() {
        DataItem allOf = array(uint(1), array(array(uint(0), KEY_HASH), array(uint(4), uint(1000))));
        DataItem atLeast = array(uint(3), uint(1), array(array(uint(0), KEY_HASH), array(uint(5), uint(2000))));

        Witnesses witnesses = assertSameAsDefinite(WitnessesSerializer.INSTANCE::deserializeDI,
                map(uint(1), array(allOf, atLeast)));
        assertThat(witnesses.getNativeScripts()).hasSize(2);
    }

    @Test
    void preConwayRedeemer() {
        // [_ tag, index, data, [_ mem, steps]], data written indefinite-length as well
        String redeemer = "9f0102d8799f01ff9f0a14ffff";
        Witnesses witnesses = WitnessesSerializer.INSTANCE.deserialize(HexUtil.decodeHexString("a10581" + redeemer));

        Redeemer result = witnesses.getRedeemers().get(0);
        assertThat(result.getTag()).isEqualTo(RedeemerTag.Mint);
        assertThat(result.getIndex()).isEqualTo(2);
        assertThat(result.getExUnits().getMem()).isEqualTo(BigInteger.TEN);
        assertThat(result.getExUnits().getSteps()).isEqualTo(BigInteger.valueOf(20));
        assertThat(result.getData().getCbor()).isEqualTo("d8799f01ff");
        assertThat(result.getData().getHash()).isEqualTo(blake2b256("d8799f01ff"));
        // The redeemer CBOR keeps its source encoding
        assertThat(result.getCbor()).isEqualTo(redeemer);
    }

    @Test
    void conwayRedeemer() {
        // {[_ tag, index]: [_ data, [_ mem, steps]]} gives the same redeemer as the definite-length form
        Redeemer definite = WitnessesSerializer.INSTANCE.deserialize(
                HexUtil.decodeHexString("a105a1820102" + "82d8799f01ff820a14")).getRedeemers().get(0);
        Redeemer indefinite = WitnessesSerializer.INSTANCE.deserialize(
                HexUtil.decodeHexString("a105a19f0102ff" + "9fd8799f01ff9f0a14ffff")).getRedeemers().get(0);

        assertThat(indefinite.getTag()).isEqualTo(definite.getTag()).isEqualTo(RedeemerTag.Mint);
        assertThat(indefinite.getIndex()).isEqualTo(definite.getIndex()).isEqualTo(2);
        assertThat(indefinite.getExUnits()).isEqualTo(definite.getExUnits());
        assertThat(indefinite.getData().getCbor()).isEqualTo(definite.getData().getCbor()).isEqualTo("d8799f01ff");
        assertThat(indefinite.getData().getHash()).isEqualTo(definite.getData().getHash())
                .isEqualTo(blake2b256("d8799f01ff"));
    }

    // -- certificates ------------------------------------------------------------------------------------------

    @Test
    void shelleyCertificates() {
        DataItem margin = CborSerializationUtil.deserializeOne(HexUtil.decodeHexString("d81e820114"));
        DataItem relays = array(
                array(uint(0), uint(3001), new ByteString(new byte[]{10, 0, 0, 1}), SimpleValue.NULL),
                array(uint(1), uint(3001), text("relay.example.com")),
                array(uint(2), text("pool.example.com")));
        List<DataItem> certificates = List.of(
                array(uint(0), KEY_CRED),
                array(uint(1), SCRIPT_CRED),
                array(uint(2), KEY_CRED, POOL_KEY_HASH),
                array(uint(3), POOL_KEY_HASH, VRF_KEY_HASH, uint(0), uint(170_000_000), margin, REWARD_ACCOUNT,
                        array(KEY_HASH), relays, array(text("https://example.com/pool.json"), HASH32)),
                array(uint(4), POOL_KEY_HASH, uint(100)),
                array(uint(5), bytes(28, 0x66), bytes(28, 0x77), VRF_KEY_HASH),
                array(uint(6), array(uint(0), map(KEY_CRED, uint(10)))),
                array(uint(6), array(uint(1), uint(100))));

        for (DataItem certificate : certificates)
            assertSameAsDefinite(CertificateSerializer.INSTANCE::deserializeDI, certificate);
    }

    @Test
    void conwayCertificates() {
        List<DataItem> certificates = List.of(
                array(uint(7), KEY_CRED, uint(2_000_000)),
                array(uint(8), KEY_CRED, uint(2_000_000)),
                array(uint(9), KEY_CRED, array(uint(0), KEY_HASH)),
                array(uint(10), KEY_CRED, POOL_KEY_HASH, array(uint(1), SCRIPT_HASH)),
                array(uint(11), KEY_CRED, POOL_KEY_HASH, uint(2_000_000)),
                array(uint(12), KEY_CRED, array(uint(2)), uint(2_000_000)),
                array(uint(13), KEY_CRED, POOL_KEY_HASH, array(uint(3)), uint(2_000_000)),
                array(uint(14), KEY_CRED, SCRIPT_CRED),
                array(uint(15), KEY_CRED, ANCHOR),
                array(uint(15), KEY_CRED, SimpleValue.NULL),
                array(uint(16), SCRIPT_CRED, uint(500_000_000), ANCHOR),
                array(uint(17), KEY_CRED, uint(500_000_000)),
                array(uint(18), KEY_CRED, SimpleValue.NULL));

        for (DataItem certificate : certificates)
            assertSameAsDefinite(CertificateSerializer.INSTANCE::deserializeDI, certificate);
    }

    // -- governance --------------------------------------------------------------------------------------------

    @Test
    void votingProcedures() {
        assertSameAsDefinite(VotingProceduresSerializer.INSTANCE::deserializeDI, map(
                array(uint(2), KEY_HASH), map(GOV_ACTION_ID, array(uint(1), ANCHOR)),
                array(uint(4), POOL_KEY_HASH), map(array(HASH32, uint(1)), array(uint(0), SimpleValue.NULL))));
    }

    @Test
    void proposalProcedures() {
        DataItem price = CborSerializationUtil.deserializeOne(HexUtil.decodeHexString("d81e82011864"));
        DataItem threshold = CborSerializationUtil.deserializeOne(HexUtil.decodeHexString("d81e820203"));
        DataItem paramUpdate = map(uint(0), uint(44), uint(19), array(price, price),
                uint(20), array(uint(1000), uint(2000)),
                uint(25), array(threshold, threshold, threshold, threshold, threshold));
        List<DataItem> govActions = List.of(
                array(uint(0), GOV_ACTION_ID, paramUpdate, SimpleValue.NULL),
                array(uint(1), SimpleValue.NULL, array(uint(10), uint(0))),
                array(uint(2), map(REWARD_ACCOUNT, uint(1000)), SimpleValue.NULL),
                array(uint(3), GOV_ACTION_ID),
                array(uint(4), SimpleValue.NULL, array(KEY_CRED, SCRIPT_CRED), map(KEY_CRED, uint(100)), threshold),
                array(uint(5), SimpleValue.NULL, array(ANCHOR, SimpleValue.NULL)),
                array(uint(6)));

        for (DataItem govAction : govActions)
            assertSameAsDefinite(ProposalProcedureSerializer.INSTANCE::deserializeDI,
                    array(uint(100_000_000_000L), REWARD_ACCOUNT, govAction, ANCHOR));
    }

    // -- auxiliary data ----------------------------------------------------------------------------------------

    @Test
    void auxiliaryData() {
        DataItem metadata = map(uint(674), map(text("msg"), array(text("hello"), text("world"))));
        DataItem nativeScript = array(uint(1), array(array(uint(0), KEY_HASH), array(uint(4), uint(1000))));
        DataItem alonzo = map(uint(0), metadata, uint(1), array(nativeScript), uint(2), array(bytes(8, 0x71)),
                uint(3), array(bytes(8, 0x72)), uint(4), array(bytes(8, 0x73)));
        alonzo.setTag(259);

        for (DataItem auxData : List.of(metadata, array(metadata, array(nativeScript)), alonzo)) {
            AuxData definite = AuxDataSerializer.INSTANCE.deserializeDI(definite(auxData));
            AuxData indefinite = AuxDataSerializer.INSTANCE.deserializeDI(indefinite(auxData));

            assertThat(indefinite.getMetadataJson()).isEqualTo(definite.getMetadataJson()).contains("hello");
            assertThat(indefinite.getMetadataParseError()).isNull();
            assertThat(String.valueOf(indefinite.getNativeScripts()))
                    .isEqualTo(String.valueOf(definite.getNativeScripts()));
            assertThat(String.valueOf(indefinite.getPlutusV1Scripts()))
                    .isEqualTo(String.valueOf(definite.getPlutusV1Scripts()));
            assertThat(String.valueOf(indefinite.getPlutusV2Scripts()))
                    .isEqualTo(String.valueOf(definite.getPlutusV2Scripts()));
            assertThat(String.valueOf(indefinite.getPlutusV3Scripts()))
                    .isEqualTo(String.valueOf(definite.getPlutusV3Scripts()));
        }
    }

    // -- block body and header ----------------------------------------------------------------------------------

    private static final String MARY_BLOCK = "preprod-mary-43245.txt";
    private static final String MARY_BLOCK_HASH = "e5e19970aa093a9cf6df9f62aa263ceccc9b06a7a8456a9a3cc3270cd980d7ab";

    @Test
    void preAlonzoBlockBodyIndefinite() throws Exception {
        // Shelley to Mary block bodies have 4 elements, without the invalid transactions of Alonzo:
        // [_ header, transaction bodies, witness sets, auxiliary data]
        byte[] source = CborLoader.getHexBytes("block/" + MARY_BLOCK);
        Array envelope = (Array) CborSerializationUtil.deserializeOne(source);
        Array body = (Array) envelope.getDataItems().get(1);
        assertThat(body.getDataItems()).hasSize(4);
        body.setChunked(true);
        body.add(Special.BREAK);

        Block expected = BlockSerializer.INSTANCE.deserialize(source);
        Block actual = BlockSerializer.INSTANCE.deserialize(CborSerializationUtil.serialize(envelope, false));

        assertThat(expected.getHeader().getHeaderBody().getBlockHash()).isEqualTo(MARY_BLOCK_HASH);
        assertThat(actual.getHeader().getHeaderBody().getBlockHash()).isEqualTo(MARY_BLOCK_HASH);
        assertThat(actual.getTransactionBodies()).hasSize(1);
        assertThat(actual.getInvalidTransactions()).isNull();
        assertThat(contents(actual)).isEqualTo(contents(expected));
    }

    @Test
    void alonzoBlockBodyIndefinite() throws Exception {
        // [_ header, transaction bodies, witness sets, auxiliary data, [_ invalid transaction indexes]]
        byte[] source = CborLoader.getHexBytes("block/preprod4974660.txt");
        Array envelope = (Array) CborSerializationUtil.deserializeOne(source);
        Array body = (Array) envelope.getDataItems().get(1);
        assertThat(body.getDataItems()).hasSize(5);
        body.getDataItems().set(4, toIndefinite(array(uint(0)), false));
        body.setChunked(true);
        body.add(Special.BREAK);

        Block block = BlockSerializer.INSTANCE.deserialize(CborSerializationUtil.serialize(envelope, false));

        assertThat(block.getInvalidTransactions()).containsExactly(0);
        assertThat(block.getTransactionBodies()).isNotEmpty();
    }

    @Test
    void preBabbageHeaderBodyIndefinite() {
        // Before Babbage the header body has 15 elements and ends with the protocol version as two integers;
        // from Babbage on it has 10 and ends with the protocol version as an array.
        Array envelope = (Array) CborSerializationUtil.deserializeOne(CborLoader.getHexBytes("block/" + MARY_BLOCK));
        Array header = (Array) ((Array) envelope.getDataItems().get(1)).getDataItems().get(0);
        Array definite = (Array) definite(header);
        assertThat(((Array) definite.getDataItems().get(0)).getDataItems()).hasSize(15);

        Array headerBody = (Array) header.getDataItems().get(0);
        headerBody.setChunked(true);
        headerBody.add(Special.BREAK);
        Array indefinite = (Array) CborSerializationUtil.deserializeOne(CborSerializationUtil.serialize(header, false));

        BlockHeader expected = BlockHeaderSerializer.INSTANCE.getBlockHeaderFromHeaderArray(definite);
        BlockHeader actual = BlockHeaderSerializer.INSTANCE.getBlockHeaderFromHeaderArray(indefinite);

        assertThat(expected.getHeaderBody().getBlockHash()).isEqualTo(MARY_BLOCK_HASH);
        assertThat(expected.getHeaderBody().getNonceVrf()).isNotNull(); // read as a pre-Babbage header
        assertThat(actual.getHeaderBody().getNonceVrf()).isEqualTo(expected.getHeaderBody().getNonceVrf());
        assertThat(actual.getHeaderBody().getProtocolVersion())
                .isEqualTo(expected.getHeaderBody().getProtocolVersion());
        assertThat(withoutHash(actual)).isEqualTo(withoutHash(expected));
        assertThat(actual.getBodySignature()).isEqualTo(expected.getBodySignature());
        // The block hash is the hash of the header bytes as received
        assertThat(actual.getHeaderBody().getBlockHash()).isEqualTo(HexUtil.encodeHexString(
                Blake2bUtil.blake2bHash256(CborSerializationUtil.serialize(header, false))));
    }

    @Test
    void headersWithEveryArrayIndefinite() {
        for (String name : new String[]{MARY_BLOCK, "preprod286677.txt", "preprod4974660.txt"}) {
            Array envelope = (Array) CborSerializationUtil.deserializeOne(CborLoader.getHexBytes("block/" + name));
            Array header = (Array) ((Array) envelope.getDataItems().get(1)).getDataItems().get(0);
            byte[] rewritten = CborSerializationUtil.serialize(toIndefinite(definite(header), false), false);

            BlockHeader expected = BlockHeaderSerializer.INSTANCE.getBlockHeaderFromHeaderArray(header);
            BlockHeader actual = BlockHeaderSerializer.INSTANCE.getBlockHeaderFromHeaderArray(
                    (Array) CborSerializationUtil.deserializeOne(rewritten));

            assertThat(withoutHash(actual)).as(name).isEqualTo(withoutHash(expected));
            assertThat(actual.getBodySignature()).as(name).isEqualTo(expected.getBodySignature());
            assertThat(actual.getHeaderBody().getBlockHash()).as(name)
                    .isEqualTo(HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(rewritten)));
        }
    }

    // -- whole blocks ------------------------------------------------------------------------------------------

    /**
     * Rewrites the block body array, the header and every array (and, with {@code maps}, every map) inside each
     * transaction body, witness set and auxiliary data of a block as indefinite-length. The block must parse to the
     * same header and transactions; only values derived from the source bytes (block hash, transaction hash, CBOR,
     * datum hash) may differ.
     */
    @Test
    void blocksWithEveryArrayIndefinite() throws Exception {
        assertBlocksParseTheSame(false);
    }

    @Test
    void blocksWithEveryArrayAndMapIndefinite() throws Exception {
        assertBlocksParseTheSame(true);
    }

    private static void assertBlocksParseTheSame(boolean maps) throws Exception {
        for (String name : new String[]{"preprod-mary-43245", "preprod286677", "preprod286853", "preprod287339",
                "preprod287361",
                "preprod292507", "preprod292683", "preprod4974660", "preprod4974662", "preprod4974666",
                "preview_definite_length_4134992", "preview1300024", "preview2587542"}) {
            byte[] source = CborLoader.getHexBytes("block/" + name + ".txt");
            byte[] rewritten = rewriteBlock(source, maps);
            assertThat(rewritten).as(name).isNotEqualTo(source);

            Block expected = BlockSerializer.INSTANCE.deserialize(source);
            Block actual = BlockSerializer.INSTANCE.deserialize(rewritten);

            assertThat(actual.getTransactionBodies()).as(name).hasSize(expected.getTransactionBodies().size());
            assertThat(contents(actual)).as(name).isEqualTo(contents(expected));
            assertThat(withoutHash(actual.getHeader())).as(name).isEqualTo(withoutHash(expected.getHeader()));
        }
    }

    // -- helpers -----------------------------------------------------------------------------------------------

    private static <T> T assertSameAsDefinite(Function<DataItem, T> parser, DataItem value) {
        DataItem definite = definite(value);
        DataItem indefinite = indefinite(value);
        assertThat(encode(indefinite)).isNotEqualTo(encode(definite));

        T expected = parser.apply(definite);
        T actual = parser.apply(indefinite);
        assertThat(String.valueOf(actual)).as(encode(indefinite)).isEqualTo(String.valueOf(expected));
        return actual;
    }

    /** The value as the decoder returns it, written definite-length. */
    private static DataItem definite(DataItem value) {
        return CborSerializationUtil.deserializeOne(CborSerializationUtil.serialize(value, false));
    }

    /** The value as the decoder returns it, with every array written indefinite-length. */
    private static DataItem indefinite(DataItem value) {
        return CborSerializationUtil.deserializeOne(
                CborSerializationUtil.serialize(toIndefinite(definite(value), false), false));
    }

    private static DataItem toIndefinite(DataItem item, boolean maps) {
        if (item instanceof Array) {
            Array array = (Array) item;
            List<DataItem> items = array.getDataItems();
            for (int i = 0; i < items.size(); i++) {
                if (!Special.BREAK.equals(items.get(i)))
                    items.set(i, toIndefinite(items.get(i), maps));
            }
            if (!array.isChunked()) {
                array.setChunked(true);
                array.add(Special.BREAK);
            }
            return array;
        }
        if (item instanceof Map) {
            Map map = (Map) item;
            Map result = new Map();
            for (DataItem key : map.getKeys()) {
                DataItem value = map.get(key);
                result.put(toIndefinite(key, maps), toIndefinite(value, maps));
            }
            // An empty chunked map is not encoded with its BREAK, so leave it definite-length
            result.setChunked(map.isChunked() || (maps && !map.getKeys().isEmpty()));
            if (map.hasTag())
                result.setTag(map.getTag());
            return result;
        }
        return item;
    }

    private static byte[] rewriteBlock(byte[] blockBytes, boolean maps) {
        Array block = (Array) CborSerializationUtil.deserializeOne(blockBytes);
        Array body = (Array) block.getDataItems().get(1);
        List<DataItem> parts = body.getDataItems();
        parts.set(0, toIndefinite(parts.get(0), maps)); // header
        for (int part = 1; part <= 2; part++) { // transaction bodies, witness sets
            List<DataItem> items = ((Array) parts.get(part)).getDataItems();
            for (int i = 0; i < items.size(); i++) {
                if (!Special.BREAK.equals(items.get(i)))
                    items.set(i, toIndefinite(items.get(i), maps));
            }
        }
        Map auxData = (Map) parts.get(3);
        Map rewritten = new Map();
        for (DataItem key : auxData.getKeys()) {
            DataItem value = auxData.get(key);
            rewritten.put(key, toIndefinite(value, maps));
        }
        parts.set(3, rewritten);
        if (parts.size() > 4) // invalid transactions, from Alonzo on
            parts.set(4, toIndefinite(parts.get(4), maps));
        body.setChunked(true);
        body.add(Special.BREAK);
        return CborSerializationUtil.serialize(block, false);
    }

    /** Everything parsed from the block, without the values derived from its source bytes. */
    private static String contents(Block block) throws Exception {
        ObjectMapper mapper = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        StringBuilder auxData = new StringBuilder();
        for (var entry : block.getAuxiliaryDataMap().entrySet()) {
            AuxData aux = entry.getValue();
            // Key order of the JSON depends on the order of the source map; compare it by content
            String json = aux.getMetadataJson() == null ? null
                    : mapper.writeValueAsString(mapper.readValue(aux.getMetadataJson(), Object.class));
            auxData.append(entry.getKey()).append('=').append(json).append(aux.getMetadataParseError())
                    .append(aux.getNativeScripts()).append(aux.getPlutusV1Scripts()).append(aux.getPlutusV2Scripts())
                    .append(aux.getPlutusV3Scripts()).append('\n');
        }
        String text = block.getTransactionBodies() + "|" + block.getTransactionWitness() + "|" + auxData + "|"
                + block.getInvalidTransactions();
        return text.replaceAll("(txHash|cbor)=[0-9a-f]*", "$1=*")
                .replaceAll("Datum\\(hash=[0-9a-f]*", "Datum(hash=*");
    }

    private static String withoutHash(BlockHeader header) {
        return header.toString().replaceAll("blockHash=[0-9a-f]*", "blockHash=*");
    }

    private static Block block(String file) {
        return BlockSerializer.INSTANCE.deserialize(CborLoader.getHexBytes("block/" + file));
    }

    private static TransactionBody tx(String file, String txHash) {
        Block block = block(file);
        return block.getTransactionBodies().get(txIndex(block, txHash));
    }

    private static int txIndex(Block block, String txHash) {
        for (int i = 0; i < block.getTransactionBodies().size(); i++) {
            if (block.getTransactionBodies().get(i).getTxHash().equals(txHash))
                return i;
        }
        throw new AssertionError("no transaction " + txHash);
    }

    private static String blake2b256(String hex) {
        return HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(HexUtil.decodeHexString(hex)));
    }

    private static String encode(DataItem item) {
        return HexUtil.encodeHexString(CborSerializationUtil.serialize(item, false));
    }

    private static Array array(DataItem... items) {
        Array array = new Array();
        for (DataItem item : items)
            array.add(item);
        return array;
    }

    private static Map map(DataItem... keyValues) {
        Map map = new Map();
        for (int i = 0; i < keyValues.length; i += 2)
            map.put(keyValues[i], keyValues[i + 1]);
        return map;
    }

    private static UnsignedInteger uint(long value) {
        return new UnsignedInteger(value);
    }

    private static UnicodeString text(String value) {
        return new UnicodeString(value);
    }

    private static ByteString bytes(int length, int fill) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) fill);
        return new ByteString(bytes);
    }

    private static ByteString bytes(int header, int length, int fill) {
        byte[] bytes = new byte[length + 1];
        Arrays.fill(bytes, (byte) fill);
        bytes[0] = (byte) header;
        return new ByteString(bytes);
    }
}
