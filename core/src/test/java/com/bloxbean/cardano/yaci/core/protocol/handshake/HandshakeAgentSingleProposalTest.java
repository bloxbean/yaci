package com.bloxbean.cardano.yaci.core.protocol.handshake;

import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ProposedVersions;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The client's state leaves Propose only when the proposal's write completes, while Session.handshake() asks for the
 * next message every 100 ms. A proposal still queued on a busy event loop must not be built a second time: the peer
 * would read a second ProposedVersions after accepting the first and close the connection.
 */
class HandshakeAgentSingleProposalTest {

    @Test
    void proposesOnceUntilReset() {
        HandshakeAgent agent = new HandshakeAgent(N2NVersionTableConstant.v11AndAbove(2));

        assertThat(agent.hasAgency()).isTrue();
        assertThat(agent.buildNextMessage()).isInstanceOf(ProposedVersions.class);
        // write not completed yet: still Propose, still has agency, but no second proposal
        assertThat(agent.hasAgency()).isTrue();
        assertThat(agent.buildNextMessage()).isNull();

        // a new connection starts a new handshake
        agent.reset();
        assertThat(agent.buildNextMessage()).isInstanceOf(ProposedVersions.class);
    }
}
