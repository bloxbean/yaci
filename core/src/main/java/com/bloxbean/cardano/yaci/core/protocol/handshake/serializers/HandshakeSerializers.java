package com.bloxbean.cardano.yaci.core.protocol.handshake.serializers;

import co.nstant.in.cbor.model.*;
import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.yaci.core.protocol.Serializer;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.*;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import lombok.extern.slf4j.Slf4j;

import java.math.BigInteger;
import java.util.*;
import java.util.Map;

//TODO -- Explore option to split N2N and N2C serializers
@Slf4j
public class HandshakeSerializers {

    // V101 has a fixed N2N wire shape. Check it before the legacy decoder can
    // default absent fields, normalize non-booleans, or narrow unsigned values.
    private static N2NVersionData decodeAppOnlyVersionData(DataItem data) {
        if (!(data instanceof Array array) || array.getDataItems().size() != 4) {
            throw new CborRuntimeException("V101 version data must contain exactly four items");
        }
        List<DataItem> items = array.getDataItems();
        if (!(items.get(0) instanceof UnsignedInteger magic)
                || !(items.get(2) instanceof UnsignedInteger peerSharing)
                || (items.get(1) != SimpleValue.TRUE && items.get(1) != SimpleValue.FALSE)
                || (items.get(3) != SimpleValue.TRUE && items.get(3) != SimpleValue.FALSE)) {
            throw new CborRuntimeException("Invalid V101 version data field types");
        }
        long networkMagic = magic.getValue().longValueExact();
        if (networkMagic > 0xffff_ffffL) {
            throw new CborRuntimeException("V101 network magic must be an unsigned 32-bit integer");
        }
        return new N2NVersionData(networkMagic, items.get(1) == SimpleValue.TRUE,
                peerSharing.getValue().intValueExact(), items.get(3) == SimpleValue.TRUE);
    }

    public enum ProposedVersionSerializer implements Serializer<ProposedVersions> {
        INSTANCE;

        @Override
        public byte[] serialize(ProposedVersions proposedVersions) {
            Array array = new Array();
            array.add(new UnsignedInteger(0));
            array.add(VersionTableSerializer.INSTANCE.serializeDI(proposedVersions.getVersionTable()));

            if (log.isDebugEnabled())
                log.debug(HexUtil.encodeHexString(CborSerializationUtil.serialize(array)));
            return CborSerializationUtil.serialize(array);
        }

        @Override
        public ProposedVersions deserializeDI(DataItem di) {
            Array array = (Array) di;
            var dataItems = array.getDataItems();
            var label = ((UnsignedInteger)dataItems.get(0)).getValue();
            if (!BigInteger.ZERO.equals(label))
                throw new RuntimeException("Expected label : " + 0 + ", found : " + label); //TODO should we throw here or return null

            var versionTableDI = dataItems.get(1);
            var versionTable = VersionTableSerializer.INSTANCE.deserializeDI(versionTableDI);

            if (versionTable.getVersionDataMap().containsKey(N2NVersionTableConstant.PROTOCOL_V101)
                    && dataItems.size() != 2) {
                throw new CborRuntimeException("V101 proposal must contain exactly two items");
            }
            return new ProposedVersions(versionTable);
        }
    }

    public enum VersionTableSerializer implements Serializer<VersionTable> {
        INSTANCE;

        @Override
        public DataItem serializeDI(VersionTable versionTable) {
            co.nstant.in.cbor.model.Map cborMap = new co.nstant.in.cbor.model.Map();
            Map<Long, VersionData> versionDataMap = versionTable.getVersionDataMap();
            versionDataMap.entrySet()
                    .forEach(entry -> {
                        if (entry.getValue() instanceof N2NVersionData) {
                            N2NVersionData versionData = (N2NVersionData) entry.getValue();
                            Array versionDataArray = new Array();
                            versionDataArray.add(new UnsignedInteger(versionData.getNetworkMagic()));
                            versionDataArray.add(versionData.getInitiatorOnlyDiffusionMode() ? SimpleValue.TRUE : SimpleValue.FALSE);

                            //TODO -- check with existing node versions
                            if (entry.getKey() >= N2NVersionTableConstant.PROTOCOL_V11) {
                                versionDataArray.add(versionData.getPeerSharing() == null ? new UnsignedInteger(0) : new UnsignedInteger(versionData.getPeerSharing()));
                                versionDataArray.add(versionData.getQuery() ? SimpleValue.TRUE : SimpleValue.FALSE);
                            }
                            cborMap.put(new UnsignedInteger(entry.getKey()), versionDataArray);
                        } else if (entry.getValue() instanceof OldN2CVersionData) {
                            cborMap.put(new UnsignedInteger(entry.getKey()), new UnsignedInteger(entry.getValue().getNetworkMagic()));
                        } else if (entry.getValue() instanceof N2CVersionData) {
                            N2CVersionData versionData = (N2CVersionData) entry.getValue();
                            Array versionDataArray = new Array();
                            versionDataArray.add(new UnsignedInteger(versionData.getNetworkMagic()));
                            versionDataArray.add(versionData.isQuery() ? SimpleValue.TRUE : SimpleValue.FALSE);
                            cborMap.put(new UnsignedInteger(entry.getKey()), versionDataArray);
                        }
                    });

            return cborMap;
        }

        @Override
        public VersionTable deserializeDI(DataItem versionTableDI) {
            co.nstant.in.cbor.model.Map cborMap = (co.nstant.in.cbor.model.Map) versionTableDI;
            Map<Long, VersionData> versionDataMap = new HashMap<>();
            cborMap.getKeys()
                    .forEach(key -> {
                        DataItem value = cborMap.get(key);
                        if (((UnsignedInteger) key).getValue().equals(
                                BigInteger.valueOf(N2NVersionTableConstant.PROTOCOL_V101))) {
                            versionDataMap.put(N2NVersionTableConstant.PROTOCOL_V101, decodeAppOnlyVersionData(value));
                            return;
                        }
                        if (value.getMajorType() == MajorType.UNSIGNED_INTEGER) { //Old N2C
                            versionDataMap.put(((UnsignedInteger) key).getValue().longValueExact(),
                                    new OldN2CVersionData(((UnsignedInteger) value).getValue().longValueExact()));
                        } else if (value.getMajorType() == MajorType.ARRAY) {
                            long versionNumber = ((UnsignedInteger) key).getValue().longValueExact();
                            if (versionNumber > 32000) { //N2C
                                Array versionDataArray = (Array) value;
                                long networkMagic = ((UnsignedInteger) versionDataArray.getDataItems().get(0)).getValue().longValueExact();
                                Boolean query = versionDataArray.getDataItems().get(1) == SimpleValue.TRUE ? Boolean.TRUE : Boolean.FALSE;

                                versionDataMap.put(versionNumber, new N2CVersionData(networkMagic, query));
                            } else { //N2N
                                Array versionDataArray = (Array) value;
                                if (versionDataArray.getDataItems().size() == 2) { //N2N 1,2,3,4,5,6,7,8,9,10
                                    long networkMagic = ((UnsignedInteger) versionDataArray.getDataItems().get(0)).getValue().longValueExact();

                                    DataItem initiatorOnlyDiffusionModeDI = versionDataArray.getDataItems().get(1);
                                    boolean iodm = initiatorOnlyDiffusionModeDI == SimpleValue.TRUE ? true : false;

                                    versionDataMap.put(versionNumber, new N2NVersionData(networkMagic, iodm));
                                } else if (versionDataArray.getDataItems().size() == 4) { //N2N 11,12
                                    long networkMagic = ((UnsignedInteger) versionDataArray.getDataItems().get(0)).getValue().longValueExact();

                                    DataItem initiatorOnlyDiffusionModeDI = versionDataArray.getDataItems().get(1);
                                    boolean iodm = initiatorOnlyDiffusionModeDI == SimpleValue.TRUE ? true : false;

                                    int peerSharing = ((UnsignedInteger) versionDataArray.getDataItems().get(2)).getValue().intValue();
                                    Boolean query = versionDataArray.getDataItems().get(3) == SimpleValue.TRUE ? Boolean.TRUE : Boolean.FALSE;

                                    versionDataMap.put(versionNumber, new N2NVersionData(networkMagic, iodm, peerSharing, query));
                                }
                            }
                        }
                    });

            return new VersionTable(versionDataMap);
        }
    }

    public enum AcceptVersionSerializer implements Serializer<AcceptVersion> {
        INSTANCE;

        @Override
        public AcceptVersion deserializeDI(DataItem di) {
            Array array = (Array) di;
            List<DataItem> dataItems = array.getDataItems();
            BigInteger label = ((UnsignedInteger) dataItems.get(0)).getValue();

            if (!BigInteger.ONE.equals(label))
                throw new CborRuntimeException("Invalid label : " + di);

            long versionNumber = ((UnsignedInteger) dataItems.get(1)).getValue().longValueExact();

            DataItem versionDataDI = dataItems.get(2);
            if (versionNumber == N2NVersionTableConstant.PROTOCOL_V101) {
                if (dataItems.size() != 3) {
                    throw new CborRuntimeException("V101 acceptance must contain exactly three items");
                }
                return new AcceptVersion(versionNumber, decodeAppOnlyVersionData(versionDataDI));
            }
            if (versionDataDI.getMajorType() == MajorType.ARRAY && versionNumber > 32000) { //N2C, V15+
                List<DataItem> n2cItems = ((Array) versionDataDI).getDataItems();
                long networkMagic = ((UnsignedInteger) n2cItems.get(0)).getValue().longValueExact();
                boolean query = n2cItems.get(1) == SimpleValue.TRUE;
                return new AcceptVersion(versionNumber, new N2CVersionData(networkMagic, query));
            } else if (versionDataDI.getMajorType() == MajorType.ARRAY) { //N2N
                return new AcceptVersion(versionNumber, decodeN2NAcceptedVersionData(versionNumber, (Array) dataItems.get(2)));
            } else if (versionDataDI.getMajorType() == MajorType.UNSIGNED_INTEGER) { //N2C
                UnsignedInteger networkMagic = (UnsignedInteger) dataItems.get(2); //versiondata == networkmagic

                return new AcceptVersion(versionNumber, new OldN2CVersionData(networkMagic.getValue().longValue()));
            } else
                throw new CborRuntimeException("Parsing error. Invalid dataitem type : " + versionDataDI);
        }

        private static N2NVersionData decodeN2NAcceptedVersionData(long versionNumber, Array versionDataArr) {
            long networkMagic = ((UnsignedInteger) versionDataArr.getDataItems().get(0)).getValue().longValueExact();
            DataItem initiatorAndResponderDiffusionModeDI = versionDataArr.getDataItems().get(1);
            boolean iardm = initiatorAndResponderDiffusionModeDI == SimpleValue.TRUE;

            // Check if this is protocol v11+ with peer sharing and query support
            if (versionNumber >= N2NVersionTableConstant.PROTOCOL_V11 && versionDataArr.getDataItems().size() == 4) {
                int peerSharing = ((UnsignedInteger) versionDataArr.getDataItems().get(2)).getValue().intValue();
                Boolean query = versionDataArr.getDataItems().get(3) == SimpleValue.TRUE ? Boolean.TRUE : Boolean.FALSE;

                return new N2NVersionData(networkMagic, iardm, peerSharing, query);
            }
            return new N2NVersionData(networkMagic, iardm);
        }

        @Override
        public DataItem serializeDI(AcceptVersion acceptVersion) {
            Array array = new Array();

            //label
            array.add(new UnsignedInteger(1));

            //version number
            array.add(new UnsignedInteger(acceptVersion.getVersionNumber()));

            VersionData acceptedData = acceptVersion.getVersionData();
            if (acceptedData instanceof OldN2CVersionData) {
                //N2C before V15: the version data is the network magic alone
                array.add(new UnsignedInteger(acceptedData.getNetworkMagic()));
                return array;
            }

            Array versionData = new Array();
            versionData.add(new UnsignedInteger(acceptedData.getNetworkMagic()));

            if (acceptedData instanceof N2NVersionData n2nVersionData) {
                versionData.add(n2nVersionData.getInitiatorOnlyDiffusionMode()? SimpleValue.TRUE: SimpleValue.FALSE);
                versionData.add(new UnsignedInteger(n2nVersionData.getPeerSharing()));
                versionData.add(n2nVersionData.getQuery() ? SimpleValue.TRUE: SimpleValue.FALSE);
            } else if (acceptedData instanceof N2CVersionData n2cVersionData) {
                versionData.add(n2cVersionData.isQuery() ? SimpleValue.TRUE : SimpleValue.FALSE);
            }

            array.add(versionData);

            return array;
        }
    }

    public enum RefuseSerializer implements Serializer<Refuse> {
        INSTANCE;

        @Override
        public DataItem serializeDI(Refuse refuse) {
            DataItem reason;
            if (refuse.getReason() instanceof ReasonVersionMismatch mismatch) {
                reason = ReasonVersionMismatchSerializer.INSTANCE.serializeDI(mismatch);
            } else if (refuse.getReason() instanceof ReasonHandshakeDecodeError decodeError) {
                reason = ReasonHandshakeDecodeErrorSerializer.INSTANCE.serializeDI(decodeError);
            } else if (refuse.getReason() instanceof ReasonRefused refused) {
                reason = ReasonRefusedSerializer.INSTANCE.serializeDI(refused);
            } else {
                throw new IllegalArgumentException("Unsupported handshake refusal reason: " + refuse.getReason());
            }
            return new Array().add(new UnsignedInteger(2)).add(reason);
        }
    }

    public enum ReasonVersionMismatchSerializer implements Serializer<ReasonVersionMismatch> {
        INSTANCE;

        @Override
        public ReasonVersionMismatch deserializeDI(DataItem di) {
            Array array = (Array) di;
            List<DataItem> dataItems = array.getDataItems();
            int label = ((UnsignedInteger) dataItems.get(0)).getValue().intValue();

            if (label != 0)
                return null;

            Array versionNoArr = (Array) dataItems.get(1);
            List<Long> versionNumbers = new ArrayList<>();

            for (DataItem vnoDI : versionNoArr.getDataItems()) {
                versionNumbers.add(((UnsignedInteger) vnoDI).getValue().longValue());
            }

            return new ReasonVersionMismatch(versionNumbers);
        }

        @Override
        public DataItem serializeDI(ReasonVersionMismatch reasonVersionMismatch) {
            Array array = new Array();
            array.add(new UnsignedInteger(0));

            if (reasonVersionMismatch.getVersionNumbers() == null) {
                array.add(new Array());
            } else {
                Array versionArr = new Array();
                for (Long version: reasonVersionMismatch.getVersionNumbers()) {
                    versionArr.add(new UnsignedInteger(version));
                }

                array.add(versionArr);
            }

            return array;
        }
    }

    public enum ReasonHandshakeDecodeErrorSerializer implements Serializer<ReasonHandshakeDecodeError> {
        INSTANCE;

        @Override
        public ReasonHandshakeDecodeError deserializeDI(DataItem di) {
            Array array = (Array) di;
            List<DataItem> dataItems = array.getDataItems();
            int label = ((UnsignedInteger) dataItems.get(0)).getValue().intValue();

            if (label != 1)
                return null;

            long versionNumber = ((UnsignedInteger) dataItems.get(1)).getValue().longValue();
            String str = ((UnicodeString) dataItems.get(2)).getString();

            return new ReasonHandshakeDecodeError(versionNumber, str);
        }

        @Override
        public DataItem serializeDI(ReasonHandshakeDecodeError reasonHandshakeDecodeError) {
            Array array = new Array();
            array.add(new UnsignedInteger(1));

            array.add(new UnsignedInteger(reasonHandshakeDecodeError.getVersionNumber()));
            array.add(new UnicodeString(reasonHandshakeDecodeError.getStr()));

            return array;
        }
    }

    public enum ReasonRefusedSerializer implements Serializer<ReasonRefused> {
        INSTANCE;

        @Override
        public ReasonRefused deserializeDI(DataItem di) {
            Array array = (Array) di;
            List<DataItem> dataItems = array.getDataItems();
            int label = ((UnsignedInteger) dataItems.get(0)).getValue().intValue();

            if (label != 2)
                return null;

            long versionNumber = ((UnsignedInteger) dataItems.get(1)).getValue().longValue();
            String str = ((UnicodeString) dataItems.get(2)).getString();

            return new ReasonRefused(versionNumber, str);
        }

        @Override
        public DataItem serializeDI(ReasonRefused reasonRefused) {
            Array array = new Array();
            array.add(new UnsignedInteger(2));

            array.add(new UnsignedInteger(reasonRefused.getVersionNumber()));
            array.add(new UnicodeString(reasonRefused.getStr()));

            return array;
        }
    }

    public enum MsgQueryReplySerializer implements Serializer<MsgQueryReply> {
        INSTANCE;

        @Override
        public DataItem serializeDI(MsgQueryReply queryReply) {
            return new Array().add(new UnsignedInteger(3))
                    .add(VersionTableSerializer.INSTANCE.serializeDI(queryReply.getVersionTable()));
        }

        @Override
        public MsgQueryReply deserializeDI(DataItem di) {
            return new MsgQueryReply(VersionTableSerializer.INSTANCE.deserializeDI(checkMsgType(di, 3).get(1)));
        }
    }

    public enum QueryReplySerializer implements Serializer<VersionTable> {
        INSTANCE;

        @Override
        public VersionTable deserializeDI(DataItem versionTableDI) {
            return VersionTableSerializer.INSTANCE.deserializeDI(versionTableDI);
        }
    }
}
