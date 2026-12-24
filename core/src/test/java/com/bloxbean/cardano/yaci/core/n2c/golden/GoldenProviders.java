package com.bloxbean.cardano.yaci.core.n2c.golden;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.network.server.N2CProviders;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.serializers.MsgBlockSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.FindIntersectSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.IntersectFoundSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.TipSerializer;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2CVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.localstate.LocalStateQueryState;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Query;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.QueryResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.RawQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.*;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.LedgerSnapshot;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.LocalStateProvider;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.ServerQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.ServerQueryDecoder;
import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.LocalTxMonitorProvider;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.MempoolSnapshot;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.Executor;

/**
 * Stub N2C providers that answer with the values cardano-node 11.0.1 gave Ogmios v7.0.0 in the golden transcript,
 * decoded from the recorded bytes. The golden tests of each server agent and the Ogmios end-to-end test share them,
 * so a value that the agents serve byte for byte is also the value Ogmios turns into the recorded JSON.
 * <p>
 * Connection numbers are the transcript's (see the README next to it).
 */
public final class GoldenProviders {
    public static final String TRANSCRIPT_RESOURCE = "/n2c/golden/node-11.0.1-preview/transcript.jsonl";
    public static final String DRIVER_RESPONSES_RESOURCE = "/n2c/golden/node-11.0.1-preview/driver-responses.json";
    public static final long MAGIC = 2;
    /** The version the node accepted on every recorded connection. */
    public static final AcceptVersion V23 =
            new AcceptVersion(N2CVersionTableConstant.PROTOCOL_V23, new N2CVersionData(MAGIC, false));

    public static final int LSQ = 7;
    public static final int CHAIN_SYNC = 5;
    public static final int TX_SUBMISSION = 6;
    public static final int TX_MONITOR = 9;

    /** The connections that carry a whole acquire, queries, release cycle (README's table). */
    public static final List<Integer> LSQ_REQUEST_CONNS = List.of(3, 5, 7, 9, 11, 12);
    public static final int UTXO_CONN = 11;
    public static final int SUBMIT_CONN = 14;
    public static final int MEMPOOL_CONN = 16;
    public static final int CHAIN_SYNC_CONN = 19;

    private static volatile N2cTranscript transcript;

    public static N2cTranscript transcript() {
        N2cTranscript t = transcript;
        if (t == null) {
            t = N2cTranscript.load(TRANSCRIPT_RESOURCE);
            transcript = t;
        }
        return t;
    }

    // ==== local state query ====

    public static boolean isQuery(byte[] message) {
        return message.length >= 2 && (message[0] & 0xFF) == 0x82 && message[1] == 0x03;
    }

    /** The query inside a recorded MsgQuery. */
    public static DataItem queryOf(byte[] msgQuery) {
        MsgQuery q = (MsgQuery) LocalStateQueryState.Acquired.handleInbound(msgQuery);
        return ((RawQuery) q.getQuery()).getQuery();
    }

    /** The client query that reads the answer to {@code q}. */
    public static Query<?> clientQuery(ServerQuery q) {
        return switch (q) {
            case ServerQuery.SystemStart _ -> new SystemStartQuery();
            case ServerQuery.ChainBlockNo _ -> new BlockHeightQuery();
            case ServerQuery.ChainPoint _ -> new ChainPointQuery();
            case ServerQuery.CurrentEra _ -> new CurrentEraQuery();
            case ServerQuery.Interpreter _ -> new InterpreterQuery();
            case ServerQuery.LedgerTip x -> new LedgerTipQuery(x.era());
            case ServerQuery.GenesisConfig x -> new GenesisConfigQuery(x.era());
            case ServerQuery.CurrentPParams x -> new CurrentProtocolParamsQuery(x.era());
            case ServerQuery.UtxoByTxIn x -> new UtxoByTxInQuery(x.era(), x.inputs());
            case ServerQuery.UtxoByAddress _ -> throw new IllegalStateException("not recorded");
        };
    }

    public static QueryResult decodeRecorded(ServerQuery q, byte[] response) {
        return clientQuery(q).deserializeResult(V23, CborSerializationUtil.deserialize(response));
    }

    /** Puts the value a client decoder read from a recorded result into the snapshot that answers it. */
    public static void feed(GoldenSnapshot s, QueryResult result) {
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

    /** Feeds every query result recorded on {@code conn} into {@code s}, in order. */
    public static GoldenSnapshot feedConnection(GoldenSnapshot s, int conn) {
        try {
            for (N2cTranscript.Exchange e : transcript().exchanges(conn, LSQ)) {
                if (!isQuery(e.request())) continue;
                ServerQuery q = ServerQueryDecoder.decode(queryOf(e.request()), V23);
                feed(s, decodeRecorded(q, e.response()));
            }
            return s;
        } catch (Exception e) {
            throw new IllegalStateException("conn " + conn + ": " + e, e);
        }
    }

    /** A snapshot answering whatever one recorded connection's results said. */
    public static GoldenSnapshot snapshotFor(int conn) {
        return feedConnection(new GoldenSnapshot(), conn);
    }

    /** The inputs of the recorded GetUTxOByTxIn (conn 11): 3 known output references and 1 unknown. */
    public static List<TransactionInput> recordedUtxoQueryInputs() {
        try {
            for (N2cTranscript.Exchange e : transcript().exchanges(UTXO_CONN, LSQ)) {
                if (!isQuery(e.request())) continue;
                if (ServerQueryDecoder.decode(queryOf(e.request()), V23) instanceof ServerQuery.UtxoByTxIn u) {
                    return List.copyOf(u.inputs());
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        throw new IllegalStateException("no GetUTxOByTxIn on conn " + UTXO_CONN);
    }

    /** A snapshot whose answers are set from recorded results. */
    public static final class GoldenSnapshot implements LedgerSnapshot {
        public Point point = Point.ORIGIN;
        public OptionalLong blockNo = OptionalLong.empty();
        public SystemStartResult systemStart;
        public Era era = Era.Conway;
        public List<EraSummary> interpreter = List.of();
        public ProtocolParamUpdate pparams;
        public final Map<TransactionInput, byte[]> utxos = new LinkedHashMap<>();

        public GoldenSnapshot copy() {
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
            // the recorded snapshot holds nothing to release
        }
    }

    // ==== chain sync ====

    /** The block a RollForward carries, as block-fetch stores it ({@code [era, block]}). */
    public static byte[] storedForm(byte[] rollForward) {
        int end = CborSpan.skip(rollForward, 2, rollForward.length);
        ByteArrayOutputStream msgBlock = new ByteArrayOutputStream();
        msgBlock.write(0x82);
        msgBlock.write(0x04);
        msgBlock.write(rollForward, 2, end - 2);
        return MsgBlockSerializer.INSTANCE.deserialize(msgBlock.toByteArray()).getBytes();
    }

    public static Tip rollForwardTip(byte[] rollForward) {
        int end = CborSpan.skip(rollForward, 2, rollForward.length);
        return TipSerializer.INSTANCE.deserializeDI(CborSerializationUtil.deserializeOne(
                Arrays.copyOfRange(rollForward, end, rollForward.length)));
    }

    /** The slot in a stored post-Byron block {@code [era, [[header body [blockNo, slot, ...], sig], ...]]}. */
    public static long headerSlot(byte[] stored) {
        Array block = (Array) ((Array) CborSerializationUtil.deserializeOne(stored)).getDataItems().get(1);
        Array header = (Array) block.getDataItems().get(0);
        Array body = (Array) header.getDataItems().get(0);
        return ((UnsignedInteger) body.getDataItems().get(1)).getValue().longValueExact();
    }

    /** The block number in a stored post-Byron block. */
    public static long headerBlockNo(byte[] stored) {
        Array block = (Array) ((Array) CborSerializationUtil.deserializeOne(stored)).getDataItems().get(1);
        Array body = (Array) ((Array) block.getDataItems().get(0)).getDataItems().get(0);
        return ((UnsignedInteger) body.getDataItems().get(0)).getValue().longValueExact();
    }

    /** A post-Byron block's hash: Blake2b-256 of its header's bytes as stored. */
    public static String headerHash(byte[] stored) {
        int pos = CborSpan.skip(stored, 1, stored.length); // past [era, ...]'s header byte and the era
        int blockArrayHeader = stored[pos] & 0xFF;
        if ((blockArrayHeader & 0xE0) != 0x80 || (blockArrayHeader & 0x1F) >= 24) {
            throw new IllegalStateException("unexpected block array header " + Integer.toHexString(blockArrayHeader));
        }
        int headerStart = pos + 1;
        int headerEnd = CborSpan.skip(stored, headerStart, stored.length);
        return HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(Arrays.copyOfRange(stored, headerStart, headerEnd)));
    }

    /**
     * The chain as the driver's chain-sync connection (19) saw it: the tip every reply reports, the ledger-tip point
     * and the point 10 blocks behind it that FindIntersect offered (both on the chain, without bodies), and the two
     * blocks rolled forward after the latter, stored as block-fetch would have stored them, under their real hashes.
     */
    public static RecordedChain driverChain() {
        List<N2cTranscript.Exchange> exchanges = transcript().exchanges(CHAIN_SYNC_CONN, CHAIN_SYNC);
        if (exchanges.size() != 6) throw new IllegalStateException("conn 19 has " + exchanges.size() + " exchanges");
        RecordedChain chain = new RecordedChain();
        Tip tip = IntersectFoundSerializer.INSTANCE.deserialize(exchanges.get(0).response()).getTip();
        chain.put(FindIntersectSerializer.INSTANCE.deserialize(exchanges.get(1).request()).getPoints()[0], null, 0);
        chain.put(FindIntersectSerializer.INSTANCE.deserialize(exchanges.get(2).request()).getPoints()[0], null, 0);
        for (int i = 4; i <= 5; i++) {
            byte[] stored = storedForm(exchanges.get(i).response());
            chain.put(new Point(headerSlot(stored), headerHash(stored)), stored, headerBlockNo(stored));
        }
        chain.put(tip.getPoint(), null, tip.getBlock());
        chain.setTip(tip);
        return chain;
    }

    /** Points taken from a recording; a point stored with null bytes is on the chain but has no body here. */
    public static final class RecordedChain implements ChainState {
        private record Entry(Point point, byte[] stored, long number) {
        }

        private final ConcurrentSkipListMap<Long, Entry> bySlot = new ConcurrentSkipListMap<>();
        private final Map<String, Entry> byHash = new ConcurrentHashMap<>();
        private volatile ChainTip tip;

        public void put(Point point, byte[] stored, long number) {
            Entry entry = new Entry(point, stored, number);
            bySlot.put(point.getSlot(), entry);
            byHash.put(point.getHash(), entry);
        }

        public void setTip(Tip t) {
            tip = new ChainTip(t.getPoint().getSlot(), HexUtil.decodeHexString(t.getPoint().getHash()), t.getBlock());
        }

        /** The points with a body, in slot order. */
        public List<Point> pointsWithBlocks() {
            return bySlot.values().stream().filter(e -> e.stored != null).map(Entry::point).toList();
        }

        @Override public ChainTip getTip() { return tip; }
        @Override public ChainTip getHeaderTip() { return getTip(); } // headers and bodies share one tip here

        @Override
        public byte[] getBlock(byte[] blockHash) {
            Entry e = byHash.get(HexUtil.encodeHexString(blockHash));
            return e == null ? null : e.stored;
        }

        @Override
        public boolean hasBlock(byte[] blockHash) {
            return getBlock(blockHash) != null;
        }

        @Override
        public Point findNextBlock(Point currentPoint) {
            Long next = currentPoint.getHash() == null ? bySlot.ceilingKey(0L) : bySlot.higherKey(currentPoint.getSlot());
            return next == null ? null : bySlot.get(next).point;
        }

        @Override
        public boolean hasPoint(Point point) {
            if (point.getHash() == null) return tip != null;
            return byHash.containsKey(point.getHash());
        }

        @Override public Point getFirstBlock() { return findNextBlock(Point.ORIGIN); }
        @Override public void rollbackTo(Long slot) { throw new UnsupportedOperationException(); }
        @Override public void storeBlock(byte[] blockHash, Long blockNumber, Long slot, byte[] block) { /* read-only: the server never stores */ }
        @Override public void storeBlockHeader(byte[] blockHash, Long blockNumber, Long slot, byte[] blockHeader) { /* read-only: the server never stores */ }
        @Override public byte[] getBlockHeader(byte[] blockHash) { return null; }
        @Override public byte[] getBlockByNumber(Long blockNumber) { return null; }
        @Override public byte[] getBlockHeaderByNumber(Long blockNumber) { return null; }
        @Override public Point findNextBlockHeader(Point currentPoint) { return null; }
        @Override public List<Point> findBlocksInRange(Point from, Point to) { return List.of(); }
        @Override public Point findLastPointAfterNBlocks(Point from, long batchSize) { return null; }
        @Override public Long getBlockNumberBySlot(Long slot) { return null; }
        @Override public Long getSlotByBlockNumber(Long blockNumber) { return null; }
    }

    // ==== local tx submission ====

    /** RejectTx [2, ApplyTxErr]; ApplyTxErr = [[eraIndex, eraError]] with eraIndex 6 (Conway). */
    public static final byte[] REJECT_HEADER = HexUtil.decodeHexString("8202818206");

    /** Ogmios's recorded SubmitTx (conn 14) and the node's RejectTx. */
    public static N2cTranscript.Exchange recordedSubmit() {
        List<N2cTranscript.Exchange> exchanges = transcript().exchanges(SUBMIT_CONN, TX_SUBMISSION);
        if (exchanges.size() != 1) throw new IllegalStateException("conn 14 has " + exchanges.size() + " exchanges");
        return exchanges.get(0);
    }

    /** The transaction inside the recorded SubmitTx {@code [0, [6, tag24(bstr tx)]]}. */
    public static byte[] recordedSubmittedTx() {
        Array msg = (Array) CborSerializationUtil.deserializeOne(recordedSubmit().request());
        Array tagged = (Array) msg.getDataItems().get(1);
        return ((ByteString) tagged.getDataItems().get(1)).getBytes();
    }

    /** The era error inside the recorded RejectTx: everything after the HFC envelope header. */
    public static byte[] recordedRejectEraError() {
        byte[] reject = recordedSubmit().response();
        if (!Arrays.equals(Arrays.copyOfRange(reject, 0, REJECT_HEADER.length), REJECT_HEADER)) {
            throw new IllegalStateException("the recorded RejectTx does not start with the Conway HFC envelope");
        }
        return Arrays.copyOfRange(reject, REJECT_HEADER.length, reject.length);
    }

    // ==== local tx monitor ====

    /** The first message of a recorded tx-monitor reply, by tag: 2 Acquired, 10 ReplyGetSizes. */
    private static List<DataItem> firstMonitorReply(int conn, int tag) {
        for (N2cTranscript.Exchange e : transcript().exchanges(conn, TX_MONITOR)) {
            for (byte[] reply : e.responses()) {
                List<DataItem> items = ((Array) CborSerializationUtil.deserializeOne(reply)).getDataItems();
                if (((UnsignedInteger) items.get(0)).getValue().intValue() == tag) return items;
            }
        }
        throw new IllegalStateException("no tx-monitor reply " + tag + " on conn " + conn);
    }

    /** The mempool the driver's mempool connection (16) saw: empty, at the slot and with the sizes recorded. */
    public static MempoolSnapshot recordedMempool() {
        long slot = ((UnsignedInteger) firstMonitorReply(MEMPOOL_CONN, 2).get(1)).getValue().longValueExact();
        List<DataItem> sizes = ((Array) firstMonitorReply(MEMPOOL_CONN, 10).get(1)).getDataItems();
        long capacity = ((UnsignedInteger) sizes.get(0)).getValue().longValueExact();
        long size = ((UnsignedInteger) sizes.get(1)).getValue().longValueExact();
        return new MempoolSnapshot(slot, 1, List.of(), capacity, size);
    }

    /** The 32-byte id of the first recorded MsgHasTx {@code [7, [era, bstr id]]} on conn 16. */
    public static byte[] recordedHasTxId() {
        for (N2cTranscript.Message m : transcript().messages(MEMPOOL_CONN, TX_MONITOR, true)) {
            List<DataItem> items = ((Array) CborSerializationUtil.deserializeOne(m.bytes())).getDataItems();
            if (((UnsignedInteger) items.get(0)).getValue().intValue() == 7) {
                return ((ByteString) ((Array) items.get(1)).getDataItems().get(1)).getBytes();
            }
        }
        throw new IllegalStateException("no MsgHasTx on conn " + MEMPOOL_CONN);
    }

    // ==== all four, for a whole LocalNodeServer ====

    private final GoldenSnapshot base;
    private volatile GoldenSnapshot current;
    private final RecordedChain chain = driverChain();
    private final MempoolSnapshot mempool = recordedMempool();
    private final byte[] submittedTx = recordedSubmittedTx();
    private final byte[] rejectEraError = recordedRejectEraError();

    private GoldenProviders() {
        GoldenSnapshot s = new GoldenSnapshot();
        for (int conn : LSQ_REQUEST_CONNS) feedConnection(s, conn);
        base = s;
        current = s;
    }

    /**
     * Providers serving every value the transcript holds. State queries answer from all request connections' results
     * merged (later connections win) until {@link #serveStateAsRecordedOn} narrows them to one connection's.
     */
    public static GoldenProviders create() {
        return new GoldenProviders();
    }

    /**
     * Answers state queries from here on with what the node answered on {@code conn}, over the merged values for
     * anything that connection did not ask. The chain moved during the capture, so the tip GetChainPoint gave on
     * conn 3 is not the one GetLedgerTip gave on conn 9: each driver call needs its own connection's values.
     */
    public void serveStateAsRecordedOn(int conn) {
        current = feedConnection(base.copy(), conn);
    }

    public LocalStateProvider stateProvider() {
        return target -> new LocalStateProvider.AcquireResult.Acquired(current.copy());
    }

    /** Rejects the recorded transaction with the recorded era error; accepts anything else. */
    public LocalTxSubmissionProvider txSubmissionProvider() {
        return (eraIndex, txCbor) -> Arrays.equals(txCbor, submittedTx)
                ? new LocalTxSubmissionProvider.SubmitResult.Rejected(6, rejectEraError)
                : new LocalTxSubmissionProvider.SubmitResult.Accepted();
    }

    /** The recorded empty mempool, which never changes: an AwaitAcquire stays parked. */
    public LocalTxMonitorProvider txMonitorProvider() {
        return new LocalTxMonitorProvider() {
            @Override
            public MempoolSnapshot current() {
                return mempool;
            }

            @Override
            public CompletableFuture<MempoolSnapshot> changedAfter(long version) {
                return version < mempool.version()
                        ? CompletableFuture.completedFuture(mempool) : new CompletableFuture<>();
            }
        };
    }

    public RecordedChain chain() {
        return chain;
    }

    public N2CProviders providers(Executor providerExecutor) {
        return new N2CProviders(chain, stateProvider(), txSubmissionProvider(), txMonitorProvider(), providerExecutor);
    }

    /** The values the state provider currently answers with (a copy). */
    public GoldenSnapshot currentState() {
        return current.copy();
    }
}
