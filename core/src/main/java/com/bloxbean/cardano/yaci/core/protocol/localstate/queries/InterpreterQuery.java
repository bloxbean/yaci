package com.bloxbean.cardano.yaci.core.protocol.localstate.queries;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.MajorType;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Query;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary.Bound;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary.EraParams;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

import static com.bloxbean.cardano.yaci.core.util.CborSerializationUtil.toBigInteger;
import static com.bloxbean.cardano.yaci.core.util.CborSerializationUtil.toLong;

/** QueryHardFork GetInterpreter: {@code [0, [2, [0]]]}. Not wrapped in QueryIfCurrent. */
public class InterpreterQuery implements Query<InterpreterQueryResult> {

    @Override
    public DataItem serialize(AcceptVersion protocolVersion) {
        return HardForkQueries.hardFork(0);
    }

    @Override
    public InterpreterQueryResult deserializeResult(AcceptVersion protocolVersion, DataItem[] di) {
        // [4, [ [start, end|null, params], ... ]]; shapes pinned by golden transcript (plan Task 3/6)
        List<DataItem> eraItems = ((Array) ((Array) di[0]).getDataItems().get(1)).getDataItems();
        List<EraSummary> eras = new ArrayList<>();
        for (DataItem item : eraItems) {
            if (item.getMajorType() != MajorType.ARRAY) {
                continue; //BREAK of an indefinite list
            }
            List<DataItem> e = ((Array) item).getDataItems();
            Bound start = bound(e.get(0));
            Bound end = e.get(1).getMajorType() == MajorType.SPECIAL ? null : bound(e.get(1)); //null: open era
            eras.add(new EraSummary(start, end, params(e.get(2))));
        }
        return new InterpreterQueryResult(eras);
    }

    private static Bound bound(DataItem item) {
        List<DataItem> b = ((Array) item).getDataItems(); //[time, slot, epoch]
        return new Bound(toBigInteger(b.get(0)), toLong(b.get(1)), toLong(b.get(2)));
    }

    private static EraParams params(DataItem item) {
        List<DataItem> p = ((Array) item).getDataItems(); //[epochSize, slotLengthMs, safeZone, genesisWindow]
        return new EraParams(toLong(p.get(0)), toLong(p.get(1)), safeZone(p.get(2)), toLong(p.get(3)));
    }

    /** {@code [0, n, ...]} is a safe zone of n slots; any other shape (e.g. {@code [1]}) is unsafe indefinite. */
    private static OptionalLong safeZone(DataItem item) {
        List<DataItem> s = ((Array) item).getDataItems();
        if (s.size() >= 2 && toLong(s.get(0)) == 0) {
            return OptionalLong.of(toLong(s.get(1)));
        }
        return OptionalLong.empty();
    }
}
