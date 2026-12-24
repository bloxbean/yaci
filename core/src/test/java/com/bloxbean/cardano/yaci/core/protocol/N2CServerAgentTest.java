package com.bloxbean.cardano.yaci.core.protocol;

import com.bloxbean.cardano.yaci.core.protocol.localtx.LocalTxSubmissionListener;
import com.bloxbean.cardano.yaci.core.protocol.localtx.LocalTxSubmissionState;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** What the shared server plumbing does when a step on the event loop fails; provider calls run inline here. */
class N2CServerAgentTest {
    private final EmbeddedChannel channel = new EmbeddedChannel();
    private final StubAgent agent = new StubAgent();

    N2CServerAgentTest() {
        agent.setChannel(channel);
    }

    @Test
    void replyThatCannotBeEncodedClosesConnection() {
        agent.offEventLoop(() -> "result", _ -> agent.reply(unencodable()), null);
        channel.runPendingTasks();

        assertThat(channel.isOpen()).isFalse();
    }

    @Test
    void failingPostedTaskClosesConnection() {
        agent.postToEventLoop(() -> {
            throw new IllegalStateException("a future's result could not be used");
        });
        channel.runPendingTasks();

        assertThat(channel.isOpen()).isFalse();
    }

    private static Message unencodable() {
        return new Message() {
            @Override
            public byte[] serialize() {
                throw new IllegalArgumentException("no wire form");
            }
        };
    }

    private static class StubAgent extends N2CServerAgent<LocalTxSubmissionListener> {
        StubAgent() {
            super("stub", Runnable::run);
            this.currentState = LocalTxSubmissionState.Idle;
        }

        @Override
        public int getProtocolId() {
            return 6;
        }

        @Override
        public boolean isDone() {
            return false;
        }

        @Override
        protected Message buildNextMessage() {
            return null;
        }

        @Override
        protected void processResponse(Message message) {
            // no messages arrive in these tests
        }
    }
}
