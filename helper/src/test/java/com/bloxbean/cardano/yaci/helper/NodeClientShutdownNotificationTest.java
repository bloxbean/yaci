package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.network.NodeClient;
import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.network.TCPNodeClient;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.localstate.LocalStateQueryAgent;
import com.bloxbean.cardano.yaci.core.protocol.localstate.LocalStateQueryListener;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgAcquire;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgAcquired;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.SystemStartQuery;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.DefaultEventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(15)
class NodeClientShutdownNotificationTest {
    private final DefaultEventLoop loop = new DefaultEventLoop();

    @AfterEach
    void closeLoop() {
        loop.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }

    private final SocketAddress peer = new InetSocketAddress("127.0.0.1", 3001);
    private final LocalStateQueryAgent agent = new LocalStateQueryAgent() {
        // Both operations stay pending until the session reports a disconnect.
        @Override public void sendNextMessage() {}
    };
    private final LocalStateQueryClient queries = new LocalStateQueryClient(agent);
    private final Bootstrap bootstrap = mock(Bootstrap.class);

    @Test
    void explicitShutdownFailsWaitersAndALateCloseLeavesTheNextSessionAlone() {
        var oldChannel = mock(Channel.class);
        var newChannel = mock(Channel.class);
        var oldClose = delayedClose(oldChannel);
        delayedClose(newChannel);
        when(bootstrap.connect(peer)).thenReturn(success(oldChannel), success(newChannel));
        var node = node();
        AtomicInteger disconnects = new AtomicInteger();
        var onLoop = new AtomicBoolean();
        agent.addListener(new LocalStateQueryListener() {
            @Override public void onDisconnect() {
                onLoop.set(loop.inEventLoop());
                disconnects.incrementAndGet();
            }
        });
        try {
            node.start();
            int initial = disconnects.get();
            agent.sendRequest(new MsgAcquire(null));
            agent.receiveResponse(new MsgAcquired());
            var query = queries.executeQuery(new SystemStartQuery()).toFuture();
            var release = queries.release().toFuture();
            assertFalse(query.isDone());
            assertFalse(release.isDone());

            node.shutdown();
            assertTrue(query.isCompletedExceptionally(), "query waiter must finish on shutdown");
            assertTrue(release.isCompletedExceptionally(), "release waiter must finish on shutdown");
            assertEquals(initial + 1, disconnects.get());
            assertTrue(onLoop.get(), "shutdown must deliver disconnect on the channel event loop");

            node.start();
            var pending = queries.acquire().toFuture();
            int afterStart = disconnects.get();
            oldClose.setSuccess();
            assertFalse(pending.isDone(), "a close from the old channel must not fail the new acquire");
            assertEquals(afterStart, disconnects.get());
            node.shutdown();
            assertTrue(pending.isCompletedExceptionally());
        } finally {
            node.shutdown();
        }
    }

    @Test
    void aSecondShutdownCannotReleaseTheAgentsWhileTheFirstIsNotifyingThem() throws Exception {
        var first = mock(Channel.class);
        var second = mock(Channel.class);
        delayedClose(first);
        delayedClose(second);
        when(bootstrap.connect(peer)).thenReturn(success(first), success(second));
        var node = node();
        var holdNotification = new AtomicBoolean();
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        agent.addListener(new LocalStateQueryListener() {
            @Override public void onDisconnect() {
                if (holdNotification.compareAndSet(true, false)) {
                    entered.countDown();
                    try {
                        assertTrue(finish.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(ex);
                    }
                }
            }
        });
        try {
            node.start();
            holdNotification.set(true);
            var stopping = CompletableFuture.runAsync(node::shutdown);
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                node.shutdown();
                assertThrows(IllegalStateException.class, node::start);
            } finally {
                finish.countDown();
            }
            stopping.get(3, TimeUnit.SECONDS);
            node.start();
            assertTrue(node.isRunning());
        } finally {
            finish.countDown();
            node.shutdown();
        }
    }

    @Test
    void restartWaitsForPeerDisconnectBeforeReusingAgents() throws Exception {
        checkRestart(false, false);
        checkRestart(true, false);
    }

    @Test
    void shutdownCancelsRestartWaitingForPeerDisconnect() throws Exception {
        checkRestart(true, true);
    }

    private void checkRestart(boolean autoReconnect, boolean shutdown) throws Exception {
        try (var remote = new FakeRangePeer()) {
            var config = NodeClientConfig.builder().autoReconnect(autoReconnect).propagateStartupFailure(true).build();
            var handshake = new HandshakeAgent(N2NVersionTableConstant.v11AndAbove(FakeRangePeer.MAGIC));
            var queries = new LocalStateQueryAgent();
            var client = new TCPNodeClient("127.0.0.1", remote.port(), config, handshake, queries);
            var entered = new CountDownLatch(1);
            var finish = new CountDownLatch(1);
            try {
                client.start();
                queries.addListener(new LocalStateQueryListener() {
                    @Override public void onDisconnect() {
                        entered.countDown();
                        try {
                            assertTrue(finish.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(e);
                        }
                    }
                });
                remote.dropConnections();
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                var restart = CompletableFuture.runAsync(client::restartSession);
                // The old fixed delay let start() run after 100 ms, while disconnect was still in progress.
                assertThrows(TimeoutException.class, () -> restart.get(400, TimeUnit.MILLISECONDS));
                assertEquals(1, remote.connections.get());
                if (shutdown)
                    client.shutdown();
                finish.countDown();
                restart.get(5, TimeUnit.SECONDS);
                assertEquals(!shutdown, client.isRunning());
                assertEquals(shutdown ? 1 : 2, remote.connections.get());
            } finally {
                finish.countDown();
                client.shutdown();
            }
        }
    }

    @Test
    void restartFromDisconnectFailsFastWithoutBlockingTheEventLoop() throws Exception {
        var channel = mock(Channel.class);
        var close = delayedClose(channel);
        when(bootstrap.connect(peer)).thenReturn(success(channel));
        var client = node();
        var rejected = new AtomicBoolean();
        try {
            client.start();
            agent.addListener(new LocalStateQueryListener() {
                @Override public void onDisconnect() {
                    try {
                        client.restartSession();
                    } catch (IllegalStateException expected) {
                        rejected.set(true);
                    }
                }
            });
            loop.submit(() -> close.setSuccess()).get(3, TimeUnit.SECONDS);
            assertTrue(rejected.get());
            verify(bootstrap, times(1)).connect(peer);
        } finally {
            client.shutdown();
        }
    }

    private DefaultChannelPromise delayedClose(Channel channel) {
        when(channel.eventLoop()).thenReturn(loop);
        var closed = new DefaultChannelPromise(channel, ImmediateEventExecutor.INSTANCE);
        when(channel.isActive()).thenReturn(true);
        when(channel.close()).thenReturn(success(channel));
        when(channel.closeFuture()).thenReturn(closed);
        return closed;
    }

    private static DefaultChannelPromise success(Channel channel) {
        var result = new DefaultChannelPromise(channel, ImmediateEventExecutor.INSTANCE);
        result.setSuccess();
        return result;
    }

    private NodeClient node() {
        var handshake = mock(HandshakeAgent.class);
        when(handshake.isDone()).thenReturn(true);
        var config = NodeClientConfig.builder().autoReconnect(false).maxRetryAttempts(0).enableConnectionLogging(false).build();
        return new NodeClient(config, handshake, agent) {
            @Override protected SocketAddress createSocketAddress() { return peer; }
            @Override protected Bootstrap createBootstrap() { return bootstrap; }
            @Override protected EventLoopGroup configureEventLoopGroup() { return mock(EventLoopGroup.class); }
            @Override protected Class<?> getChannelClass() { return EmbeddedChannel.class; }
            @Override protected void configureChannel(Bootstrap bootstrap) {}
        };
    }
}
