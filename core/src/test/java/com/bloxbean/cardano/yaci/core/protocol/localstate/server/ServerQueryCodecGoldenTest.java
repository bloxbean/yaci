package com.bloxbean.cardano.yaci.core.protocol.localstate.server;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.n2c.golden.N2cTranscript;
import com.bloxbean.cardano.yaci.core.network.server.LocalNodeServer;
import com.bloxbean.cardano.yaci.core.network.server.N2CProviders;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2CVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.localstate.LocalStateQueryState;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Query;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.QueryResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.RawQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.*;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Local state query against the golden transcript: Ogmios v7.0.0 talking to cardano-node 11.0.1 on preview. Every
 * recorded query decodes, every recorded result is re-encoded byte for byte from the values the client decoders read
 * out of it, and whole recorded connections replay through the server unchanged.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ServerQueryCodecGoldenTest {
    private static final N2cTranscript T = N2cTranscript.load("/n2c/golden/node-11.0.1-preview/transcript.jsonl");
    private static final int LSQ = 7;
    private static final long MAGIC = 2;
    /** The version the node accepted on every recorded connection. */
    private static final AcceptVersion V23 =
            new AcceptVersion(N2CVersionTableConstant.PROTOCOL_V23, new N2CVersionData(MAGIC, false));

    /** The connections that carry a whole acquire, queries, release cycle (README's table). */
    private static final List<Integer> LSQ_REQUEST_CONNS = List.of(3, 5, 7, 9, 11, 12);

    @TempDir
    Path dir;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final List<LocalNodeServer> servers = new ArrayList<>();
    private final List<SocketChannel> raw = new ArrayList<>();

    @AfterEach
    void cleanUp() throws IOException {
        for (SocketChannel c : raw) c.close();
        servers.forEach(LocalNodeServer::shutdown);
        executor.shutdownNow();
    }

    // ---- the recorded queries ----

    private static boolean isQuery(byte[] message) {
        return message.length >= 2 && (message[0] & 0xFF) == 0x82 && message[1] == 0x03;
    }

    private static DataItem queryOf(byte[] msgQuery) {
        MsgQuery q = (MsgQuery) LocalStateQueryState.Acquired.handleInbound(msgQuery);
        return ((RawQuery) q.getQuery()).getQuery();
    }

    /** Every recorded query exchange: (conn, request, response). */
    private record Recorded(int conn, byte[] request, byte[] response) {
    }

    private static List<Recorded> recordedQueries() {
        List<Recorded> out = new ArrayList<>();
        for (int conn : T.connections()) {
            for (N2cTranscript.Exchange e : T.exchanges(conn, LSQ)) {
                if (isQuery(e.request())) out.add(new Recorded(conn, e.request(), e.response()));
            }
        }
        return out;
    }

    @Test
    void decodesEveryOgmiosQuery() throws Exception {
        // every query shape Ogmios sent, by its hex, and what it must decode to
        Map<String, Class<? extends ServerQuery>> table = Map.of(
                "8203820082028100", ServerQuery.Interpreter.class,
                "8203820082028101", ServerQuery.CurrentEra.class,
                "82038103", ServerQuery.ChainPoint.class,
                "82038101", ServerQuery.SystemStart.class,
                "82038200820082068100", ServerQuery.LedgerTip.class,
                "82038200820082068103", ServerQuery.CurrentPParams.class);

        List<Recorded> queries = recordedQueries();
        assertThat(queries).hasSizeGreaterThanOrEqualTo(20);
        List<Class<?>> seen = new ArrayList<>();
        for (Recorded r : queries) {
            String hex = HexUtil.encodeHexString(r.request());
            ServerQuery q = ServerQueryDecoder.decode(queryOf(r.request()), V23);
            Class<? extends ServerQuery> expected = hex.startsWith("8203820082008206820f")
                    ? ServerQuery.UtxoByTxIn.class : table.get(hex);
            assertThat(expected).as("conn %d: a query not in the table: %s", r.conn(), hex).isNotNull();
            assertThat(q).as("conn %d: %s", r.conn(), hex).isInstanceOf(expected);
            if (q instanceof ServerQuery.EraScoped scoped) {
                assertThat(scoped.era()).isEqualTo(Era.Conway);
            }
            seen.add(q.getClass());
        }
        assertThat(seen).contains(ServerQuery.Interpreter.class, ServerQuery.CurrentEra.class,
                ServerQuery.ChainPoint.class, ServerQuery.SystemStart.class, ServerQuery.LedgerTip.class,
                ServerQuery.CurrentPParams.class, ServerQuery.UtxoByTxIn.class);
    }

    // ---- results: decode with the client, re-encode, compare bytes ----

    /** The client query that reads the answer to {@code q}. */
    private static Query<?> clientQuery(ServerQuery q) {
        return switch (q) {
            case ServerQuery.SystemStart x -> new SystemStartQuery();
            case ServerQuery.ChainBlockNo x -> new BlockHeightQuery();
            case ServerQuery.ChainPoint x -> new ChainPointQuery();
            case ServerQuery.CurrentEra x -> new CurrentEraQuery();
            case ServerQuery.Interpreter x -> new InterpreterQuery();
            case ServerQuery.LedgerTip x -> new LedgerTipQuery(x.era());
            case ServerQuery.CurrentPParams x -> new CurrentProtocolParamsQuery(x.era());
            case ServerQuery.UtxoByTxIn x -> new UtxoByTxInQuery(x.era(), x.inputs());
            case ServerQuery.UtxoByAddress x -> throw new IllegalStateException("not recorded");
        };
    }

    /** Puts the value a client decoder read from a recorded result into the snapshot that answers it. */
    private static void feed(GoldenSnapshot s, QueryResult result) {
        switch (result) {
            case SystemStartResult r -> s.systemStart = r;
            case CurrentEraQueryResult r -> s.era = r.era();
            case InterpreterQueryResult r -> s.interpreter = r.eras();
            case ChainPointQueryResult r -> s.point = r.getChainPoint();
            case LedgerTipQueryResult r -> s.point = r.point();
            case CurrentProtocolParamQueryResult r -> s.pparams = r.getProtocolParams();
            case UtxoByTxInQueryResult r -> s.utxos.putAll(r.outputs());
            case BlockHeightQueryResult r -> s.blockNo = OptionalLong.of(r.getBlockHeight());
            default -> throw new IllegalStateException("unexpected result " + result);
        }
    }

    private static QueryResult decodeRecorded(ServerQuery q, byte[] response) {
        return clientQuery(q).deserializeResult(V23, CborSerializationUtil.deserialize(response));
    }

    @Test
    void reencodesEveryNodeResult() throws Exception {
        List<String> mismatches = new ArrayList<>();
        int checked = 0;
        for (Recorded r : recordedQueries()) {
            ServerQuery q = ServerQueryDecoder.decode(queryOf(r.request()), V23);
            GoldenSnapshot s = new GoldenSnapshot();
            feed(s, decodeRecorded(q, r.response()));
            byte[] ours = MsgResult.of(QueryResultEncoder.encodeBytes(q, s, V23)).serialize();
            checked++;
            if (!Arrays.equals(ours, r.response())) {
                mismatches.add("conn " + r.conn() + " " + q.getClass().getSimpleName()
                        + "\n  node: " + HexUtil.encodeHexString(r.response())
                        + "\n  ours: " + HexUtil.encodeHexString(ours));
            }
        }
        assertThat(checked).isGreaterThanOrEqualTo(20);
        assertThat(mismatches).as("results that differ from the node's bytes").isEmpty();
    }

    /** The recorded GetCurrentPParams answer, without MsgResult and QueryIfCurrent: {@code [4, [pparams]]}. */
    private static byte[] recordedPParams() {
        Recorded r = recordedQueries().stream()
                .filter(x -> HexUtil.encodeHexString(x.request()).equals("82038200820082068103"))
                .findFirst().orElseThrow();
        assertThat(HexUtil.encodeHexString(r.response())).startsWith("820481");
        return Arrays.copyOfRange(r.response(), 3, r.response().length);
    }

    @Test
    void pparamsDecodeEncodeIsIdentity() throws Exception {
        byte[] node = recordedPParams();
        CurrentProtocolParamQueryResult decoded = new CurrentProtocolParamsQuery(Era.Conway)
                .deserializeResult(V23, CborSerializationUtil.deserialize(MsgResult.of(concat(new byte[]{(byte) 0x81}, node))
                        .serialize()));
        ProtocolParamUpdate p = decoded.getProtocolParams();
        assertThat(HexUtil.encodeHexString(ConwayPParamsEncoder.encode(p))).isEqualTo(HexUtil.encodeHexString(node));
    }

    private static Recorded recordedUtxo() {
        return recordedQueries().stream()
                .filter(x -> x.conn() == 11 && HexUtil.encodeHexString(x.request()).startsWith("8203820082008206820f"))
                .findFirst().orElseThrow();
    }

    @Test
    void utxoResultKeysInNodeOrder() throws Exception {
        Recorded r = recordedUtxo();
        ServerQuery.UtxoByTxIn q = (ServerQuery.UtxoByTxIn) ServerQueryDecoder.decode(queryOf(r.request()), V23);
        UtxoByTxInQueryResult result = (UtxoByTxInQueryResult) decodeRecorded(q, r.response());

        // 4 asked (3 known + 1 unknown), 3 answered, in the node's order: tx hash bytes, then index
        assertThat(q.inputs()).hasSize(4);
        List<TransactionInput> nodeOrder = new ArrayList<>(result.outputs().keySet());
        assertThat(nodeOrder).hasSize(3);
        List<TransactionInput> sorted = new ArrayList<>(nodeOrder);
        sorted.sort(ServerQuery.TX_IN_ORDER);
        assertThat(nodeOrder).isEqualTo(sorted);

        // the provider's map order does not matter: reversed, the answer is still the node's bytes
        GoldenSnapshot s = new GoldenSnapshot();
        for (int i = nodeOrder.size() - 1; i >= 0; i--) s.utxos.put(nodeOrder.get(i), result.outputs().get(nodeOrder.get(i)));
        assertThat(HexUtil.encodeHexString(MsgResult.of(QueryResultEncoder.encodeBytes(q, s, V23)).serialize()))
                .isEqualTo(HexUtil.encodeHexString(r.response()));
    }

    @Test
    void inputSetDecodesWithAndWithoutTag258() throws Exception {
        Recorded r = recordedUtxo();
        DataItem recorded = queryOf(r.request());
        assertThat(HexUtil.encodeHexString(r.request())).contains("d90102"); // Ogmios sends the tag

        // the same query, its set without tag 258, out of order and with one input twice
        DataItem untagged = queryOf(r.request());
        Array eraQuery = (Array) ((Array) ((Array) ((Array) untagged).getDataItems().get(1)).getDataItems().get(1))
                .getDataItems().get(1);
        Array set = (Array) eraQuery.getDataItems().get(1);
        Array plain = new Array();
        List<DataItem> items = new ArrayList<>(set.getDataItems());
        java.util.Collections.reverse(items);
        items.forEach(plain::add);
        plain.add(items.get(0));
        eraQuery.getDataItems().set(1, plain);
        assertThat(plain.getTag()).isNull();

        ServerQuery.UtxoByTxIn a = (ServerQuery.UtxoByTxIn) ServerQueryDecoder.decode(recorded, V23);
        ServerQuery.UtxoByTxIn b = (ServerQuery.UtxoByTxIn) ServerQueryDecoder.decode(untagged, V23);
        assertThat(b.inputs()).containsExactlyElementsOf(a.inputs());
        assertThat(a.inputs()).hasSize(4);
    }

    @Test
    void unknownQueryThrows() {
        // GetStakePools (Shelley query 16) in QueryIfCurrent Conway: [0, [0, [6, [16]]]]
        DataItem getStakePools = CborSerializationUtil.deserializeOne(HexUtil.decodeHexString("8200820082068110"));
        assertThatThrownBy(() -> ServerQueryDecoder.decode(getStakePools, V23))
                .isInstanceOf(UnknownQueryException.class);
    }

    @Test
    void dijkstraScopedQueryDecodes() throws Exception {
        // Not settled by the transcript: GetInterpreter lists eras only up to the current era's horizon (the recorded
        // Conway summary ends at [131241600000000000000, 131241600, 1519]). The source settles it: node 11.0.1 pins
        // ouroboros-consensus ^>= 3.0.1, whose CardanoEras ends ConwayEra, DijkstraEra (TagDijkstra = era 7), and
        // CardanoNodeToClientVersion13-19 (N2C V17-V23) all enable it. So a Dijkstra-scoped QueryIfCurrent decodes,
        // and on a Conway ledger gets the era mismatch.
        DataItem dijkstraTip = CborSerializationUtil.deserializeOne(HexUtil.decodeHexString("8200820082078100"));
        ServerQuery q = ServerQueryDecoder.decode(dijkstraTip, V23);
        assertThat(q).isEqualTo(new ServerQuery.LedgerTip(Era.Dijkstra));
        assertThat(HexUtil.encodeHexString(QueryResultEncoder.encodeBytes(q, new GoldenSnapshot(), V23)))
                .isEqualTo(HexUtil.encodeHexString(QueryResultEncoder.eraMismatch(Era.Dijkstra, Era.Conway)));
    }

    // ---- whole recorded connections through the server ----

    /** A snapshot answering whatever one recorded connection's results said. */
    private static GoldenSnapshot snapshotFor(int conn) throws Exception {
        GoldenSnapshot s = new GoldenSnapshot();
        for (N2cTranscript.Exchange e : T.exchanges(conn, LSQ)) {
            if (!isQuery(e.request())) continue;
            ServerQuery q = ServerQueryDecoder.decode(queryOf(e.request()), V23);
            feed(s, decodeRecorded(q, e.response()));
        }
        return s;
    }

    @Test
    void recordedConnectionsReplayByteForByte() throws Exception {
        for (int conn : LSQ_REQUEST_CONNS) {
            GoldenSnapshot values = snapshotFor(conn);
            LocalStateProvider provider = target -> new LocalStateProvider.AcquireResult.Acquired(values.copy());
            SocketChannel channel = connect(start(provider));

            // the handshake as Ogmios sent it; the node's answer
            List<N2cTranscript.Exchange> handshake = T.exchanges(conn, 0);
            assertThat(handshake).hasSize(1);
            sendSegment(channel, 0, handshake.get(0).request());
            assertThat(HexUtil.encodeHexString(readSegment(channel))).as("conn %d handshake", conn)
                    .isEqualTo(HexUtil.encodeHexString(handshake.get(0).response()));

            // a client message the node did not answer (MsgRelease) went out in one segment with the next, as Ogmios
            // pipelines MsgRelease and MsgAcquire on conn 12: send them the same way
            ByteArrayOutputStream pending = new ByteArrayOutputStream();
            for (N2cTranscript.Exchange e : T.exchanges(conn, LSQ)) {
                pending.writeBytes(e.request());
                List<byte[]> expected = e.responses();
                if (expected.isEmpty()) continue;
                sendSegment(channel, LSQ, pending.toByteArray());
                pending.reset();
                for (byte[] message : expected) {
                    assertThat(HexUtil.encodeHexString(readSegment(channel)))
                            .as("conn %d, reply to %s", conn, HexUtil.encodeHexString(e.request()))
                            .isEqualTo(HexUtil.encodeHexString(message));
                }
            }
            if (pending.size() > 0) sendSegment(channel, LSQ, pending.toByteArray()); // the final MsgRelease
        }
    }

    private Path start(LocalStateProvider provider) {
        Path socket = dir.resolve("golden-" + servers.size() + ".sock");
        LocalNodeServer server = new LocalNodeServer(socket, MAGIC, new N2CProviders(null, provider, null, null, executor));
        servers.add(server);
        server.start();
        return socket;
    }

    private SocketChannel connect(Path socket) throws IOException {
        SocketChannel channel = SocketChannel.open(UnixDomainSocketAddress.of(socket));
        raw.add(channel);
        return channel;
    }

    private static void sendSegment(SocketChannel channel, int protocol, byte[] payload) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(8 + payload.length);
        buf.putInt(0).putShort((short) protocol).putShort((short) payload.length).put(payload).flip();
        while (buf.hasRemaining()) channel.write(buf);
    }

    private static ByteBuffer readFully(SocketChannel channel, int n) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(n);
        while (buf.hasRemaining()) {
            if (channel.read(buf) < 0) throw new IOException("closed before " + n + " bytes were read");
        }
        return buf.flip();
    }

    private static byte[] readSegment(SocketChannel channel) throws IOException {
        ByteBuffer header = readFully(channel, 8);
        header.getInt();
        header.getShort();
        int length = header.getShort() & 0xFFFF;
        byte[] payload = new byte[length];
        readFully(channel, length).get(payload);
        return payload;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    /** A snapshot whose answers are set from recorded results. */
    static final class GoldenSnapshot implements LedgerSnapshot {
        Point point = Point.ORIGIN;
        OptionalLong blockNo = OptionalLong.empty();
        SystemStartResult systemStart;
        Era era = Era.Conway;
        List<EraSummary> interpreter = List.of();
        ProtocolParamUpdate pparams;
        final Map<TransactionInput, byte[]> utxos = new LinkedHashMap<>();

        GoldenSnapshot copy() {
            GoldenSnapshot c = new GoldenSnapshot();
            c.point = point;
            c.blockNo = blockNo;
            c.systemStart = systemStart;
            c.era = era;
            c.interpreter = interpreter;
            c.pparams = pparams;
            c.utxos.putAll(utxos);
            return c;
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
            return systemStart;
        }

        @Override
        public Era currentEra() {
            return era;
        }

        @Override
        public List<EraSummary> interpreter() {
            return interpreter;
        }

        @Override
        public ProtocolParamUpdate currentPParams() {
            return pparams;
        }

        @Override
        public Map<TransactionInput, byte[]> utxoByTxIn(Set<TransactionInput> in) {
            Map<TransactionInput, byte[]> found = new LinkedHashMap<>();
            utxos.forEach((k, v) -> {
                if (in.contains(k)) found.put(k, v);
            });
            return found;
        }

        @Override
        public Map<TransactionInput, byte[]> utxoByAddress(Set<byte[]> addrs) {
            return Map.of();
        }

        @Override
        public void close() {
        }
    }
}
