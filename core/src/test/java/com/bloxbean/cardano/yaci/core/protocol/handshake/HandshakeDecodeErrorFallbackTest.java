package com.bloxbean.cardano.yaci.core.protocol.handshake;

import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ProposedVersions;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.Reason;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ReasonHandshakeDecodeError;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ReasonRefused;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ReasonVersionMismatch;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.Refuse;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant.PROTOCOL_V15;
import static com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant.PROTOCOL_V16;
import static org.junit.jupiter.api.Assertions.*;

/**
 * cardano-node 11.2.0 cannot decode Yaci's four-item V16 data (it expects perasSupport) and refuses the whole
 * handshake with a decode error for V16: the agent stops offering V16 so the next connection negotiates V15.
 */
class HandshakeDecodeErrorFallbackTest {
    private static final long MAGIC = 164;
    private static final String NODE_11_2_0 = "invalid encoding for perasSupport given the version NodeToNodeV_16: []";

    @Test
    void aDecodeErrorForV16DropsItFromTheTableAndTheNextProposalOffersUpToV15() {
        VersionTable table = N2NVersionTableConstant.withV16(N2NVersionTableConstant.v4AndAbove(MAGIC));
        HandshakeAgent first = new HandshakeAgent(table);
        AtomicReference<Reason> refused = new AtomicReference<>();
        first.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeError(Reason reason) {
                refused.set(reason);
            }
        });

        refuse(first, new ReasonHandshakeDecodeError(PROTOCOL_V16, NODE_11_2_0));

        assertEquals(new ReasonHandshakeDecodeError(PROTOCOL_V16, NODE_11_2_0), refused.get());
        assertNull(first.getProtocolVersion());
        assertEquals(PROTOCOL_V16, first.getDroppedVersion());
        assertFalse(table.getVersionDataMap().containsKey(PROTOCOL_V16));
        assertTrue(table.getVersionDataMap().containsKey(PROTOCOL_V15));

        //a later agent of the same client shares the table: it proposes up to V15
        HandshakeAgent next = new HandshakeAgent(table);
        next.setChannel(new EmbeddedChannel());
        ProposedVersions proposal = (ProposedVersions) next.buildNextMessage();
        assertEquals(PROTOCOL_V15, proposal.getVersionTable().getVersionDataMap().keySet().stream()
                .mapToLong(Long::longValue).max().orElseThrow());
        assertNull(next.getDroppedVersion());
    }

    @Test
    void theSameAgentProposesWithoutTheDroppedVersionAfterAReset() {
        VersionTable table = N2NVersionTableConstant.forLeiosFetch(MAGIC);
        HandshakeAgent agent = new HandshakeAgent(table);
        refuse(agent, new ReasonHandshakeDecodeError(PROTOCOL_V16, NODE_11_2_0));
        assertEquals(PROTOCOL_V16, agent.getDroppedVersion());

        agent.reset(); //a reconnect
        assertNull(agent.getDroppedVersion());
        agent.setChannel(new EmbeddedChannel()); //the reconnect's new connection
        ProposedVersions proposal = (ProposedVersions) agent.buildNextMessage();
        assertFalse(proposal.getVersionTable().getVersionDataMap().containsKey(PROTOCOL_V16));
    }

    @Test
    void otherRefusalsDropNothing() {
        for (Reason reason : List.<Reason>of(new ReasonVersionMismatch(List.of(15L)),
                new ReasonRefused(PROTOCOL_V16, "refused"),
                new ReasonHandshakeDecodeError(17, "not offered"))) {
            VersionTable table = N2NVersionTableConstant.withV16(N2NVersionTableConstant.v4AndAbove(MAGIC));
            HandshakeAgent agent = new HandshakeAgent(table);
            refuse(agent, reason);
            assertNull(agent.getDroppedVersion(), reason.toString());
            assertTrue(table.getVersionDataMap().containsKey(PROTOCOL_V16), reason.toString());
        }
    }

    @Test
    void aDecodeErrorForV15OrBelowDropsNothing() {
        for (long version : new long[]{PROTOCOL_V15, N2NVersionTableConstant.PROTOCOL_V14}) {
            VersionTable table = N2NVersionTableConstant.withV16(N2NVersionTableConstant.v4AndAbove(MAGIC));
            HandshakeAgent agent = new HandshakeAgent(table);
            refuse(agent, new ReasonHandshakeDecodeError(version, "cannot decode"));
            assertNull(agent.getDroppedVersion());
            assertTrue(table.getVersionDataMap().containsKey(version));
            assertTrue(table.getVersionDataMap().containsKey(PROTOCOL_V16));
        }
    }

    @Test
    void theLowestOfferedVersionIsNeverDropped() {
        VersionTable table = N2NVersionTableConstant.forLeiosFetch(MAGIC);
        table.getVersionDataMap().keySet().removeIf(version -> version != PROTOCOL_V16);
        HandshakeAgent agent = new HandshakeAgent(table);
        refuse(agent, new ReasonHandshakeDecodeError(PROTOCOL_V16, NODE_11_2_0));
        assertNull(agent.getDroppedVersion());
        assertTrue(table.getVersionDataMap().containsKey(PROTOCOL_V16));
    }

    @Test
    void anAppOnlyTableKeepsItsOnlyVersion() {
        VersionTable table = N2NVersionTableConstant.appOnly(MAGIC, true);
        HandshakeAgent agent = new HandshakeAgent(table);
        refuse(agent, new ReasonHandshakeDecodeError(N2NVersionTableConstant.PROTOCOL_V101, "cannot decode"));
        assertNull(agent.getDroppedVersion());
        assertTrue(N2NVersionTableConstant.isAppOnly(table));
    }

    /** The client proposes, and the peer's refusal arrives over the wire. */
    private static void refuse(HandshakeAgent client, Reason reason) {
        client.setChannel(new EmbeddedChannel()); //a live connection to propose on
        client.sendRequest(client.buildNextMessage());
        client.receiveResponse(client.deserializeResponse(new Refuse(reason).serialize()));
    }
}
