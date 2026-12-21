package com.bloxbean.cardano.yaci.core.protocol.localtx.serializers;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.protocol.Serializer;
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgAcceptTx;
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgDone;
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgRejectTx;
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgSubmitTx;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayOutputStream;
import java.util.List;

@Slf4j
public class LocalTxSubmissionSerializers {
    public enum MsgSubmitTxSerializer implements Serializer<MsgSubmitTx> {
        INSTANCE;

        @Override
        public byte[] serialize(MsgSubmitTx message) {
            Array array = new Array();
            array.add(new UnsignedInteger(0));

            Array txnArr = new Array();
            txnArr.add(new UnsignedInteger(message.getEraIndex())); //txn body type

            ByteString txBs = new ByteString(message.getTxnBytes());
            txBs.setTag(24);
            txnArr.add(txBs);

            array.add(txnArr);

            if (log.isDebugEnabled()) {
                log.debug("MsgSubmitTx (serialized) : " + HexUtil.encodeHexString(CborSerializationUtil.serialize(array)));
            }

            return CborSerializationUtil.serialize(array);
        }

        /** Server side: {@code [0, [eraIndex, tag24(bstr tx)]]}; the tx bytes are those inside the tag, untouched. */
        @Override
        public MsgSubmitTx deserializeDI(DataItem di) {
            List<DataItem> items = checkMsgType(di, 0);
            if (items.size() != 2 || !(items.get(1) instanceof Array tagged) || tagged.getDataItems().size() != 2
                    || !(tagged.getDataItems().get(0) instanceof UnsignedInteger era)
                    || !(tagged.getDataItems().get(1) instanceof ByteString tx)
                    || tx.getTag() == null || tx.getTag().getValue() != 24) {
                throw new IllegalArgumentException("MsgSubmitTx is not [0, [eraIndex, tag24(bstr)]]");
            }
            int eraIndex = era.getValue().intValueExact();
            TxBodyType type = null;
            for (TxBodyType candidate : TxBodyType.values()) {
                if (candidate.getValue() == eraIndex) type = candidate;
            }
            return new MsgSubmitTx(type, tx.getBytes(), eraIndex);
        }
    }

    public enum MsgAcceptTxSerializer implements Serializer<MsgAcceptTx> {
        INSTANCE;

        @Override
        public DataItem serializeDI(MsgAcceptTx message) {
            Array array = new Array();
            array.add(new UnsignedInteger(1));
            return array;
        }

        @Override
        public MsgAcceptTx deserializeDI(DataItem di) {
            if (log.isDebugEnabled())
                log.debug("MsgAcceptTx (serialized): {}", HexUtil.encodeHexString(CborSerializationUtil.serialize(di)));
            return new MsgAcceptTx();
        }
    }

    public enum MsgRejectTxSerializer implements Serializer<MsgRejectTx> {
        INSTANCE;

        /** The message as received: {@code reasonCbor} is the hex of the whole {@code [2, ApplyTxErr]}. */
        @Override
        public byte[] serialize(MsgRejectTx message) {
            return message.wire() != null ? message.wire() : HexUtil.decodeHexString(message.getReasonCbor());
        }

        /**
         * Server side: {@code [2, [[eraIndex, eraError]]]}, the hard-fork-combinator {@code ApplyTxErr} around the
         * era's error. {@code eraErrorCbor} is spliced in as given, never decoded and re-encoded.
         */
        public MsgRejectTx rejection(int eraIndex, byte[] eraErrorCbor) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(0x82); // array(2)
            out.write(0x02); // MsgRejectTx
            out.write(0x81); // array(1): HFC Right
            out.write(0x82); // array(2): era index, era error
            out.writeBytes(CborSerializationUtil.serialize(new UnsignedInteger(eraIndex)));
            out.writeBytes(eraErrorCbor);
            return new MsgRejectTx(out.toByteArray());
        }

        @Override
        public MsgRejectTx deserializeDI(DataItem di) {
            String reasonCbor = HexUtil.encodeHexString(CborSerializationUtil.serialize(di));
            if (log.isDebugEnabled())
                log.debug("MsgRejectTx (serialized) : {}", reasonCbor);

            return new MsgRejectTx(reasonCbor);
        }
    }

    public enum MsgDoneSerializer implements Serializer<MsgDone> {
        INSTANCE;

        @Override
        public byte[] serialize(MsgDone object) {
            Array array = new Array();
            array.add(new UnsignedInteger(3));

            if (log.isDebugEnabled())
                log.debug("MsgDone (serialized): {}", HexUtil.encodeHexString(CborSerializationUtil.serialize(array)));

            return CborSerializationUtil.serialize(array);
        }
    }
}
