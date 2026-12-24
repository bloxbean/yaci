package com.bloxbean.cardano.yaci.core.protocol.localstate.server;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.NegativeInteger;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.model.DrepVoteThresholds;
import com.bloxbean.cardano.yaci.core.model.PoolVotingThresholds;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2CVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.localstate.LocalStateQueryState;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Query;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.QueryResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgAcquire;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgDone;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgFailure;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgReAcquire;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgRelease;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.*;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary;
import com.bloxbean.cardano.yaci.core.types.NonNegativeInterval;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Without node bytes: each in-scope query built by Yaci's client classes decodes to the right {@link ServerQuery},
 * and each encoded answer decodes with the matching client decoder back to the values it was built from. The
 * byte-exact checks against a cardano-node transcript are {@code ServerQueryCodecGoldenTest} (T6b).
 */
class ServerQueryRoundTripTest {
    static final AcceptVersion V23 =
            new AcceptVersion(N2CVersionTableConstant.PROTOCOL_V23, new N2CVersionData(2, false));
    static final AcceptVersion V17 =
            new AcceptVersion(N2CVersionTableConstant.PROTOCOL_V17, new N2CVersionData(2, false));

    static final String H1 = "11".repeat(32);
    static final String H2 = "22".repeat(32);
    static final String TIP_HASH = "ab".repeat(32);
    static final String ADDRESS = new Address(HexUtil.decodeHexString("60" + "9e".repeat(28))).toBech32();

    // ---- query decode ----

    private static ServerQuery decode(Query<?> query, AcceptVersion v) throws UnknownQueryException {
        return ServerQueryDecoder.decode(query.serialize(v), v);
    }

    @Test
    void topLevelQueriesDecode() throws Exception {
        assertThat(decode(new SystemStartQuery(), V23)).isInstanceOf(ServerQuery.SystemStart.class);
        assertThat(decode(new BlockHeightQuery(), V23)).isInstanceOf(ServerQuery.ChainBlockNo.class);
        assertThat(decode(new ChainPointQuery(), V23)).isInstanceOf(ServerQuery.ChainPoint.class);
    }

    @Test
    void hardForkQueriesDecode() throws Exception {
        assertThat(decode(new CurrentEraQuery(), V23)).isInstanceOf(ServerQuery.CurrentEra.class);
        assertThat(decode(new InterpreterQuery(), V23)).isInstanceOf(ServerQuery.Interpreter.class);
    }

    @Test
    void eraQueriesDecodeWithTheirEra() throws Exception {
        assertThat(decode(new LedgerTipQuery(Era.Conway), V23)).isEqualTo(new ServerQuery.LedgerTip(Era.Conway));
        assertThat(decode(new LedgerTipQuery(Era.Babbage), V23)).isEqualTo(new ServerQuery.LedgerTip(Era.Babbage));
        assertThat(decode(new CurrentProtocolParamsQuery(Era.Conway), V23))
                .isEqualTo(new ServerQuery.CurrentPParams(Era.Conway));
    }

    @Test
    void utxoByTxInDecodesItsInputs() throws Exception {
        Set<TransactionInput> inputs = new LinkedHashSet<>(List.of(
                new TransactionInput(H2, 0), new TransactionInput(H1, 5), new TransactionInput(H1, 1)));
        for (AcceptVersion v : List.of(V17, V23)) {
            ServerQuery q = decode(new UtxoByTxInQuery(Era.Conway, inputs), v);
            assertThat(q).isInstanceOf(ServerQuery.UtxoByTxIn.class);
            assertThat(((ServerQuery.UtxoByTxIn) q).era()).isEqualTo(Era.Conway);
            assertThat(((ServerQuery.UtxoByTxIn) q).inputs()).containsExactlyInAnyOrderElementsOf(inputs);
        }
    }

    @Test
    void utxoByAddressDecodesItsAddresses() throws Exception {
        Address address = new Address(ADDRESS);
        ServerQuery q = decode(new UtxoByAddressQuery(Era.Conway, address), V23);
        assertThat(q).isInstanceOf(ServerQuery.UtxoByAddress.class);
        ServerQuery.UtxoByAddress byAddress = (ServerQuery.UtxoByAddress) q;
        assertThat(byAddress.era()).isEqualTo(Era.Conway);
        assertThat(byAddress.addresses()).hasSize(1);
        assertThat(byAddress.addresses().iterator().next()).isEqualTo(address.getBytes());
    }

    @Test
    void unknownQueryThrows() {
        // GetStakePools (Shelley query 16) in QueryIfCurrent Conway: [0, [0, [6, [16]]]]
        DataItem getStakePools = CborSerializationUtil.deserializeOne(HexUtil.decodeHexString("8200820082068110"));
        assertThatThrownBy(() -> ServerQueryDecoder.decode(getStakePools, V23))
                .isInstanceOf(UnknownQueryException.class)
                .satisfies(e -> assertThat(((UnknownQueryException) e).queryHex()).isEqualTo("8200820082068110"));
        // GetLedgerConfig (top level 4) is not served either
        assertThatThrownBy(() -> ServerQueryDecoder.decode(CborSerializationUtil.deserializeOne(
                HexUtil.decodeHexString("8104")), V23)).isInstanceOf(UnknownQueryException.class);
        // a malformed query is unknown too, not a crash
        assertThatThrownBy(() -> ServerQueryDecoder.decode(new UnsignedInteger(1), V23))
                .isInstanceOf(UnknownQueryException.class);
    }

    @Test
    void inputSetDecodesWithAndWithoutTag258() throws Exception {
        String in1 = "825820" + H1 + "01";
        String in5 = "825820" + H1 + "05";
        String in0 = "825820" + H2 + "00";
        String prefix = "820082008206820f"; // [0, [0, [6, [15, set]]]]
        DataItem tagged = CborSerializationUtil.deserializeOne(HexUtil.decodeHexString(
                prefix + "d90102" + "83" + in1 + in5 + in0));
        // no tag, out of order, one input twice
        DataItem untagged = CborSerializationUtil.deserializeOne(HexUtil.decodeHexString(
                prefix + "84" + in0 + in1 + in5 + in1));

        ServerQuery.UtxoByTxIn a = (ServerQuery.UtxoByTxIn) ServerQueryDecoder.decode(tagged, V23);
        ServerQuery.UtxoByTxIn b = (ServerQuery.UtxoByTxIn) ServerQueryDecoder.decode(untagged, V23);

        assertThat(b.inputs()).isEqualTo(a.inputs());
        assertThat(a.inputs()).containsExactly(
                new TransactionInput(H1, 1), new TransactionInput(H1, 5), new TransactionInput(H2, 0));
    }

    // ---- result encode -> client decode ----

    /** Encodes the answer, wraps it as the MsgResult the client reads, and decodes it with the client query. */
    private static <R extends QueryResult> R roundTrip(Query<R> clientQuery, LedgerSnapshot snapshot)
            throws UnknownQueryException {
        ServerQuery q = ServerQueryDecoder.decode(clientQuery.serialize(V23), V23);
        MsgResult result = MsgResult.of(QueryResultEncoder.encodeBytes(q, snapshot, V23));
        return clientQuery.deserializeResult(V23, CborSerializationUtil.deserialize(result.serialize()));
    }

    @Test
    void systemStartRoundTrips() throws Exception {
        SystemStartResult r = roundTrip(new SystemStartQuery(), new StubSnapshot());
        assertThat(r.getYear()).isEqualTo(2022);
        assertThat(r.getDayOfYear()).isEqualTo(152);
        assertThat(r.getPicoSecondsOfDay()).isEqualTo(0L);
    }

    @Test
    void chainBlockNoRoundTrips() throws Exception {
        assertThat(roundTrip(new BlockHeightQuery(), new StubSnapshot()).getBlockHeight()).isEqualTo(4_000_123L);
    }

    @Test
    void chainBlockNoAtOriginIsZeroTagged() throws Exception {
        StubSnapshot origin = new StubSnapshot();
        origin.blockNo = OptionalLong.empty();
        byte[] bytes = QueryResultEncoder.encodeBytes(new ServerQuery.ChainBlockNo(), origin, V23);
        assertThat(HexUtil.encodeHexString(bytes)).isEqualTo("8100");
    }

    @Test
    void chainPointRoundTrips() throws Exception {
        assertThat(roundTrip(new ChainPointQuery(), new StubSnapshot()).getChainPoint())
                .isEqualTo(new Point(87_654_321L, TIP_HASH));
    }

    @Test
    void currentEraRoundTrips() throws Exception {
        assertThat(roundTrip(new CurrentEraQuery(), new StubSnapshot()).era()).isEqualTo(Era.Conway);
    }

    @Test
    void interpreterRoundTrips() throws Exception {
        StubSnapshot s = new StubSnapshot();
        assertThat(roundTrip(new InterpreterQuery(), s).eras()).isEqualTo(s.interpreter());
    }

    @Test
    void ledgerTipRoundTrips() throws Exception {
        assertThat(roundTrip(new LedgerTipQuery(Era.Conway), new StubSnapshot()).point())
                .isEqualTo(new Point(87_654_321L, TIP_HASH));
        StubSnapshot origin = new StubSnapshot();
        origin.point = Point.ORIGIN;
        assertThat(roundTrip(new LedgerTipQuery(Era.Conway), origin).point()).isEqualTo(Point.ORIGIN);
    }

    @Test
    void eraMismatchGetsTheQueryIfCurrentMismatchAnswer() throws Exception {
        byte[] bytes = QueryResultEncoder.encodeBytes(new ServerQuery.LedgerTip(Era.Babbage), new StubSnapshot(), V23);
        // [[5, "Babbage"], [6, "Conway"]]: the query's era, then the ledger's
        assertThat(HexUtil.encodeHexString(bytes)).isEqualTo(
                "82" + "8205" + "67" + hex("Babbage") + "8206" + "66" + hex("Conway"));
        // the provider is not asked for anything era-specific
        StubSnapshot s = new StubSnapshot();
        QueryResultEncoder.encodeBytes(new ServerQuery.UtxoByTxIn(Era.Babbage, Set.of(new TransactionInput(H1, 0))),
                s, V23);
        assertThat(s.utxoCalls).isZero();
    }

    @Test
    void currentPParamsRoundTrip() throws Exception {
        StubSnapshot s = new StubSnapshot();
        CurrentProtocolParamQueryResult r = roundTrip(new CurrentProtocolParamsQuery(Era.Conway), s);
        // PoolVotingThresholds and DrepVoteThresholds have no equals(): compare field by field
        assertThat(r.getProtocolParams()).usingRecursiveComparison().isEqualTo(s.currentPParams());
    }

    @Test
    void costModelsAreIndefiniteListsWhateverTheStoredForm() {
        // cardano-node 11.0.1 sends each cost model as an indefinite list (golden conn 7); a model stored as a
        // definite list must come out the same way
        ProtocolParamUpdate definite = conwayPParams();
        Map<Integer, String> models = new LinkedHashMap<>();
        models.put(1, "83" + "01" + "02" + "03"); // [1, 2, 3], definite, and inserted out of key order
        models.put(0, "9f" + "0a" + "ff");       // [10], already indefinite
        String hex = HexUtil.encodeHexString(ConwayPParamsEncoder.encode(withCostModels(definite, models)));
        assertThat(hex).contains("a2" + "00" + "9f0aff" + "01" + "9f010203ff");
    }

    private static ProtocolParamUpdate withCostModels(ProtocolParamUpdate p, Map<Integer, String> models) {
        DataItem di = CborSerializationUtil.deserializeOne(ConwayPParamsEncoder.encode(p)); // all fields set
        CurrentProtocolParamQueryResult r = new CurrentProtocolParamsQuery(Era.Conway).deserializeResult(V23,
                CborSerializationUtil.deserialize(MsgResult.of(HexUtil.decodeHexString(
                        "81" + HexUtil.encodeHexString(CborSerializationUtil.serialize(di, false)))).serialize()));
        ProtocolParamUpdate copy = r.getProtocolParams();
        copy.getCostModels().clear();
        copy.getCostModels().putAll(models);
        return copy;
    }

    @Test
    void conwayPParamsAre31Fields() {
        DataItem di = CborSerializationUtil.deserializeOne(ConwayPParamsEncoder.encode(conwayPParams()));
        assertThat(((Array) di).getDataItems()).hasSize(31);
    }

    @Test
    void utxoByTxInRoundTripsAndKeepsOutputBytes() throws Exception {
        StubSnapshot s = new StubSnapshot();
        Set<TransactionInput> asked = new LinkedHashSet<>(List.of(
                new TransactionInput(H2, 0), new TransactionInput(H1, 1), new TransactionInput("33".repeat(32), 9)));
        UtxoByTxInQueryResult r = roundTrip(new UtxoByTxInQuery(Era.Conway, asked), s);

        // unknown input omitted; keys in node order (tx hash bytes, then index)
        assertThat(r.outputs().keySet()).containsExactly(new TransactionInput(H1, 1), new TransactionInput(H2, 0));
        assertThat(r.outputs().get(new TransactionInput(H1, 1))).isEqualTo(s.utxos.get(new TransactionInput(H1, 1)));
        assertThat(r.outputs().get(new TransactionInput(H2, 0))).isEqualTo(s.utxos.get(new TransactionInput(H2, 0)));
    }

    @Test
    void utxoOutputBytesAreServedAsStored() throws Exception {
        // a non-minimal integer (coin as an 8-byte uint) survives: the bytes are copied, never re-encoded
        StubSnapshot s = new StubSnapshot();
        byte[] odd = HexUtil.decodeHexString("a2" + "00" + "581d60" + "9e".repeat(28) + "01" + "1b00000000000f4240");
        s.utxos.put(new TransactionInput(H1, 7), odd);
        byte[] bytes = QueryResultEncoder.encodeBytes(
                new ServerQuery.UtxoByTxIn(Era.Conway, Set.of(new TransactionInput(H1, 7))), s, V23);
        assertThat(HexUtil.encodeHexString(bytes)).isEqualTo(
                "81" + "a1" + "825820" + H1 + "07" + HexUtil.encodeHexString(odd));
    }

    @Test
    void utxoByAddressRoundTrips() throws Exception {
        StubSnapshot s = new StubSnapshot();
        UtxoByAddressQueryResult r = roundTrip(new UtxoByAddressQuery(Era.Conway, new Address(ADDRESS)), s);
        assertThat(r.getUtxoList()).extracting(Utxo::getTxHash, Utxo::getOutputIndex, Utxo::getAddress)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(H1, 1, ADDRESS),
                        org.assertj.core.groups.Tuple.tuple(H2, 0, ADDRESS));
        assertThat(r.getUtxoList().get(0).getAmount().get(0).getQuantity()).isEqualTo(BigInteger.valueOf(2_000_000));
        assertThat(s.lastAddresses).hasSize(1);
        assertThat(s.lastAddresses.iterator().next()).isEqualTo(new Address(ADDRESS).getBytes());
    }

    // ---- server-direction message codec ----

    @Test
    void clientMessagesDecodeOnTheServerSide() {
        Point point = new Point(42, TIP_HASH);
        assertThat(inbound(new MsgAcquire(null))).isEqualTo(new MsgAcquire(null));
        assertThat(inbound(new MsgAcquire(point))).isEqualTo(new MsgAcquire(point));
        assertThat(inbound(new MsgAcquire(null, true))).isEqualTo(new MsgAcquire(null, true));
        assertThat(inbound(new MsgReAcquire(null))).isEqualTo(new MsgReAcquire(null));
        assertThat(inbound(new MsgReAcquire(point))).isEqualTo(new MsgReAcquire(point));
        assertThat(inbound(new MsgReAcquire(null, true))).isEqualTo(new MsgReAcquire(null, true));
        assertThat(HexUtil.encodeHexString(new MsgAcquire(null, true).serialize())).isEqualTo("810a");
        assertThat(HexUtil.encodeHexString(new MsgReAcquire(null, true).serialize())).isEqualTo("810b");
        assertThat(inbound(new MsgRelease())).isInstanceOf(MsgRelease.class);
        assertThat(inbound(new MsgDone())).isInstanceOf(MsgDone.class);

        MsgQuery q = (MsgQuery) inbound(new MsgQuery(new CurrentEraQuery(), V23));
        assertThat(HexUtil.encodeHexString(CborSerializationUtil.serialize(q.getQuery().serialize(null))))
                .isEqualTo("820082028101");
    }

    @Test
    void serverMessagesEncode() {
        assertThat(HexUtil.encodeHexString(new com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgAcquired()
                .serialize())).isEqualTo("8101");
        assertThat(HexUtil.encodeHexString(new MsgFailure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD).serialize()))
                .isEqualTo("820200");
        assertThat(HexUtil.encodeHexString(new MsgFailure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_NOT_ON_CHAIN)
                .serialize())).isEqualTo("820201");
        assertThat(HexUtil.encodeHexString(MsgResult.of(HexUtil.decodeHexString("8106")).serialize()))
                .isEqualTo("82048106");
    }

    private static Message inbound(Message clientMessage) {
        return LocalStateQueryState.Idle.handleInbound(clientMessage.serialize());
    }

    private static String hex(String s) {
        return HexUtil.encodeHexString(s.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    // ---- fixtures ----

    static ProtocolParamUpdate conwayPParams() {
        Map<Integer, String> costModels = new LinkedHashMap<>();
        costModels.put(0, costModel(100788, 420, 1, -3));
        costModels.put(1, costModel(205665, 812, 1));
        costModels.put(2, costModel(100788, 420, 1, 1, 1000));
        return ProtocolParamUpdate.builder()
                .minFeeA(44).minFeeB(155381).maxBlockSize(90112).maxTxSize(16384).maxBlockHeaderSize(1100)
                .keyDeposit(BigInteger.valueOf(2_000_000)).poolDeposit(BigInteger.valueOf(500_000_000))
                .maxEpoch(18).nOpt(500)
                .poolPledgeInfluence(new NonNegativeInterval(BigInteger.valueOf(3), BigInteger.valueOf(10)))
                .expansionRate(new UnitInterval(BigInteger.valueOf(3), BigInteger.valueOf(1000)))
                .treasuryGrowthRate(new UnitInterval(BigInteger.valueOf(1), BigInteger.valueOf(5)))
                .protocolMajorVer(10).protocolMinorVer(0)
                .minPoolCost(BigInteger.valueOf(170_000_000)).adaPerUtxoByte(BigInteger.valueOf(4310))
                .costModels(costModels)
                .priceMem(new NonNegativeInterval(BigInteger.valueOf(577), BigInteger.valueOf(10000)))
                .priceStep(new NonNegativeInterval(BigInteger.valueOf(721), BigInteger.valueOf(10_000_000)))
                .maxTxExMem(BigInteger.valueOf(14_000_000)).maxTxExSteps(BigInteger.valueOf(10_000_000_000L))
                .maxBlockExMem(BigInteger.valueOf(62_000_000)).maxBlockExSteps(BigInteger.valueOf(20_000_000_000L))
                .maxValSize(5000L).collateralPercent(150).maxCollateralInputs(3)
                .poolVotingThresholds(PoolVotingThresholds.builder()
                        .pvtMotionNoConfidence(ui(51, 100)).pvtCommitteeNormal(ui(52, 100))
                        .pvtCommitteeNoConfidence(ui(53, 100)).pvtHardForkInitiation(ui(54, 100))
                        .pvtPPSecurityGroup(ui(55, 100)).build())
                .drepVotingThresholds(DrepVoteThresholds.builder()
                        .dvtMotionNoConfidence(ui(67, 100)).dvtCommitteeNormal(ui(68, 100))
                        .dvtCommitteeNoConfidence(ui(60, 100)).dvtUpdateToConstitution(ui(75, 100))
                        .dvtHardForkInitiation(ui(61, 100)).dvtPPNetworkGroup(ui(62, 100))
                        .dvtPPEconomicGroup(ui(63, 100)).dvtPPTechnicalGroup(ui(64, 100))
                        .dvtPPGovGroup(ui(65, 100)).dvtTreasuryWithdrawal(ui(66, 100)).build())
                .committeeMinSize(7).committeeMaxTermLength(146).govActionLifetime(6)
                .govActionDeposit(BigInteger.valueOf(100_000_000_000L)).drepDeposit(BigInteger.valueOf(500_000_000))
                .drepActivity(20)
                .minFeeRefScriptCostPerByte(new NonNegativeInterval(BigInteger.valueOf(15), BigInteger.ONE))
                .build();
    }

    private static UnitInterval ui(long n, long d) {
        return new UnitInterval(BigInteger.valueOf(n), BigInteger.valueOf(d));
    }

    /** A cost model as cardano-node sends it: an indefinite list. */
    private static String costModel(long... values) {
        Array a = new Array();
        a.setChunked(true);
        for (long v : values) a.add(v < 0 ? new NegativeInteger(v) : new UnsignedInteger(v));
        a.add(co.nstant.in.cbor.model.Special.BREAK);
        return HexUtil.encodeHexString(CborSerializationUtil.serialize(a, false));
    }

    static byte[] output(long lovelace) {
        // {1: coin, 0: address}: keys out of canonical order, which the client keeps
        String addr = HexUtil.encodeHexString(new Address(ADDRESS).getBytes());
        return HexUtil.decodeHexString("a2" + "01" + "1a" + String.format("%08x", lovelace)
                + "00" + "581d" + addr);
    }

    /** A snapshot answering fixed values; counts the UTxO lookups. */
    static class StubSnapshot implements LedgerSnapshot {
        Point point = new Point(87_654_321L, TIP_HASH);
        OptionalLong blockNo = OptionalLong.of(4_000_123L);
        Era era = Era.Conway;
        final Map<TransactionInput, byte[]> utxos = new LinkedHashMap<>();
        int utxoCalls;
        Set<byte[]> lastAddresses;
        volatile boolean closed;

        StubSnapshot() {
            // inserted out of node order on purpose
            utxos.put(new TransactionInput(H2, 0), output(1_000_000));
            utxos.put(new TransactionInput(H1, 1), output(2_000_000));
        }

        @Override
        public Point point() {
            return point;
        }

        @Override
        public OptionalLong blockNo() {
            return blockNo;
        }

        @Override
        public SystemStartResult systemStart() {
            return new SystemStartResult(2022, 152, 0);
        }

        @Override
        public Era currentEra() {
            return era;
        }

        @Override
        public List<EraSummary> interpreter() {
            EraSummary.EraParams byron = new EraSummary.EraParams(21600, 20000, OptionalLong.of(4320), 4320);
            EraSummary.EraParams shelley = new EraSummary.EraParams(432000, 1000, OptionalLong.of(129600), 129600);
            EraSummary.Bound zero = new EraSummary.Bound(BigInteger.ZERO, 0, 0);
            EraSummary.Bound shelleyStart = new EraSummary.Bound(BigInteger.valueOf(1_728_000), 86400, 4);
            EraSummary.Bound conwayStart = new EraSummary.Bound(BigInteger.valueOf(55_728_000), 54_086_400, 129);
            return List.of(
                    new EraSummary(zero, shelleyStart, byron),
                    new EraSummary(shelleyStart, conwayStart, shelley),
                    new EraSummary(conwayStart, null,
                            new EraSummary.EraParams(432000, 1000, OptionalLong.empty(), 129600)));
        }

        @Override
        public ProtocolParamUpdate currentPParams() {
            return conwayPParams();
        }

        @Override
        public Map<TransactionInput, byte[]> utxoByTxIn(Set<TransactionInput> in) {
            utxoCalls++;
            Map<TransactionInput, byte[]> found = new LinkedHashMap<>();
            utxos.forEach((k, v) -> {
                if (in.contains(k)) found.put(k, v);
            });
            return found;
        }

        @Override
        public Map<TransactionInput, byte[]> utxoByAddress(Set<byte[]> addrs) {
            utxoCalls++;
            lastAddresses = addrs;
            Map<TransactionInput, byte[]> found = new LinkedHashMap<>();
            byte[] addr = new Address(ADDRESS).getBytes();
            if (addrs.stream().anyMatch(a -> Arrays.equals(a, addr))) found.putAll(utxos);
            return found;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
