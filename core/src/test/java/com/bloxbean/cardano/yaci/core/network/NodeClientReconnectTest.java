package com.bloxbean.cardano.yaci.core.network;

import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(15)
class NodeClientReconnectTest {
    private final SocketAddress peer = new InetSocketAddress("127.0.0.1", 3001);
    private final Bootstrap bootstrap = mock(Bootstrap.class);
    private final HandshakeAgent handshake = mock(HandshakeAgent.class);
    private final EmbeddedChannel first = new EmbeddedChannel();
    private final EmbeddedChannel second = new EmbeddedChannel();

    @Test
    void closeInsideHandshakeReleasesTheEventLoopBeforeReconnecting() throws Exception {
        var reconnectThread = new CompletableFuture<Thread>();
        var installed = new CountDownLatch(1);
        when(handshake.isDone()).thenReturn(true);
        doAnswer(call -> {
            installed.countDown();
            return null;
        }).when(handshake).setChannel(second);
        when(bootstrap.connect(peer)).thenReturn(first.newSucceededFuture()).thenAnswer(call -> {
            reconnectThread.complete(Thread.currentThread());
            return second.newSucceededFuture();
        });

        NodeClient client = client(true);
        try {
            client.start();
            // A failed write from a handshakeOk listener can complete closeFuture inline
            // while Agent.receiveResponse still owns the handshake monitor.
            synchronized (handshake) {
                first.close();
            }
            assertNotSame(Thread.currentThread(), reconnectThread.get(5, TimeUnit.SECONDS));
            assertTrue(installed.await(5, TimeUnit.SECONDS));
            assertTrue(client.isRunning());
        } finally {
            client.shutdown();
        }
        assertFalse(second.isOpen());
        verify(bootstrap, times(2)).connect(peer);
    }

    @Test
    void shutdownDuringReconnectDiscardsTheLateChannel() throws Exception {
        var connecting = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        second.closeFuture().addListener(future -> closed.countDown());
        var finish = new CountDownLatch(1);
        when(handshake.isDone()).thenReturn(true);
        when(bootstrap.connect(peer)).thenReturn(first.newSucceededFuture()).thenAnswer(call -> {
            connecting.countDown();
            if (!finish.await(5, TimeUnit.SECONDS))
                throw new IllegalStateException("Shutdown could not run during reconnect");
            return second.newSucceededFuture();
        });

        NodeClient client = client(true);
        try {
            client.start();
            first.close();
            assertTrue(connecting.await(5, TimeUnit.SECONDS));
            client.shutdown();
        } finally {
            finish.countDown();
        }
        assertTrue(closed.await(5, TimeUnit.SECONDS));
        assertFalse(client.isRunning());
        verify(handshake, never()).setChannel(second);
        verify(bootstrap, times(2)).connect(peer);
    }

    @Test
    void failedWriteDuringFirstHandshakeCanFinishOnTheReplacement() throws Exception {
        var done = new AtomicBoolean();
        var sent = new AtomicBoolean();
        var received = new CountDownLatch(1);
        when(handshake.isDone()).thenAnswer(call -> done.get());
        when(handshake.hasAgency()).thenAnswer(call -> !sent.get());
        doAnswer(call -> {
            synchronized (handshake) {
                if (sent.compareAndSet(false, true))
                    first.close();
            }
            return null;
        }).when(handshake).sendNextMessage();
        doAnswer(call -> {
            Thread.startVirtualThread(() -> {
                synchronized (handshake) {
                    done.set(true);
                    received.countDown();
                }
            });
            return null;
        }).when(handshake).setChannel(second);
        when(bootstrap.connect(peer)).thenReturn(first.newSucceededFuture(), second.newSucceededFuture());

        NodeClient client = client(true);
        Thread starter = Thread.startVirtualThread(client::start);
        try {
            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertTrue(starter.join(Duration.ofSeconds(5)));
            assertTrue(client.isRunning());
            verify(bootstrap, times(2)).connect(peer);
        } finally {
            starter.interrupt();
            client.shutdown();
        }
    }

    @Test
    void disabledReconnectDoesNotDialAgain() {
        when(handshake.isDone()).thenReturn(true);
        when(bootstrap.connect(peer)).thenReturn(first.newSucceededFuture());
        NodeClient client = client(false);
        try {
            client.start();
            first.close();
        } finally {
            client.shutdown();
            second.close();
        }
        verify(bootstrap).connect(peer);
    }

    private NodeClient client(boolean reconnect) {
        var config = NodeClientConfig.builder()
                .autoReconnect(reconnect)
                .maxRetryAttempts(0)
                .enableConnectionLogging(false)
                .build();
        return new NodeClient(config, handshake) {
            @Override protected SocketAddress createSocketAddress() { return peer; }
            @Override protected Bootstrap createBootstrap() { return bootstrap; }
            @Override protected EventLoopGroup configureEventLoopGroup() { return mock(EventLoopGroup.class); }
            @Override protected Class<?> getChannelClass() { return EmbeddedChannel.class; }
            @Override protected void configureChannel(Bootstrap bootstrap) {}
        };
    }
}
