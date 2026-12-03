package com.bloxbean.cardano.yaci.core.protocol.handshake;

import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ProposedVersions;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The client's state leaves Propose only when the proposal's write completes, while Session.handshake() asks for the
 * next message every 100 ms. A proposal still queued on a busy event loop must not be built a second time: the peer
 * would read a second ProposedVersions after accepting the first and close the connection. And a poll with no live
 * connection (between an agent's reset and the reconnect attaching the new channel) must not use up the proposal.
 */
class HandshakeAgentSingleProposalTest {

    private final HandshakeAgent agent = new HandshakeAgent(N2NVersionTableConstant.v11AndAbove(2));

    @Test
    void proposesOncePerConnection() {
        agent.setChannel(new EmbeddedChannel());

        assertThat(agent.hasAgency()).isTrue();
        assertThat(agent.buildNextMessage()).isInstanceOf(ProposedVersions.class);
        // write not completed yet: still Propose, still has agency, but no second proposal on this connection
        assertThat(agent.hasAgency()).isTrue();
        assertThat(agent.buildNextMessage()).isNull();

        // a new connection starts a new handshake
        agent.reset();
        agent.setChannel(new EmbeddedChannel());
        assertThat(agent.buildNextMessage()).isInstanceOf(ProposedVersions.class);
        assertThat(agent.buildNextMessage()).isNull();
    }

    @Test
    void aPollWithoutALiveConnectionDoesNotUseUpTheProposal() {
        // Reconnect: reset first, then a poll while the old channel is gone or closed, then the new channel.
        agent.reset();
        assertThat(agent.buildNextMessage()).as("no channel").isNull();

        EmbeddedChannel old = new EmbeddedChannel();
        old.close();
        agent.setChannel(old);
        assertThat(agent.buildNextMessage()).as("closed channel").isNull();

        agent.setChannel(new EmbeddedChannel());
        assertThat(agent.buildNextMessage()).as("the new connection still proposes").isInstanceOf(ProposedVersions.class);
    }
}
