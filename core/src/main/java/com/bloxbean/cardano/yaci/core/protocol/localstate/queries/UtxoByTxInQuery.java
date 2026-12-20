package com.bloxbean.cardano.yaci.core.protocol.localstate.queries;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.Map;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.EraQuery;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** GetUTxOByTxIn, an era query: {@code [era-wrapper, [15, set(inputs)]]}. */
@Getter
@AllArgsConstructor
public class UtxoByTxInQuery implements EraQuery<UtxoByTxInQueryResult> {
    private Era era;
    private Set<TransactionInput> inputs;

    /** CCL's TransactionInput has no ordering: tx hash bytes, unsigned lexicographic, then index. */
    private static final Comparator<TransactionInput> ORDER = Comparator
            .<TransactionInput, byte[]>comparing(i -> HexUtil.decodeHexString(i.getTransactionId()),
                    java.util.Arrays::compareUnsigned)
            .thenComparingInt(TransactionInput::getIndex);

    @Override
    public DataItem serialize(AcceptVersion protocolVersion) {
        List<TransactionInput> sorted = new ArrayList<>(inputs);
        sorted.sort(ORDER);

        Array set = new Array();
        for (TransactionInput in : sorted) {
            Array txIn = new Array();
            txIn.add(new ByteString(HexUtil.decodeHexString(in.getTransactionId())));
            txIn.add(new UnsignedInteger(in.getIndex()));
            set.add(txIn);
        }
        // cardano-node's Set encoding; the golden recording (plan Task 6) re-checks the tag cut-off
        if (protocolVersion.getVersionNumber() >= N2CVersionTableConstant.PROTOCOL_V17) {
            set.setTag(258);
        }

        Array array = new Array();
        array.add(new UnsignedInteger(15));
        array.add(set);
        return wrapWithOuterArray(array);
    }

    @Override
    public UtxoByTxInQueryResult deserializeResult(AcceptVersion protocolVersion, DataItem[] di) {
        // map {[txHash, ix]: output}; shape pinned by golden transcript (plan Task 3/6). Output bytes are
        // re-serialized non-canonically (key order and indefinite lengths kept); integer widths may still differ.
        Map map = (Map) extractResultArray(di[0]).get(0);
        java.util.Map<TransactionInput, byte[]> outputs = new LinkedHashMap<>();
        for (DataItem key : map.getKeys()) {
            List<DataItem> k = ((Array) key).getDataItems();
            TransactionInput in = new TransactionInput(
                    HexUtil.encodeHexString(((ByteString) k.get(0)).getBytes()),
                    CborSerializationUtil.toInt(k.get(1)));
            outputs.put(in, CborSerializationUtil.serialize(map.get(key), false));
        }
        return new UtxoByTxInQueryResult(outputs);
    }
}
