package com.bloxbean.cardano.yaci.core.model.serializers;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.Map;
import co.nstant.in.cbor.model.SimpleValue;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate.ProtocolParamUpdateBuilder;

import java.util.List;
import java.util.Objects;

import static com.bloxbean.cardano.yaci.core.util.CborSerializationUtil.cborUInt;
import static com.bloxbean.cardano.yaci.core.util.CborSerializationUtil.span;

/**
 * The 23 additional GetCurrentPParams fields in cardano-node 11.3.0 follow the Conway prefix in
 * update-key order. Only the Peras bootstrap round changes representation between the two codecs.
 */
public final class DijkstraPParams {
    private static final int PREFIX_SIZE = 31;
    private static final int FIRST_KEY = 34;
    private static final int LAST_KEY = 56;
    private static final int BOOTSTRAP_ROUND = 53;

    private DijkstraPParams() {
    }

    public static void appendTo(Array fields, ProtocolParamUpdate params) {
        Objects.requireNonNull(params.getMaxEndorserBlockExMem(), "maxEndorserBlockExMem");
        Objects.requireNonNull(params.getMaxEndorserBlockExSteps(), "maxEndorserBlockExSteps");
        Map update = new Map();
        UpdateSerializer.putDijkstraFields(update, params);
        for (int key = FIRST_KEY; key <= LAST_KEY; key++) {
            DataItem field = Objects.requireNonNull(update.get(cborUInt(key)), "Missing Dijkstra parameter " + key);
            if (key == BOOTSTRAP_ROUND) {
                Array round = new Array();
                if (!SimpleValue.NULL.equals(field)) round.add(field);
                field = round;
            }
            fields.add(field);
        }
    }

    public static void readInto(ProtocolParamUpdateBuilder builder, List<DataItem> fields) {
        if (fields.size() != PREFIX_SIZE + LAST_KEY - FIRST_KEY + 1)
            throw new IllegalArgumentException("Expected 54 Dijkstra protocol parameters");
        Map update = new Map();
        for (int key = FIRST_KEY; key <= LAST_KEY; key++) {
            DataItem field = fields.get(PREFIX_SIZE + key - FIRST_KEY);
            if (key == BOOTSTRAP_ROUND) {
                if (!(field instanceof Array round) || round.getDataItems().size() > 1)
                    throw new IllegalArgumentException("Expected [] or [round] for perasBootstrapRound");
                List<DataItem> items = round.getDataItems();
                if (!items.isEmpty() && !(items.getFirst() instanceof UnsignedInteger))
                    throw new IllegalArgumentException("Expected unsigned perasBootstrapRound");
                field = items.isEmpty() ? SimpleValue.NULL : items.getFirst();
            }
            update.put(cborUInt(key), field);
        }
        UpdateSerializer.readDijkstraFields(builder, RawProtocolParamUpdate.lenient(span(update), Era.Dijkstra));
    }
}
