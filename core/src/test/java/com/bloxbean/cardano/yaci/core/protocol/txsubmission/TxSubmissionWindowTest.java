package com.bloxbean.cardano.yaci.core.protocol.txsubmission;

import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2NVersionData;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.messges.*;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.serializers.TxSubmissionMessagesSerializers.RequestTxIdsSerializer;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TxSubmissionWindowTest {
    private TxSubmissionAgent peer(int version) {
        var peer = new TxSubmissionAgent();
        peer.setProtocolVersion(new AcceptVersion(version, new N2NVersionData(164, false, 0, false)));
        peer.sendRequest(new Init());
        for (int i = 0; i < 15; i++)
            assertTrue(peer.enqueueTransaction(String.format("%064x", i), new byte[]{(byte) i}, TxBodyType.DIJKSTRA));
        return peer;
    }

    private List<Integer> ids(TxSubmissionAgent peer, boolean blocking, int ack, int req) {
        var message = new RequestTxIds(blocking, (short) ack, (short) req);
        peer.receiveResponse(RequestTxIdsSerializer.INSTANCE.deserialize(message.serialize()));
        var reply = (ReplyTxIds) peer.buildNextMessage();
        peer.sendRequest(reply);
        return reply.getTxIdAndSizeMap().keySet().stream().map(id -> (int) id.getTxId()[31]).toList();
    }

    @Test void clampsToRemainingCreditAndNeverReadvertises() {
        var peer = peer(16);
        assertEquals(List.of(0,1,2,3,4,5,6,7,8,9), ids(peer,true,0,65535));
        assertEquals(List.of(), ids(peer,false,0,4));
        assertEquals(List.of(10,11), ids(peer,false,2,9));
        assertEquals(List.of(), ids(peer,false,1,0));
        assertEquals(List.of(12,13,14), ids(peer,true,9,64));
        assertThrows(IllegalArgumentException.class, () -> ids(peer,true,4,1));
    }

    @Test void rejectsBadAgencyUnannouncedAndDuplicateRequests() {
        assertThrows(IllegalArgumentException.class, () -> ids(peer(15),true,0,11));
        assertThrows(IllegalArgumentException.class, () -> ids(peer(16),false,0,1));
        assertThrows(IllegalArgumentException.class, () -> ids(peer(16),true,0,0));
        var peer = peer(16);
        ids(peer,true,0,1);
        assertThrows(IllegalArgumentException.class, () -> ids(peer,true,0,1));
        var id = new TxId(TxBodyType.DIJKSTRA.getEra(), new byte[32]);
        assertThrows(IllegalArgumentException.class, () -> peer(16).receiveResponse(new RequestTxs(List.of(id))));
        var duplicate = peer(16);
        ids(duplicate,true,0,1);
        assertThrows(IllegalArgumentException.class, () -> duplicate.receiveResponse(new RequestTxs(List.of(id, id))));
    }

    @Test void invalidWindowFencesLateSubmissionsAndClosesOnlyTheCurrentChannel() {
        var peer = new TxSubmissionAgent();
        peer.sendRequest(new Init());
        var stale = new EmbeddedChannel();
        var current = new EmbeddedChannel();
        peer.setChannel(current);
        var invalid = new RequestTxIds(true, (short) 0, (short) 64);
        peer.receiveResponse(stale, invalid);
        assertTrue(current.isActive());
        peer.receiveResponse(current, invalid);
        assertTrue(peer.isDone());
        assertFalse(current.isActive());
        assertFalse(peer.enqueueTransaction("ab".repeat(32), new byte[]{1}, TxBodyType.CONWAY));
        current.runPendingTasks();
        assertNull(current.readOutbound());
        stale.finishAndReleaseAll();
        current.finishAndReleaseAll();
    }

    @Test void aBodyCanOnlyBeRequestedOncePerAnnouncement() {
        checkRepeatedBodyRequest(15);
        checkRepeatedBodyRequest(16);
    }

    private void checkRepeatedBodyRequest(int version) {
        var peer = peer(version);
        var channel = new EmbeddedChannel();
        peer.setChannel(channel);
        var id = new TxId(TxBodyType.DIJKSTRA.getEra(), new byte[32]);
        var request = new RequestTxs(List.of(id));
        ids(peer, true, 0, 1);
        peer.receiveResponse(request);
        var reply = (ReplyTxs) peer.buildNextMessage();
        assertEquals(1, reply.getTxns().size());
        peer.sendRequest(reply);
        assertThrows(IllegalArgumentException.class, () -> peer.receiveResponse(request));
        assertFalse(channel.isActive());
        assertTrue(peer.isDone());
        channel.finishAndReleaseAll();
    }

    @Test void acknowledgementReleasesTheBodyRequestHistory() {
        var peer = peer(16);
        var id = new TxId(TxBodyType.DIJKSTRA.getEra(), new byte[32]);
        ids(peer, true, 0, 10);
        peer.receiveResponse(new RequestTxs(List.of(id)));
        peer.sendRequest(peer.buildNextMessage());
        assertFalse(peer.enqueueTransaction("00".repeat(32), new byte[]{1}, TxBodyType.DIJKSTRA));
        ids(peer, true, 10, 5);
        assertTrue(peer.enqueueTransaction("00".repeat(32), new byte[]{1}, TxBodyType.DIJKSTRA));
        assertEquals(List.of(0), ids(peer, true, 5, 1));
        peer.receiveResponse(new RequestTxs(List.of(id)));
        assertEquals(1, ((ReplyTxs) peer.buildNextMessage()).getTxns().size());
    }
}
