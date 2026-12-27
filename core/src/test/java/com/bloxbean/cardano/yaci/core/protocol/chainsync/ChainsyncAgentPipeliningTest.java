package com.bloxbean.cardano.yaci.core.protocol.chainsync;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.IntersectFound;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Rollbackward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.ChainsyncAgent;
import io.netty.channel.Channel;
import io.netty.channel.ChannelPromise;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class ChainsyncAgentPipeliningTest {
    private static final int REQUEST_NEXT = 0;
    private static final int BATCH_SIZE = 100;
    private final Point point = new Point(100, "aa".repeat(32));
    private final Tip tip = new Tip(new Point(200, "bb".repeat(32)), 200);

    @Test
    void rollbackward_releasesItsOutstandingRequest() {
        var channel = new ChainSyncServerAgentConcurrencyTest.StubChannel();
        var agent = pipelinedAgent(channel);
        agent.sendNextMessage(); // full pipeline of RequestNext
        assertThat(channel.writtenMessageIds()).filteredOn(id -> id == REQUEST_NEXT).hasSize(BATCH_SIZE);

        // First reply after an intersection is a Rollbackward; it answers one RequestNext
        agent.receiveResponse(new Rollbackward(point, tip));
        agent.sendNextMessage();

        assertThat(channel.writtenMessageIds()).filteredOn(id -> id == REQUEST_NEXT).hasSize(BATCH_SIZE + 1);
    }

    @Test
    void refillCountsRequestsWhoseWritesHaveNotCompleted() {
        var channel = new ChainSyncServerAgentConcurrencyTest.StubChannel();
        var agent = pipelinedAgent(channel);

        channel.holdWriteCompletion();
        agent.sendNextMessage();
        agent.sendNextMessage(); // resume while the previous batch is still queued

        assertThat(channel.writtenMessageIds()).filteredOn(id -> id == REQUEST_NEXT).hasSize(BATCH_SIZE);
    }

    @Test
    void resumeDuringResetCannotReserveTheNextWindow() throws Exception {
        checkResumeOnOldChannel(false);
    }

    @Test
    void resumeAfterReattachCannotReserveTheNextWindow() throws Exception {
        checkResumeOnOldChannel(true);
    }

    private void checkResumeOnOldChannel(boolean reattachBeforeResume) throws Exception {
        var checked = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        var old = new ChainSyncServerAgentConcurrencyTest.StubChannel() {
            boolean pause;

            @Override public boolean isActive() {
                boolean active = super.isActive();
                if (pause && checked.complete(null))
                    resume.orTimeout(5, TimeUnit.SECONDS).join();
                return active;
            }
        };
        var agent = pipelinedAgent(old);

        // Pause a resume after it observed the old channel active, just before reserving a batch.
        old.pause = true;
        var sender = CompletableFuture.runAsync(agent::sendNextMessage);
        var replacement = new ChainSyncServerAgentConcurrencyTest.StubChannel();
        try {
            checked.get(5, TimeUnit.SECONDS);
            old.close();
            agent.reset();
            if (reattachBeforeResume) agent.setChannel(replacement);
        } finally {
            resume.complete(null);
        }
        sender.get(5, TimeUnit.SECONDS);
        if (!reattachBeforeResume) agent.setChannel(replacement);
        intersect(agent);
        agent.sendNextMessage();

        assertThat(replacement.writtenMessageIds()).filteredOn(id -> id == REQUEST_NEXT).hasSize(BATCH_SIZE);
    }

    @Test
    void delayedBatchCompletionCannotTakeAgencyFromTheReplacementChannel() {
        var old = new ChainSyncServerAgentConcurrencyTest.StubChannel() {
            ChannelPromise lastWrite;

            @Override public ChannelPromise newPromise() {
                lastWrite = super.newPromise();
                return lastWrite;
            }
        };
        var agent = pipelinedAgent(old);
        old.holdWriteCompletion();
        agent.sendNextMessage();

        old.close();
        agent.reset();
        var replacement = new ChainSyncServerAgentConcurrencyTest.StubChannel();
        agent.setChannel(replacement);
        intersect(agent);
        old.lastWrite.setSuccess();
        agent.sendNextMessage();

        assertThat(replacement.writtenMessageIds()).filteredOn(id -> id == REQUEST_NEXT).hasSize(BATCH_SIZE);
    }

    private ChainsyncAgent pipelinedAgent(Channel channel) {
        var agent = new ChainsyncAgent(new Point[]{point});
        agent.enablePipelining(true);
        agent.setChannel(channel);
        intersect(agent);
        return agent;
    }

    private void intersect(ChainsyncAgent agent) {
        agent.sendNextMessage();
        agent.receiveResponse(new IntersectFound(point, tip));
    }
}
