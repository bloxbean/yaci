package com.bloxbean.cardano.yaci.core.protocol.localstate.server;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.SimpleValue;
import co.nstant.in.cbor.model.Special;
import co.nstant.in.cbor.model.UnicodeString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.model.serializers.DijkstraPParams;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.SystemStartResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeMap;

/**
 * Encodes the answer to a {@link ServerQuery} from a {@link LedgerSnapshot}: the {@code result} of
 * {@code MsgResult [4, result]}.
 * <p>
 * An era query ({@link ServerQuery.EraScoped}, wrapped in QueryIfCurrent) whose era is not the snapshot's gets the
 * mismatch answer, and the snapshot is not asked for anything era-specific; a matching one is answered as
 * {@code [result]}.
 * <p>
 * UTxO outputs are copied byte for byte from what the snapshot returns, never decoded and re-encoded: the node
 * serves the bytes it stored, and clients hash and compare them.
 */
public final class QueryResultEncoder {

    private QueryResultEncoder() {
    }

    /**
     * The answer's CBOR bytes, as they go into {@code MsgResult}: byte-exact with cardano-node 11.0.1 for every query
     * Ogmios v7.0.0 sends (pinned by the golden transcript).
     *
     * @throws UnknownQueryException for a query this server does not answer against this snapshot: GetCurrentPParams
     *                               before Conway or GetGenesisConfig without provider data
     */
    public static byte[] encodeBytes(ServerQuery q, LedgerSnapshot s, AcceptVersion v)
            throws UnknownQueryException {
        if (q instanceof ServerQuery.EraScoped eraScoped) {
            Era ledgerEra = s.currentEra();
            if (eraScoped.era() != ledgerEra) {
                return eraMismatch(eraScoped.era(), ledgerEra);
            }
            return concat(new byte[]{(byte) 0x81}, eraResult(eraScoped, s, v)); // QueryIfCurrent match: [result]
        }
        return switch (q) {
            case ServerQuery.SystemStart x -> cbor(systemStart(s.systemStart()));
            case ServerQuery.ChainBlockNo x -> cbor(withOrigin(s.blockNo()));
            case ServerQuery.ChainPoint x -> cbor(point(s.point()));
            case ServerQuery.CurrentEra x -> cbor(new UnsignedInteger(s.currentEra().getValue()));
            case ServerQuery.Interpreter x -> cbor(interpreter(s.interpreter()));
            case ServerQuery.EraScoped x -> throw new IllegalStateException("unreachable");
        };
    }

    private static byte[] eraResult(ServerQuery.EraScoped q, LedgerSnapshot s, AcceptVersion version)
            throws UnknownQueryException {
        return switch (q) {
            // GetLedgerTip: the ledger's Point, [slot, hash] ([] at origin); golden conn 9
            case ServerQuery.LedgerTip x -> cbor(point(s.point()));
            case ServerQuery.GenesisConfig _ -> {
                byte[] genesis = s.genesisConfig(version.getVersionNumber());
                if (genesis == null)
                    throw new UnknownQueryException("GetGenesisConfig is unavailable for this version", null);
                yield genesis;
            }
            case ServerQuery.CurrentPParams(Era era) -> {
                if (era != Era.Conway && era != Era.Dijkstra)
                    throw new UnknownQueryException("GetCurrentPParams is unavailable in " + era, null);
                var params = s.currentPParams();
                Array fields = ConwayPParamsEncoder.fields(params);
                if (era == Era.Dijkstra) DijkstraPParams.appendTo(fields, params);
                yield CborSerializationUtil.serialize(fields, false);
            }
            case ServerQuery.UtxoByTxIn x -> {
                Map<TransactionInput, byte[]> asked = new TreeMap<>(ServerQuery.TX_IN_ORDER);
                s.utxoByTxIn(x.inputs()).forEach((in, out) -> {
                    if (x.inputs().contains(in)) asked.put(in, out); // only what was asked for
                });
                yield utxo(asked);
            }
            case ServerQuery.UtxoByAddress x -> utxo(s.utxoByAddress(x.addresses()));
        };
    }

    /**
     * QueryIfCurrent's mismatch: {@code [[queryEra, "QueryEraName"], [ledgerEra, "LedgerEraName"]]}, each an NS of the
     * era's index and its name ({@code MismatchEraInfo}: the query's era, then the ledger's).
     * <p>
     * Not in the golden transcript: Ogmios asks GetCurrentEra first and queries only that era, so cardano-node never
     * sent a mismatch. The shape follows ouroboros-consensus (encodeEitherMismatch, encodeNS of SingleEraInfo) and is
     * unverified against node bytes; the client decoder reads it ({@code ServerQueryRoundTripTest}).
     */
    static byte[] eraMismatch(Era queryEra, Era ledgerEra) {
        Array mismatch = new Array();
        mismatch.add(eraInfo(queryEra));
        mismatch.add(eraInfo(ledgerEra));
        return cbor(mismatch);
    }

    private static Array eraInfo(Era era) {
        Array ns = new Array();
        ns.add(new UnsignedInteger(era.getValue()));
        ns.add(new UnicodeString(era.name()));
        return ns;
    }

    /** UTCTime: {@code [year, dayOfYear, picosecondsOfDay]}. */
    private static Array systemStart(SystemStartResult start) {
        Array a = new Array();
        a.add(new UnsignedInteger(start.getYear()));
        a.add(new UnsignedInteger(start.getDayOfYear()));
        a.add(new UnsignedInteger(start.getPicoSecondsOfDay()));
        return a;
    }

    /** WithOrigin BlockNo: {@code [0]} at origin, {@code [1, blockNo]} otherwise. */
    private static Array withOrigin(OptionalLong blockNo) {
        Array a = new Array();
        if (blockNo.isEmpty()) {
            a.add(new UnsignedInteger(0));
        } else {
            a.add(new UnsignedInteger(1));
            a.add(new UnsignedInteger(blockNo.getAsLong()));
        }
        return a;
    }

    /** Point: {@code []} at origin, {@code [slot, hash]} otherwise. */
    private static Array point(Point point) {
        Array a = new Array();
        if (point != null && point.getHash() != null) {
            a.add(new UnsignedInteger(point.getSlot()));
            a.add(new ByteString(HexUtil.decodeHexString(point.getHash())));
        }
        return a;
    }

    /**
     * The HFC Summary: an indefinite list of {@code [start, end | null, params]}; {@code Bound = [time, slot, epoch]}
     * with time in picoseconds (a bignum past 2^64), {@code EraParams = [epochSize, slotLengthMs, safeZone,
     * genesisWindow]}, safe zone {@code [0, n, [0]]} (StandardSafeZone) or {@code [1]} (UnsafeIndefiniteSafeZone).
     * Byte-exact with cardano-node 11.0.1 (golden conns 1, 5, 12: seven eras, Byron to Conway).
     */
    private static Array interpreter(List<EraSummary> eras) {
        Array list = new Array();
        list.setChunked(true);
        for (EraSummary era : eras) {
            Array summary = new Array();
            summary.add(bound(era.start()));
            summary.add(era.end() == null ? SimpleValue.NULL : bound(era.end()));
            summary.add(eraParams(era.params()));
            list.add(summary);
        }
        list.add(Special.BREAK);
        return list;
    }

    private static Array bound(EraSummary.Bound bound) {
        Array a = new Array();
        a.add(new UnsignedInteger(bound.time()));
        a.add(new UnsignedInteger(bound.slot()));
        a.add(new UnsignedInteger(bound.epoch()));
        return a;
    }

    private static Array eraParams(EraSummary.EraParams params) {
        Array safeZone = new Array();
        if (params.safeZone().isPresent()) {
            safeZone.add(new UnsignedInteger(0));
            safeZone.add(new UnsignedInteger(params.safeZone().getAsLong()));
            Array noLowerBound = new Array();
            noLowerBound.add(new UnsignedInteger(0));
            safeZone.add(noLowerBound);
        } else {
            safeZone.add(new UnsignedInteger(1));
        }
        Array a = new Array();
        a.add(new UnsignedInteger(params.epochSize()));
        a.add(new UnsignedInteger(params.slotLengthMs()));
        a.add(safeZone);
        a.add(new UnsignedInteger(params.genesisWindow()));
        return a;
    }

    /**
     * UTxO: a definite map {@code {[txId, ix]: output}} in cardano-node's key order (Data.Map over TxIn: tx id bytes,
     * then index), each output's bytes copied as given; {@code a0} when nothing matched. Byte-exact with
     * cardano-node 11.0.1 (golden conns 11 and 12).
     */
    static byte[] utxo(Map<TransactionInput, byte[]> outputs) {
        TreeMap<TransactionInput, byte[]> sorted = new TreeMap<>(ServerQuery.TX_IN_ORDER);
        sorted.putAll(outputs);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        header(out, 5, sorted.size());
        for (Map.Entry<TransactionInput, byte[]> e : sorted.entrySet()) {
            Array key = new Array();
            key.add(new ByteString(HexUtil.decodeHexString(e.getKey().getTransactionId())));
            key.add(new UnsignedInteger(e.getKey().getIndex()));
            out.writeBytes(cbor(key));
            out.writeBytes(e.getValue());
        }
        return out.toByteArray();
    }

    /** A CBOR head: major type and argument, in the shortest form. */
    static void header(ByteArrayOutputStream out, int majorType, long value) {
        int mt = majorType << 5;
        if (value < 24) {
            out.write(mt | (int) value);
        } else if (value <= 0xFF) {
            out.write(mt | 24);
            out.write((int) value);
        } else if (value <= 0xFFFF) {
            out.write(mt | 25);
            out.write((int) (value >> 8));
            out.write((int) value);
        } else if (value <= 0xFFFFFFFFL) {
            out.write(mt | 26);
            for (int shift = 24; shift >= 0; shift -= 8) out.write((int) (value >> shift));
        } else {
            out.write(mt | 27);
            for (int shift = 56; shift >= 0; shift -= 8) out.write((int) (value >> shift));
        }
    }

    /** Non-canonical: maps keep insertion order, indefinite lengths stay indefinite. */
    static byte[] cbor(DataItem item) {
        return CborSerializationUtil.serialize(item, false);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
