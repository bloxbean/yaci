package com.bloxbean.cardano.yaci.core.protocol.localstate.server;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.MajorType;
import co.nstant.in.cbor.model.Special;
import co.nstant.in.cbor.model.Tag;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * Decodes the query of a {@code MsgQuery} into a {@link ServerQuery}. Shapes (QueryVersion2 for V17–V19, QueryVersion3
 * for V20+; the in-scope queries are the same in both):
 * <pre>
 * [0, blockQuery]          BlockQuery
 *   [0, [era, eraQuery]]     QueryIfCurrent; eraQuery: [0] GetLedgerTip, [3] GetCurrentPParams,
 *                            [6, set(addr)] GetUTxOByAddress, [15, set([txId, ix])] GetUTxOByTxIn
 *   [2, [0]] / [2, [1]]      QueryHardFork GetInterpreter / GetCurrentEra
 * [1] GetSystemStart, [2] GetChainBlockNo, [3] GetChainPoint
 * </pre>
 * Anything else, including a malformed query, is an {@link UnknownQueryException}.
 */
public final class ServerQueryDecoder {
    private static final int SET_TAG = 258;

    private ServerQueryDecoder() {
    }

    public static ServerQuery decode(DataItem query, AcceptVersion v) // NOSONAR java:S1172 the negotiated N2C version is part of the documented codec contract (ADR 0020), kept for version-dependent query decodings; callers already pass it
            throws UnknownQueryException {
        ServerQuery decoded;
        try {
            decoded = decodeTop(query);
        } catch (RuntimeException malformed) { // ClassCast, IndexOutOfBounds, Arithmetic (ints too wide)
            throw new UnknownQueryException("Malformed local state query", hex(query), malformed);
        }
        if (decoded == null) {
            throw new UnknownQueryException("Unknown or unsupported local state query", hex(query));
        }
        return decoded;
    }

    private static ServerQuery decodeTop(DataItem query) {
        List<DataItem> q = items(query);
        int tag = uint(q.get(0));
        if (q.size() == 1) {
            return switch (tag) {
                case 1 -> new ServerQuery.SystemStart();
                case 2 -> new ServerQuery.ChainBlockNo();
                case 3 -> new ServerQuery.ChainPoint();
                default -> null;
            };
        }
        if (tag == 0 && q.size() == 2) {
            return blockQuery(items(q.get(1)));
        }
        return null;
    }

    private static ServerQuery blockQuery(List<DataItem> b) {
        if (b.size() != 2) {
            return null;
        }
        int tag = uint(b.get(0));
        if (tag == 0) { // QueryIfCurrent [era, eraQuery]
            List<DataItem> ns = items(b.get(1));
            if (ns.size() != 2) {
                return null;
            }
            Era era = Era.fromInt(uint(ns.get(0)));
            // Byron queries have other shapes; none is served. Dijkstra (7) is decoded: cardano-node 11.0.1 pins
            // ouroboros-consensus ^>= 3.0.1, whose CardanoEras ends ConwayEra, DijkstraEra and whose
            // CardanoNodeToClientVersion13-19 (N2C V17-V23) enable it, so the node answers such a query (with the
            // era mismatch while the ledger is in Conway) rather than closing the connection.
            if (era == null || era == Era.Byron) {
                return null;
            }
            return eraQuery(era, items(ns.get(1)));
        }
        if (tag == 2) { // QueryHardFork
            List<DataItem> h = items(b.get(1));
            if (h.size() != 1) {
                return null;
            }
            return switch (uint(h.get(0))) {
                case 0 -> new ServerQuery.Interpreter();
                case 1 -> new ServerQuery.CurrentEra();
                default -> null;
            };
        }
        return null;
    }

    private static ServerQuery eraQuery(Era era, List<DataItem> q) {
        int tag = uint(q.get(0));
        if (q.size() == 1) {
            return switch (tag) {
                case 0 -> new ServerQuery.LedgerTip(era);
                case 3 -> new ServerQuery.CurrentPParams(era);
                case 11 -> new ServerQuery.GenesisConfig(era);
                default -> null;
            };
        }
        if (q.size() == 2) {
            return switch (tag) {
                case 6 -> new ServerQuery.UtxoByAddress(era, addresses(q.get(1)));
                case 15 -> new ServerQuery.UtxoByTxIn(era, inputs(q.get(1)));
                default -> null;
            };
        }
        return null;
    }

    /** A set with or without tag 258, in any order, repeats allowed (they collapse). */
    private static List<TransactionInput> inputs(DataItem set) {
        List<TransactionInput> inputs = new ArrayList<>();
        for (DataItem item : setItems(set)) {
            List<DataItem> in = items(item);
            if (in.size() != 2) {
                throw new IllegalArgumentException("a transaction input is [txId, ix]");
            }
            byte[] txId = ((ByteString) in.get(0)).getBytes();
            if (txId.length != 32) {
                throw new IllegalArgumentException("a transaction id is 32 bytes");
            }
            int ix = uint(in.get(1));
            if (ix > 0xFFFF) {
                throw new IllegalArgumentException("a transaction index is a Word16");
            }
            inputs.add(new TransactionInput(HexUtil.encodeHexString(txId), ix));
        }
        return inputs;
    }

    private static List<byte[]> addresses(DataItem set) {
        List<byte[]> addresses = new ArrayList<>();
        for (DataItem item : setItems(set)) {
            addresses.add(((ByteString) item).getBytes());
        }
        return addresses;
    }

    private static List<DataItem> setItems(DataItem set) {
        Tag tag = set.getTag();
        if (tag != null && tag.getValue() != SET_TAG) {
            throw new IllegalArgumentException("a set is untagged or tagged 258");
        }
        return items(set);
    }

    /** An array's items; an indefinite array decodes with a trailing BREAK, which is dropped. */
    private static List<DataItem> items(DataItem di) {
        List<DataItem> items = ((Array) di).getDataItems();
        if (!items.isEmpty() && Special.BREAK.equals(items.get(items.size() - 1))) {
            return items.subList(0, items.size() - 1);
        }
        return items;
    }

    private static int uint(DataItem di) {
        if (di.getMajorType() != MajorType.UNSIGNED_INTEGER) {
            throw new IllegalArgumentException("expected an unsigned integer");
        }
        return ((UnsignedInteger) di).getValue().intValueExact();
    }

    private static String hex(DataItem query) {
        try {
            return HexUtil.encodeHexString(CborSerializationUtil.serialize(query, false));
        } catch (RuntimeException _) {
            return String.valueOf(query);
        }
    }
}
