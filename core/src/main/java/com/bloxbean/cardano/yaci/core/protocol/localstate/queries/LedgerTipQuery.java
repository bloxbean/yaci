package com.bloxbean.cardano.yaci.core.protocol.localstate.queries;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.EraQuery;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.List;

/** GetLedgerTip, an era query: {@code [0, [0, [era, [0]]]]}. */
@Getter
@AllArgsConstructor
public class LedgerTipQuery implements EraQuery<LedgerTipQueryResult> {
    private Era era;

    @Override
    public DataItem serialize(AcceptVersion protocolVersion) {
        Array array = new Array();
        array.add(new UnsignedInteger(0));
        return wrapWithOuterArray(array);
    }

    @Override
    public LedgerTipQueryResult deserializeResult(AcceptVersion protocolVersion, DataItem[] di) {
        // point is [slot, hash], or [] at origin; pinned by golden transcript (plan Task 3/6)
        List<DataItem> point = ((Array) extractResultArray(di[0]).get(0)).getDataItems();
        if (point.isEmpty()) {
            return new LedgerTipQueryResult(Point.ORIGIN);
        }
        long slot = ((UnsignedInteger) point.get(0)).getValue().longValue();
        String hash = HexUtil.encodeHexString(((ByteString) point.get(1)).getBytes());
        return new LedgerTipQueryResult(new Point(slot, hash));
    }
}
