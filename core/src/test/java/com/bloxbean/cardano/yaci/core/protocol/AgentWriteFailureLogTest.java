package com.bloxbean.cardano.yaci.core.protocol;

import com.bloxbean.cardano.yaci.core.protocol.keepalive.KeepAliveAgent;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import org.apache.log4j.AppenderSkeleton;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;
import org.apache.log4j.spi.LoggingEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A write that fails because the peer has gone (a local client such as Ogmios drops connections all the time) is
 * logged at DEBUG; any other write failure is still an ERROR. Either way the connection is closed.
 */
class AgentWriteFailureLogTest {
    private final List<LoggingEvent> events = new CopyOnWriteArrayList<>();
    private final AppenderSkeleton appender = new AppenderSkeleton() {
        @Override
        protected void append(LoggingEvent event) {
            events.add(event);
        }

        @Override
        public void close() {
            // an in-memory capture holds nothing to release
        }

        @Override
        public boolean requiresLayout() {
            return false;
        }
    };

    @BeforeEach
    void capture() {
        Logger.getLogger(Agent.class).addAppender(appender);
    }

    @AfterEach
    void release() {
        Logger.getLogger(Agent.class).removeAppender(appender);
    }

    @Test
    void brokenPipeIsDebug() {
        Level level = failWrite(ctx -> new IOException("writevAddresses(..) failed: Broken pipe"));
        assertThat(level).isEqualTo(Level.DEBUG);
    }

    @Test
    void connectionResetIsDebug() {
        Level level = failWrite(ctx -> new IOException("readAddress(..) failed: Connection reset by peer"));
        assertThat(level).isEqualTo(Level.DEBUG);
    }

    @Test
    void closedChannelIsDebug() {
        Level level = failWrite(ctx -> new ClosedChannelException());
        assertThat(level).isEqualTo(Level.DEBUG);
    }

    @Test
    void failureAfterThePeerClosedIsDebug() {
        Level level = failWrite(ctx -> {
            ctx.channel().close();
            return new IllegalStateException("anything");
        });
        assertThat(level).isEqualTo(Level.DEBUG);
    }

    @Test
    void otherFailureIsError() {
        Level level = failWrite(ctx -> new IOException("write refused"));
        assertThat(level).isEqualTo(Level.ERROR);
    }

    /** Fails the agent's write with the given cause; returns the level the failure was logged at. */
    private Level failWrite(Function<ChannelHandlerContext, Throwable> cause) {
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                promise.setFailure(cause.apply(ctx));
            }
        });
        KeepAliveAgent agent = new KeepAliveAgent();
        agent.setChannel(channel);

        agent.sendNextMessage();
        channel.runPendingTasks();

        assertThat(channel.isOpen()).as("a failed write closes the connection").isFalse();
        List<LoggingEvent> failures = events.stream()
                .filter(e -> e.getRenderedMessage().startsWith("Failed to send segment"))
                .toList();
        assertThat(failures).hasSize(1);
        channel.finishAndReleaseAll();
        return failures.get(0).getLevel();
    }
}
