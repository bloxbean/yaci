package com.bloxbean.cardano.yaci.core.n2c;

import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.n2c.golden.GoldenProviders;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The JSON-RPC calls the Ogmios end-to-end test sends, and what each must get back: the same requests the capture
 * driver ({@code ogmios_drive.py}) sent to Ogmios-on-cardano-node, rebuilt from the golden transcript (which holds the
 * exact UTxO references, transaction and mempool id the driver used) and the driver's own recorded answers.
 * <p>
 * Each group runs on its own WebSocket, as the driver ran them. A group with a {@code stateConn} has the state
 * provider answer as the node did on that transcript connection (the chain moved between calls during the capture).
 */
public final class OgmiosDriverPlan {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record Call(String name, String method, JsonNode params) {
        /** The request, with the call's name as the JSON-RPC id, as the driver sent it. */
        public ObjectNode request() {
            ObjectNode req = JSON.createObjectNode();
            req.put("jsonrpc", "2.0");
            req.put("method", method);
            req.put("id", name);
            if (params != null) req.set("params", params);
            return req;
        }
    }

    public record Group(String name, Integer stateConn, List<Call> calls) {
    }

    /**
     * Driver answers not replayed. evaluateTransaction: Ogmios evaluates scripts itself, so the transaction it was
     * given never reached the node and is not in the transcript (only the GetUTxOByTxIn it issued is); the call
     * cannot be rebuilt from the golden data.
     */
    public static final Map<String, String> NOT_REPLAYED = Map.of(
            "evaluateTransaction", "the evaluated transaction is not in the transcript (Ogmios evaluates locally)");

    /**
     * JSON fields excluded from the comparison, as {@code callName -> JSON pointers}. None: the requests carry the
     * driver's ids (so the {@code id} echo matches) and every other value comes from the recorded node answers, with
     * no wall-clock time in any compared response.
     */
    public static final Map<String, Set<String>> EXCLUDED_FIELDS = Map.of();

    private OgmiosDriverPlan() {
    }

    public static JsonNode driverResponses() {
        try (InputStream in = OgmiosDriverPlan.class.getResourceAsStream(GoldenProviders.DRIVER_RESPONSES_RESOURCE)) {
            if (in == null) throw new IllegalStateException("missing " + GoldenProviders.DRIVER_RESPONSES_RESOURCE);
            return JSON.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static List<Group> groups() {
        JsonNode recorded = driverResponses();

        ArrayNode refs = JSON.createArrayNode();
        for (TransactionInput in : GoldenProviders.recordedUtxoQueryInputs()) {
            ObjectNode ref = refs.addObject();
            ref.putObject("transaction").put("id", in.getTransactionId());
            ref.put("index", in.getIndex());
        }
        ObjectNode utxoParams = JSON.createObjectNode();
        utxoParams.set("outputReferences", refs);

        ObjectNode submitParams = JSON.createObjectNode();
        submitParams.putObject("transaction").put("cbor", HexUtil.encodeHexString(GoldenProviders.recordedSubmittedTx()));

        ObjectNode hasTxParams = JSON.createObjectNode();
        hasTxParams.put("id", HexUtil.encodeHexString(GoldenProviders.recordedHasTxId()));

        ObjectNode nextTxParams = JSON.createObjectNode();
        nextTxParams.put("fields", "all");

        // as the driver: the tip point is queryLedgerState/tip's answer; "behind10" came from a block lookup the
        // driver made outside Ogmios, so it is taken from the intersection Ogmios reported for it
        JsonNode ledgerTip = recorded.path("queryLedgerState/tip").path("result");
        JsonNode behind10 = recorded.path("findIntersection.behind10").path("result").path("intersection");

        return List.of(
                single("queryNetwork/tip", 3, null),
                single("queryLedgerState/eraSummaries", 5, null),
                single("queryLedgerState/protocolParameters", 7, null),
                single("queryLedgerState/tip", 9, null),
                single("queryLedgerState/utxo", 11, utxoParams),
                single("submitTransaction", null, submitParams),
                new Group("mempool", null, List.of(
                        new Call("acquireMempool", "acquireMempool", null),
                        new Call("hasTransaction", "hasTransaction", hasTxParams),
                        new Call("nextTransaction", "nextTransaction", nextTxParams),
                        new Call("sizeOfMempool", "sizeOfMempool", null),
                        new Call("releaseMempool", "releaseMempool", null))),
                new Group("chainSync", null, List.of(
                        new Call("findIntersection.origin", "findIntersection", points(JSON.getNodeFactory().textNode("origin"))),
                        new Call("findIntersection.tip", "findIntersection", points(point(ledgerTip))),
                        new Call("findIntersection.behind10", "findIntersection", points(point(behind10))),
                        new Call("nextBlock.1", "nextBlock", null),
                        new Call("nextBlock.2", "nextBlock", null),
                        new Call("nextBlock.3", "nextBlock", null))));
    }

    private static Group single(String method, Integer stateConn, JsonNode params) {
        return new Group(method, stateConn, List.of(new Call(method, method, params)));
    }

    private static ObjectNode point(JsonNode p) {
        if (!p.has("slot") || !p.has("id")) throw new IllegalStateException("not a point: " + p);
        ObjectNode point = JSON.createObjectNode();
        point.put("slot", p.get("slot").asLong());
        point.put("id", p.get("id").asText());
        return point;
    }

    private static ObjectNode points(JsonNode point) {
        ObjectNode params = JSON.createObjectNode();
        params.putArray("points").add(point);
        return params;
    }

    public static List<Call> calls() {
        return groups().stream().flatMap(g -> g.calls().stream()).toList();
    }

    // ---- semantic JSON comparison ----

    /**
     * Where {@code actual} differs from {@code expected}, as JSON pointers with both values; empty when they are the
     * same tree. Numbers compare by value (15 and 15.0 are equal), object keys in any order, arrays in order.
     */
    public static List<String> differences(JsonNode expected, JsonNode actual, Set<String> excluded) {
        List<String> out = new ArrayList<>();
        diff(expected, actual, "", excluded, out);
        return out;
    }

    private static void diff(JsonNode e, JsonNode a, String path, Set<String> excluded, List<String> out) {
        if (excluded.contains(path)) return;
        if (e == null || a == null || e.isMissingNode() || a.isMissingNode()) {
            if (!(isAbsent(e) && isAbsent(a))) out.add(path + ": expected " + shown(e) + ", got " + shown(a));
            return;
        }
        if (e.isNumber() && a.isNumber()) {
            if (e.decimalValue().compareTo(a.decimalValue()) != 0) out.add(path + ": expected " + e + ", got " + a);
            return;
        }
        if (e.getNodeType() != a.getNodeType()) {
            out.add(path + ": expected " + e.getNodeType() + " " + abbreviate(e) + ", got " + a.getNodeType() + " " + abbreviate(a));
            return;
        }
        if (e.isObject()) {
            Set<String> keys = new LinkedHashSet<>();
            e.fieldNames().forEachRemaining(keys::add);
            a.fieldNames().forEachRemaining(keys::add);
            for (String k : keys) {
                diff(e.get(k), a.get(k), path + "/" + k.replace("~", "~0").replace("/", "~1"), excluded, out);
            }
        } else if (e.isArray()) {
            if (e.size() != a.size()) out.add(path + ": expected " + e.size() + " elements, got " + a.size());
            Iterator<JsonNode> ei = e.elements();
            Iterator<JsonNode> ai = a.elements();
            for (int i = 0; ei.hasNext() && ai.hasNext(); i++) diff(ei.next(), ai.next(), path + "/" + i, excluded, out);
        } else if (!e.equals(a)) {
            out.add(path + ": expected " + abbreviate(e) + ", got " + abbreviate(a));
        }
    }

    private static boolean isAbsent(JsonNode n) {
        return n == null || n.isMissingNode();
    }

    private static String shown(JsonNode n) {
        return isAbsent(n) ? "<absent>" : abbreviate(n);
    }

    private static String abbreviate(JsonNode n) {
        String s = n.toString();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
