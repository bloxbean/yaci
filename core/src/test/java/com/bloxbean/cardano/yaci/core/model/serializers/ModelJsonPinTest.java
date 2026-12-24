package com.bloxbean.cardano.yaci.core.model.serializers;

import co.nstant.in.cbor.model.Map;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.metadata.cbor.CBORMetadata;
import com.bloxbean.cardano.yaci.core.util.CborLoader;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0003 I16: a block of an era before Dijkstra maps to byte-identical JSON before and after M7c. {@code
 * compat/m7c-json-pin.txt} holds, per {@link ModelJsonPin} entry, the SHA-256 of the JSON Yaci wrote at the M7a commit
 * (51e7870) and of that JSON re-read and written again, both taken from a build of that commit. Every entry before
 * Dijkstra must match byte for byte. A Dijkstra block gains D4b's fields, so its JSON must match once they are taken
 * out.
 * <p>
 * One listed change since: {@code metadataCbor} is the metadata's source bytes, not its canonical re-encoding
 * (yaci-store#1215). An entry that differs must match once each {@code metadataCbor} is re-encoded canonically, as
 * Yaci wrote it at the pin; three fixture blocks have metadata whose source is not canonical.
 * <p>
 * And a 12-item (Leios) header's block hash: since cardano-ledger 40ab7c1582 it is Blake2b-256 of the header body
 * and the KES signature, not of the whole header (see {@link DijkstraBlockTest#headerHash}), and the header's
 * {@code header_version_info} pair is read into {@code highestSupportedMajorVersion} and {@code softwareTag}. A
 * Dijkstra entry must match once its {@code blockHash} is the whole header's hash again and those two fields are
 * taken out.
 * <p>
 * And fields added since, each taken from the source bytes and checked by SourceHashesTest and MetadataSourceCborTest:
 * a Plutus script's {@code scriptHash}, an output's {@code inlineDatumHash} and {@code referenceScriptHash}, and aux
 * data's {@code metadataLabels}. Every entry must match once they are taken out.
 */
class ModelJsonPinTest {
    /** The JSON names of D4b's fields, which no model had before M7c. */
    private static final Set<String> D4B_FIELDS = Set.of("leiosCertificate", "perasCertificate", "leiosCertInBody",
            "ebAnnouncement", "guards", "subTransactions", "requiredTopLevelGuards", "directDeposits",
            "accountBalanceIntervals", "startingAccountBalanceIntervals", "plutusV4Scripts", "blsKey",
            "maxRefScriptSizePerBlock", "maxRefScriptSizePerTx", "refScriptCostStride", "refScriptCostMultiplier",
            "maxPledgeLeverage", "minPoolMargin", "leiosAnnouncementPeriodLength", "leiosVotePeriodLength",
            "leiosDiffusionPeriodLength", "leiosCommitteeSize", "leiosQuorumStakeThreshold",
            "maxEndorserBlockReferencesSize", "maxEndorserBlockTxsSize", "maxEndorserBlockExMem",
            "maxEndorserBlockExSteps", "maxRefScriptSizePerEndorserBlock", "perasMinCandidateBlockAge",
            "perasHealingFactor", "perasCertBoost", "perasTargetCommitteeSize", "perasBootstrapRound",
            "perasQuorumThresholdSafetyMargin", "refInputsCostPerMultiAssetPolicy", "refInputsCostPerDatumByte");

    /** The JSON names of the header_version_info fields of a 12-item header. */
    private static final Set<String> HEADER_VERSION_FIELDS = Set.of("highestSupportedMajorVersion", "softwareTag");

    /** The JSON names of the fields taken from the source bytes since M7a, besides a Plutus script's scriptHash. */
    private static final Set<String> SOURCE_FIELDS = Set.of("inlineDatumHash", "referenceScriptHash",
            "metadataLabels");

    @Test
    void everyFixtureMapsToTheJsonOfM7a() throws Exception {
        List<String> pins = ModelJsonPin.lines("/compat/m7c-json-pin.txt");
        List<String> changed = new ArrayList<>();
        List<String> metadataSource = new ArrayList<>();
        int dijkstra = 0;
        int dijkstraFields = 0;
        int sourceFields = 0;
        int headerVersionFields = 0;
        int leiosHashes = 0;
        for (String pin : pins) {
            String[] parts = pin.split(" ");
            String json = ModelJsonPin.json(parts[0]);
            if (!parts[0].contains("/dijkstra/")) {
                if (sha256(json).equals(parts[1]))
                    continue;
                JsonNode tree = ModelJsonPin.JSON.readTree(json);
                sourceFields += stripSource(tree);
                if (sha256(ModelJsonPin.JSON.writeValueAsString(tree)).equals(parts[2]))
                    continue;
                canonicalMetadata(tree);
                if (sha256(ModelJsonPin.JSON.writeValueAsString(tree)).equals(parts[2]))
                    metadataSource.add(parts[0]);
                else
                    changed.add(parts[0]);
                continue;
            }
            dijkstra++;
            JsonNode tree = ModelJsonPin.JSON.readTree(json);
            dijkstraFields += strip(tree);
            headerVersionFields += stripHeaderVersion(tree);
            leiosHashes += wholeHeaderHash(tree, parts[0]);
            sourceFields += stripSource(tree);
            if (!sha256(ModelJsonPin.JSON.writeValueAsString(tree)).equals(parts[2]))
                changed.add(parts[0]);
        }
        assertThat(pins).hasSize(148);
        assertThat(dijkstra).isEqualTo(10);
        // The Leios fields of the four Musashi blocks' 12-item headers, at least
        assertThat(dijkstraFields).isGreaterThanOrEqualTo(8);
        assertThat(sourceFields).as("source fields taken out").isGreaterThan(100);
        // The four Musashi blocks, in both forms
        assertThat(headerVersionFields).as("header_version_info fields taken out").isEqualTo(2 * 2 * 4);
        assertThat(leiosHashes).as("Leios block hashes set back to the whole header's").isEqualTo(2 * 4);
        assertThat(changed).as("entries whose JSON changed").isEmpty();
        assertThat(metadataSource).as("entries whose metadataCbor is now the source").containsExactlyInAnyOrder(
                "plain:block/preprod292507.txt", "plain:block/preprod292683.txt", "plain:block/preprod4974662.txt",
                "cbor:block/preprod292507.txt", "cbor:block/preprod292683.txt", "cbor:block/preprod4974662.txt");
    }

    /** Re-encodes every {@code metadataCbor} canonically, as Yaci wrote it at the pin. */
    private static void canonicalMetadata(JsonNode node) throws Exception {
        if (node instanceof ObjectNode object && object.get("metadataCbor") != null
                && object.get("metadataCbor").isTextual()) {
            Map metadata = (Map) CborSerializationUtil.deserializeOne(
                    HexUtil.decodeHexString(object.get("metadataCbor").asText()));
            object.put("metadataCbor", HexUtil.encodeHexString(CBORMetadata.deserialize(metadata).serialize()));
        }
        for (JsonNode child : node)
            canonicalMetadata(child);
    }

    /** Takes D4b's fields out of a tree, and counts them. */
    private static int strip(JsonNode node) {
        int removed = 0;
        if (node instanceof ObjectNode object) {
            for (String field : D4B_FIELDS)
                if (object.remove(field) != null)
                    removed++;
        }
        for (JsonNode child : node)
            removed += strip(child);
        return removed;
    }

    /** Takes the header_version_info fields out of a tree, and counts them. */
    private static int stripHeaderVersion(JsonNode node) {
        int removed = 0;
        if (node instanceof ObjectNode object) {
            for (String field : HEADER_VERSION_FIELDS)
                if (object.remove(field) != null)
                    removed++;
        }
        for (JsonNode child : node)
            removed += stripHeaderVersion(child);
        return removed;
    }

    /**
     * Sets a 12-item header's blockHash back to the hash of the whole header, the rule when the pin was taken; returns
     * 1 if it differed.
     */
    private static int wholeHeaderHash(JsonNode tree, String entry) {
        byte[] header = CborSpan.of(ModelJsonPin.enveloped(CborLoader.getHexBytes(entry.substring(entry.indexOf(':') + 1))))
                .get(1).get(0).bytes();
        ObjectNode body = (ObjectNode) tree.path("header").path("headerBody");
        String whole = IndependentCbor.blake2b256(header);
        if (whole.equals(body.path("blockHash").asText()))
            return 0;
        assertThat(body.path("blockHash").asText()).as(entry).isEqualTo(DijkstraBlockTest.headerHash(header));
        body.put("blockHash", whole);
        return 1;
    }

    /** Takes the fields added from the source bytes out of a tree, and counts them. */
    private static int stripSource(JsonNode node) {
        int removed = 0;
        if (node instanceof ObjectNode object) {
            for (String field : SOURCE_FIELDS)
                if (object.remove(field) != null)
                    removed++;
            // A Plutus script's type is its name; a native script's, which had scriptHash at M7a, is a number.
            if (object.has("scriptHash") && object.path("type").isTextual()) {
                object.remove("scriptHash");
                removed++;
            }
        }
        for (JsonNode child : node)
            removed += stripSource(child);
        return removed;
    }

    private static String sha256(String json) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(json.getBytes(StandardCharsets.UTF_8)));
    }
}
