package com.bloxbean.cardano.yaci.core.n2c;

import com.bloxbean.cardano.yaci.core.n2c.golden.GoldenProviders;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.MempoolSnapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs everywhere (no Ogmios, no Docker): the request list {@link OgmiosOnLocalNodeServerTest} sends, the answers it
 * compares against, the comparison itself, and that the stub values {@link GoldenProviders} serves are the ones the
 * recorded JSON reports.
 */
class OgmiosDriverPlanTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JsonNode recorded = OgmiosDriverPlan.driverResponses();

    @Test
    void everyCallHasARecordedAnswerAndEveryAnswerIsCalled() {
        List<OgmiosDriverPlan.Call> calls = OgmiosDriverPlan.calls();
        Set<String> names = calls.stream().map(OgmiosDriverPlan.Call::name).collect(Collectors.toSet());
        assertThat(names).as("call names are unique").hasSize(calls.size());

        Set<String> recordedNames = new HashSet<>();
        recorded.fieldNames().forEachRemaining(recordedNames::add);
        assertThat(recordedNames).hasSize(18);
        for (OgmiosDriverPlan.Call call : calls) {
            JsonNode answer = recorded.get(call.name());
            assertThat(answer).as(call.name()).isNotNull();
            assertThat(answer.path("method").asText()).as(call.name() + " method").isEqualTo(call.method());
            assertThat(answer.path("id").asText()).as(call.name() + " id echo").isEqualTo(call.request().get("id").asText());
        }
        Set<String> notCalled = new HashSet<>(recordedNames);
        notCalled.removeAll(names);
        assertThat(notCalled).isEqualTo(OgmiosDriverPlan.NOT_REPLAYED.keySet());
        assertThat(OgmiosDriverPlan.EXCLUDED_FIELDS.keySet()).isSubsetOf(names);
    }

    @Test
    void requestParamsAreTheDriversAsRecorded() {
        OgmiosDriverPlan.Call utxo = call("queryLedgerState/utxo");
        JsonNode refs = utxo.params().get("outputReferences");
        assertThat(refs).hasSize(4); // 3 known + 1 unknown, as the driver asked
        Set<String> asked = new HashSet<>();
        refs.forEach(r -> asked.add(r.path("transaction").path("id").asText() + "#" + r.path("index").asInt()));
        Set<String> answered = new HashSet<>();
        recorded.path("queryLedgerState/utxo").path("result")
                .forEach(u -> answered.add(u.path("transaction").path("id").asText() + "#" + u.path("index").asInt()));
        assertThat(answered).hasSize(3);
        assertThat(asked).containsAll(answered);

        // the points the driver offered are the ones Ogmios reported back as intersections
        for (String name : List.of("findIntersection.tip", "findIntersection.behind10")) {
            assertThat(OgmiosDriverPlan.differences(recorded.path(name).path("result").path("intersection"),
                    call(name).params().get("points").get(0), Set.of())).as(name).isEmpty();
        }
        assertThat(call("findIntersection.origin").params().get("points").get(0).asText()).isEqualTo("origin");

        assertThat(call("submitTransaction").params().path("transaction").path("cbor").asText()).hasSizeGreaterThan(512);
        assertThat(call("hasTransaction").params().path("id").asText()).hasSize(64);
    }

    @Test
    void stubValuesAreTheOnesTheRecordedJsonReports() {
        GoldenProviders golden = GoldenProviders.create();

        golden.serveStateAsRecordedOn(3);
        assertPoint(golden.currentState().point, recorded.path("queryNetwork/tip").path("result"));
        golden.serveStateAsRecordedOn(9);
        assertPoint(golden.currentState().point, recorded.path("queryLedgerState/tip").path("result"));
        golden.serveStateAsRecordedOn(11);
        assertThat(golden.currentState().utxos).hasSize(3);
        golden.serveStateAsRecordedOn(5);
        assertThat(golden.currentState().interpreter).hasSize(recorded.path("queryLedgerState/eraSummaries").path("result").size());
        golden.serveStateAsRecordedOn(7);
        assertThat(golden.currentState().pparams).isNotNull();

        MempoolSnapshot mempool = GoldenProviders.recordedMempool();
        assertThat(mempool.slot()).isEqualTo(recorded.path("acquireMempool").path("result").path("slot").asLong());
        JsonNode sizes = recorded.path("sizeOfMempool").path("result");
        assertThat(mempool.capacityBytes()).isEqualTo(sizes.path("maxCapacity").path("bytes").asLong());
        assertThat(mempool.sizeBytes()).isEqualTo(sizes.path("currentSize").path("bytes").asLong());
        assertThat(mempool.txs()).hasSize(sizes.path("transactions").path("count").asInt());

        // the two blocks rolled forward, under the ids Ogmios computed from them
        List<Point> blocks = golden.chain().pointsWithBlocks();
        assertThat(blocks).hasSize(2);
        for (int i = 0; i < 2; i++) {
            JsonNode block = recorded.path("nextBlock." + (i + 2)).path("result").path("block");
            assertThat(blocks.get(i).getHash()).isEqualTo(block.path("id").asText());
            assertThat(blocks.get(i).getSlot()).isEqualTo(block.path("slot").asLong());
        }
        JsonNode tip = recorded.path("findIntersection.origin").path("result").path("tip");
        assertThat(golden.chain().getTip().getSlot()).isEqualTo(tip.path("slot").asLong());
        assertThat(golden.chain().getTip().getBlockHashHex()).isEqualTo(tip.path("id").asText());
        assertThat(golden.chain().getTip().getBlockNumber()).isEqualTo(tip.path("height").asLong());
    }

    @Test
    void comparisonIsSemantic() throws Exception {
        for (OgmiosDriverPlan.Call call : OgmiosDriverPlan.calls()) {
            JsonNode answer = recorded.get(call.name());
            // a re-serialized copy with its keys in another order is the same answer
            JsonNode copy = JSON.readTree(JSON.writeValueAsString(reversedKeys(answer)));
            assertThat(OgmiosDriverPlan.differences(answer, copy, Set.of())).as(call.name()).isEmpty();
        }

        JsonNode pparams = recorded.get("queryLedgerState/protocolParameters");
        ObjectNode changed = pparams.deepCopy();
        ((ObjectNode) changed.get("result")).put("minFeeCoefficient", 45);
        assertThat(OgmiosDriverPlan.differences(pparams, changed, Set.of()))
                .containsExactly("/result/minFeeCoefficient: expected 44, got 45");
        assertThat(OgmiosDriverPlan.differences(pparams, changed, Set.of("/result/minFeeCoefficient"))).isEmpty();

        assertThat(OgmiosDriverPlan.differences(JSON.readTree("{\"a\":15.0,\"b\":[1,2]}"),
                JSON.readTree("{\"b\":[1,2],\"a\":15}"), Set.of())).as("15 and 15.0").isEmpty();
        assertThat(OgmiosDriverPlan.differences(JSON.readTree("{\"a\":[1,2]}"), JSON.readTree("{\"a\":[1]}"), Set.of()))
                .contains("/a: expected 2 elements, got 1");
        assertThat(OgmiosDriverPlan.differences(JSON.readTree("{\"a\":1}"), JSON.readTree("{\"a\":1,\"b\":null}"), Set.of()))
                .containsExactly("/b: expected <absent>, got null");
        assertThat(OgmiosDriverPlan.differences(JSON.readTree("{\"a\":\"1\"}"), JSON.readTree("{\"a\":1}"), Set.of()))
                .hasSize(1);
    }

    private static JsonNode reversedKeys(JsonNode n) {
        if (n.isObject()) {
            List<String> keys = new java.util.ArrayList<>();
            n.fieldNames().forEachRemaining(keys::add);
            java.util.Collections.reverse(keys);
            ObjectNode out = JSON.createObjectNode();
            for (String k : keys) out.set(k, reversedKeys(n.get(k)));
            return out;
        }
        if (n.isArray()) {
            var out = JSON.createArrayNode();
            n.forEach(e -> out.add(reversedKeys(e)));
            return out;
        }
        return n;
    }

    private static void assertPoint(Point point, JsonNode json) {
        assertThat(point.getSlot()).isEqualTo(json.path("slot").asLong());
        assertThat(point.getHash()).isEqualTo(json.path("id").asText());
    }

    private static OgmiosDriverPlan.Call call(String name) {
        return OgmiosDriverPlan.calls().stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow();
    }
}
