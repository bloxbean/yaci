package com.bloxbean.cardano.yaci.core.network;

import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.IntUnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

/** Reconnects against a peer that accepts connections and drops them before the handshake. */
@Timeout(30)
class NodeClientFailedReconnectTest {
    private static final int HOLD = Integer.MAX_VALUE;

    private final List<Long> acceptedAt = new CopyOnWriteArrayList<>();
    private final List<Long> closedAt = new CopyOnWriteArrayList<>();
    private final List<Socket> held = new CopyOnWriteArrayList<>();
    private ServerSocket server;
    private NodeClient client;

    @BeforeEach
    void listen() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    }

    @AfterEach
    void close() throws IOException {
        if (client != null)
            client.shutdown();
        server.close();
        for (Socket socket : held)
            socket.close();
    }

    @Test
    void repeatedEarlyClosesArePacedByTheRetryDelay() throws Exception {
        peer(connection -> 0);
        startInBackground(client(500, false, handshake()));
        Thread.sleep(1800);

        int connects = acceptedAt.size();
        assertTrue(connects >= 3 && connects <= 6, "connects: " + connects);
    }

    @Test
    void aReplacementThatLastedReconnectsAtOnce() throws Exception {
        peer(connection -> connection == 1 ? 0 : connection == 2 ? 2500 : HOLD);
        startInBackground(client(2000, false, handshake()));
        await(() -> acceptedAt.size() == 3);

        long gapMillis = TimeUnit.NANOSECONDS.toMillis(acceptedAt.get(2) - closedAt.get(1));
        assertTrue(gapMillis < 1000, "gap: " + gapMillis);
    }

    @Test
    void shutdownDuringThePauseEndsTheReconnects() throws Exception {
        peer(connection -> 0);
        CompletableFuture<Void> start = startInBackground(client(700, false, handshake()));
        await(() -> closedAt.size() == 2);
        Thread.sleep(100);
        client.shutdown();
        assertFalse(client.isRunning());
        Thread.sleep(1000);

        assertEquals(2, acceptedAt.size());
        start.get(5, TimeUnit.SECONDS);
    }

    @Test
    void failedReconnectsLeaveNoThreadWaitingForTheHandshake() throws Exception {
        Set<Thread> waiting = ConcurrentHashMap.newKeySet();
        peer(connection -> 20);
        startInBackground(client(50, false, new HandshakeAgent(N2NVersionTableConstant.v11AndAbove(1)) {
            @Override public synchronized boolean isDone() {
                waiting.add(Thread.currentThread());
                return super.isDone();
            }
        }));
        await(() -> acceptedAt.size() >= 15);
        waiting.clear();
        int before = acceptedAt.size();
        Thread.sleep(350); // each waiting thread polls every 100 ms
        int seen = waiting.size();
        int started = acceptedAt.size() - before;

        // the start() caller, the attempts of this window, and up to two that were ending as it opened
        assertTrue(seen <= started + 3, "waiting threads: " + seen + ", new connects: " + started);
    }

    @Test
    void aFailedStartAlsoStopsTheReconnectThatTookOver() throws Exception {
        var starter = new CompletableFuture<Thread>();
        peer(connection -> connection == 1 ? 0 : 300);
        client(50, true, new HandshakeAgent(N2NVersionTableConstant.v11AndAbove(1)) {
            @Override public synchronized boolean isDone() {
                if (Thread.currentThread() == starter.getNow(null) && acceptedAt.size() >= 2)
                    throw new IllegalStateException("start fails while a replacement is connected");
                return super.isDone();
            }
        });
        var failure = new CompletableFuture<Throwable>();
        Thread.ofVirtual().start(() -> {
            starter.complete(Thread.currentThread());
            try {
                client.start();
                failure.complete(null);
            } catch (Throwable e) {
                failure.complete(e);
            }
        });

        assertInstanceOf(NodeClientException.class, failure.get(10, TimeUnit.SECONDS));
        assertFalse(client.isRunning());
        int connects = acceptedAt.size();
        Thread.sleep(800);
        assertEquals(connects, acceptedAt.size());
    }

    @Test
    void appOnlyReconnectsContinueAfterAnAttemptIsDropped() throws Exception {
        // The first session counts as started, so only the reconnect attempts see the dropped connections.
        var starter = new CompletableFuture<Thread>();
        peer(connection -> connection == 1 ? 300 : 130);
        client(50, false, new HandshakeAgent(N2NVersionTableConstant.appOnly(1, true)) {
            @Override public synchronized boolean isDone() {
                return Thread.currentThread() == starter.getNow(null) || super.isDone();
            }
            @Override public boolean isHandshakeSuccessful() {
                return Thread.currentThread() == starter.getNow(null) || super.isHandshakeSuccessful();
            }
        });
        Thread.ofVirtual().start(() -> {
            starter.complete(Thread.currentThread());
            client.start();
        });

        await(() -> acceptedAt.size() >= 15);
        assertTrue(client.isRunning());
    }

    private static HandshakeAgent handshake() {
        return new HandshakeAgent(N2NVersionTableConstant.v11AndAbove(1));
    }

    private NodeClient client(int retryDelayMs, boolean propagateFailure, HandshakeAgent handshake) {
        var config = NodeClientConfig.builder()
                .initialRetryDelayMs(retryDelayMs)
                .propagateStartupFailure(propagateFailure)
                .enableConnectionLogging(false)
                .build();
        client = new TCPNodeClient("127.0.0.1", server.getLocalPort(), config, handshake);
        return client;
    }

    private static CompletableFuture<Void> startInBackground(NodeClient client) {
        var done = new CompletableFuture<Void>();
        Thread.ofVirtual().start(() -> {
            try {
                client.start();
                done.complete(null);
            } catch (Throwable e) {
                done.completeExceptionally(e);
            }
        });
        return done;
    }

    /** Accepts connections, numbered from 1, and closes each after the given milliseconds. */
    private void peer(IntUnaryOperator closeAfterMillis) {
        Thread.ofVirtual().start(() -> {
            try {
                while (true) {
                    Socket socket = server.accept();
                    held.add(socket);
                    acceptedAt.add(System.nanoTime());
                    int millis = closeAfterMillis.applyAsInt(acceptedAt.size());
                    if (millis == HOLD)
                        continue;
                    Thread.sleep(millis);
                    closedAt.add(System.nanoTime());
                    socket.close();
                }
            } catch (IOException | InterruptedException e) {
                // the test ended
            }
        });
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "condition not met in time");
            Thread.sleep(10);
        }
    }
}
