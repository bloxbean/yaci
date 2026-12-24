package com.bloxbean.cardano.yaci.core.protocol.handshake;

import com.bloxbean.cardano.yaci.core.n2c.golden.N2cTranscript;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.*;
import com.bloxbean.cardano.yaci.core.protocol.handshake.serializers.HandshakeSerializers;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class N2CHandshakeServerTest {

    private static final long PREVIEW_MAGIC = 2;
    private static final String GOLDEN_TRANSCRIPT = "/n2c/golden/node-11.0.1-preview/transcript.jsonl";

    private static HandshakeAgent server(VersionTable table) {
        return new HandshakeAgent(table, false);
    }

    private static Message respondTo(HandshakeAgent server, VersionTable proposal) {
        server.receiveResponse(new ProposedVersions(proposal));
        return server.buildNextMessage();
    }

    @Test
    void acceptsHighestCommonN2CVersion() {
        // Ogmios v7 proposes V17..V23 with [magic, false]
        Message reply = respondTo(server(N2CVersionTableConstant.v17ToV23(PREVIEW_MAGIC)),
                N2CVersionTableConstant.v17ToV23(PREVIEW_MAGIC));

        AcceptVersion accepted = assertInstanceOf(AcceptVersion.class, reply);
        assertEquals(N2CVersionTableConstant.PROTOCOL_V23, accepted.getVersionNumber());
        N2CVersionData data = assertInstanceOf(N2CVersionData.class, accepted.getVersionData());
        assertEquals(PREVIEW_MAGIC, data.getNetworkMagic());
        assertFalse(data.isQuery());

        // [1, 32791, [2, false]] as canonical CBOR, built by hand from the spec
        assertEquals("83011980178202f4", HexUtil.encodeHexString(accepted.serialize()));
        // and byte for byte what cardano-node 11.0.1 replied on every recorded connection
        N2cTranscript golden = N2cTranscript.load(GOLDEN_TRANSCRIPT);
        for (int conn : golden.connections()) {
            for (N2cTranscript.Message recorded : golden.messages(conn, 0, false)) {
                assertEquals(HexUtil.encodeHexString(recorded.bytes()), HexUtil.encodeHexString(accepted.serialize()),
                        "the handshake reply on golden connection " + conn);
            }
        }
    }

    @Test
    void acceptEncodesN2CVersionDataAsMagicAndQuery() {
        AcceptVersion accept = new AcceptVersion(N2CVersionTableConstant.PROTOCOL_V23,
                new N2CVersionData(PREVIEW_MAGIC, false));

        byte[] bytes = HandshakeSerializers.AcceptVersionSerializer.INSTANCE.serialize(accept);
        assertEquals("83011980178202f4", HexUtil.encodeHexString(bytes));

        AcceptVersion back = HandshakeSerializers.AcceptVersionSerializer.INSTANCE.deserialize(bytes);
        assertEquals(N2CVersionTableConstant.PROTOCOL_V23, back.getVersionNumber());
        N2CVersionData data = assertInstanceOf(N2CVersionData.class, back.getVersionData());
        assertEquals(PREVIEW_MAGIC, data.getNetworkMagic());
        assertFalse(data.isQuery());
    }

    @Test
    void acceptEncodesOldN2CVersionDataAsBareMagic() {
        AcceptVersion accept = new AcceptVersion(N2CVersionTableConstant.PROTOCOL_V9,
                new OldN2CVersionData(764824073L));

        byte[] bytes = HandshakeSerializers.AcceptVersionSerializer.INSTANCE.serialize(accept);
        AcceptVersion back = HandshakeSerializers.AcceptVersionSerializer.INSTANCE.deserialize(bytes);

        OldN2CVersionData data = assertInstanceOf(OldN2CVersionData.class, back.getVersionData());
        assertEquals(764824073L, data.getNetworkMagic());
    }

    @Test
    void magicMismatchRefusesWithReason() {
        Message reply = respondTo(server(N2CVersionTableConstant.v17ToV23(2)),
                N2CVersionTableConstant.v17ToV23(1));

        Refuse refuse = assertInstanceOf(Refuse.class, reply);
        ReasonRefused reason = assertInstanceOf(ReasonRefused.class, refuse.getReason());
        assertEquals(N2CVersionTableConstant.PROTOCOL_V23, reason.getVersionNumber());
        assertTrue(reason.getStr().toLowerCase().contains("network magic"), reason.getStr());
    }

    @Test
    void noCommonVersionRefusesWithMismatch() {
        Map<Long, VersionData> old = new HashMap<>();
        for (long v = N2CVersionTableConstant.PROTOCOL_V9; v <= N2CVersionTableConstant.PROTOCOL_V12; v++) {
            old.put(v, new OldN2CVersionData(PREVIEW_MAGIC));
        }

        Message reply = respondTo(server(N2CVersionTableConstant.v17ToV23(PREVIEW_MAGIC)), new VersionTable(old));

        Refuse refuse = assertInstanceOf(Refuse.class, reply);
        ReasonVersionMismatch reason = assertInstanceOf(ReasonVersionMismatch.class, refuse.getReason());
        assertEquals(java.util.Set.copyOf(old.keySet()), java.util.Set.copyOf(reason.getVersionNumbers()));
    }

    @Test
    void queryTrueRepliesWithVersionTable() {
        VersionTable serverTable = N2CVersionTableConstant.v17ToV23(PREVIEW_MAGIC);
        HandshakeAgent server = server(serverTable);
        Map<Long, VersionData> query = new HashMap<>();
        for (long v = N2CVersionTableConstant.PROTOCOL_V17; v <= N2CVersionTableConstant.PROTOCOL_V23; v++) {
            query.put(v, new N2CVersionData(PREVIEW_MAGIC, true));
        }

        Message reply = respondTo(server, new VersionTable(query));

        MsgQueryReply queryReply = assertInstanceOf(MsgQueryReply.class, reply);
        assertEquals(serverTable.getVersionDataMap().keySet(), queryReply.getVersionTable().getVersionDataMap().keySet());

        byte[] bytes = queryReply.serialize();
        // [3, {17..23 => [2, false]}]
        assertEquals("8203a7", HexUtil.encodeHexString(bytes).substring(0, 6));
        VersionTable decoded = HandshakeSerializers.MsgQueryReplySerializer.INSTANCE.deserialize(bytes).getVersionTable();
        assertEquals(serverTable.getVersionDataMap().keySet(), decoded.getVersionDataMap().keySet());

        server.sendRequest(reply);
        assertTrue(server.isDone());
        assertFalse(server.isHandshakeSuccessful());
    }

    @Test
    void n2nServerUnchanged() {
        VersionTable table = N2NVersionTableConstant.v11AndAbove(1, false, 1, false);
        Message reply = respondTo(server(table), N2NVersionTableConstant.v11AndAbove(1, false, 1, false));

        AcceptVersion accepted = assertInstanceOf(AcceptVersion.class, reply);
        assertInstanceOf(N2NVersionData.class, accepted.getVersionData());
        assertEquals(1, accepted.getVersionData().getNetworkMagic());
    }
}
