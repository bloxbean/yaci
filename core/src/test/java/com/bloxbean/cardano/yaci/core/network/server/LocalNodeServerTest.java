package com.bloxbean.cardano.yaci.core.network.server;

import com.bloxbean.cardano.yaci.core.util.Waits;
import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.network.UnixSocketNodeClient;
import com.bloxbean.cardano.yaci.core.protocol.Agent;
import com.bloxbean.cardano.yaci.core.protocol.AgentListener;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.*;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.network.server.handlers.MiniProtoServerInboundHandler;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.timeout.IdleStateHandler;
import org.apache.log4j.AppenderSkeleton;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;
import org.apache.log4j.spi.LoggingEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

// the raw clients block on read; a server that never closes must fail a test, not hang the build
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LocalNodeServerTest {
    private static final long MAGIC = 2;

    @TempDir
    Path dir;

    private final List<LocalNodeServer> servers = new ArrayList<>();
    private final List<UnixSocketNodeClient> clients = new ArrayList<>();
    private final List<SocketChannel> raw = new ArrayList<>();

    @AfterEach
    void cleanUp() throws IOException {
        for (SocketChannel c : raw) c.close();
        clients.forEach(UnixSocketNodeClient::shutdown);
        servers.forEach(LocalNodeServer::shutdown);
    }

    /** An agent that records the version it is told about. Never exchanges messages. */
    static class ProbeAgent extends Agent<AgentListener> {
        private final boolean done;

        ProbeAgent() {
            this(false);
        }

        ProbeAgent(boolean done) {
            super(false);
            this.done = done;
        }

        @Override
        public int getProtocolId() {
            return 7;
        }

        @Override
        public boolean isDone() {
            return done;
        }

        @Override
        protected Message buildNextMessage() {
            return null;
        }

        @Override
        protected void processResponse(Message message) {
            // this stub agent only needs to exist; what it receives does not matter
        }
    }

    private LocalNodeServer server(Path socket, ProbeAgent... probes) {
        LocalNodeServer server = new LocalNodeServer(socket, MAGIC, () -> List.<Agent<?>>of(probes));
        servers.add(server);
        return server;
    }

    private UnixSocketNodeClient client(Path socket, CountDownLatch ok, HandshakeAgent handshake) {
        handshake.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
                ok.countDown();
            }
        });
        UnixSocketNodeClient client = new UnixSocketNodeClient(socket.toString(),
                NodeClientConfig.builder().autoReconnect(false).build(), handshake);
        clients.add(client);
        return client;
    }

    private SocketChannel rawConnect(Path socket) throws IOException {
        SocketChannel channel = SocketChannel.open(UnixDomainSocketAddress.of(socket));
        raw.add(channel);
        return channel;
    }

    private static void sendHandshake(SocketChannel channel, VersionTable table) throws IOException {
        sendSegment(channel, 0, new ProposedVersions(table).serialize());
    }

    private static void sendSegment(SocketChannel channel, int protocol, byte[] payload) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(8 + payload.length);
        buf.putInt(0).putShort((short) protocol).putShort((short) payload.length).put(payload).flip();
        while (buf.hasRemaining()) channel.write(buf);
    }

    private static ByteBuffer readFully(SocketChannel channel, int n) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(n);
        while (buf.hasRemaining()) {
            if (channel.read(buf) < 0) throw new IOException("closed before " + n + " bytes were read");
        }
        return buf.flip();
    }

    /** Reads one mux segment; returns its payload. */
    private static byte[] readSegment(SocketChannel channel) throws IOException {
        ByteBuffer header = readFully(channel, 8);
        header.getInt();
        header.getShort();
        int length = header.getShort() & 0xFFFF;
        byte[] payload = new byte[length];
        readFully(channel, length).get(payload);
        return payload;
    }

    private static void await(BooleanSupplier condition, String what) {
        Waits.await(Duration.ofSeconds(10), condition, what);
    }

    @Test
    void shutdownLeavesReplacementAlone() throws Exception {
        Path socket = dir.resolve("n2c.sock");
        LocalNodeServer s = server(socket);
        s.start();
        Files.move(socket, dir.resolve("old.sock"));
        Files.writeString(socket, "replacement");
        s.shutdown();
        assertTrue(Files.isRegularFile(socket), "shutdown removed a different file");
        assertEquals("replacement", Files.readString(socket));
    }

    @Test
    void shutdownLeavesReplacementListenerAlone() throws Exception {
        Path socket = dir.resolve("n2c.sock");
        LocalNodeServer first = server(socket);
        first.start();
        Files.delete(socket);
        server(socket).start();

        first.shutdown();
        first.shutdown();
        SocketChannel connection = rawConnect(socket);
        sendHandshake(connection, N2CVersionTableConstant.v17ToV23(MAGIC));
        assertTrue(readSegment(connection).length > 0);
    }

    @Test
    void handshakeOverUnixSocket() throws Exception {
        Path socket = dir.resolve("n2c.sock");
        server(socket).start();

        CountDownLatch ok = new CountDownLatch(1);
        HandshakeAgent handshake = new HandshakeAgent(N2CVersionTableConstant.v17ToV23(MAGIC));
        client(socket, ok, handshake).start();

        assertTrue(ok.await(10, TimeUnit.SECONDS), "handshakeOk did not fire");
        assertEquals(N2CVersionTableConstant.PROTOCOL_V23, handshake.getProtocolVersion().getVersionNumber());
    }

    @Test
    void agentsReceiveNegotiatedVersion() throws Exception {
        Path socket = dir.resolve("n2c.sock");
        ProbeAgent probe = new ProbeAgent();
        server(socket, probe).start();

        CountDownLatch ok = new CountDownLatch(1);
        client(socket, ok, new HandshakeAgent(N2CVersionTableConstant.v17ToV23(MAGIC))).start();
        assertTrue(ok.await(10, TimeUnit.SECONDS));

        await(() -> probe.getProtocolVersion() != null, "the probe agent to hear the version");
        assertEquals(32791, probe.getProtocolVersion().getVersionNumber());
    }

    @Test
    void idleConnectionStaysOpen() {
        // The N2N 10-minute idle disconnect must not apply to a local socket: Ogmios holds its connection idle.
        // Netty's IdleStateHandler reads the system clock, so an EmbeddedChannel cannot age it; assert instead that
        // the N2C session installs no IdleStateHandler (and that the N2N flag still does).
        EmbeddedChannel n2c = new EmbeddedChannel();
        EmbeddedChannel withIdle = new EmbeddedChannel();
        try {
            new NodeServerSession(n2c, N2CVersionTableConstant.v17ToV23(MAGIC), List.of(), false, ch -> {
            });
            assertNull(n2c.pipeline().get(IdleStateHandler.class));

            new NodeServerSession(withIdle, N2CVersionTableConstant.v17ToV23(MAGIC), List.of(), true, ch -> {
            });
            assertNotNull(withIdle.pipeline().get(IdleStateHandler.class));
        } finally {
            n2c.finishAndReleaseAll();
            withIdle.finishAndReleaseAll();
        }
    }

    @Test
    void staleSocketFileIsReplaced() throws Exception {
        Path socket = dir.resolve("n2c.sock");
        try (ServerSocketChannel stale = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            stale.bind(UnixDomainSocketAddress.of(socket));
        }
        assertTrue(Files.exists(socket), "precondition: a dropped server leaves its socket file behind");

        server(socket).start();

        CountDownLatch ok = new CountDownLatch(1);
        client(socket, ok, new HandshakeAgent(N2CVersionTableConstant.v17ToV23(MAGIC))).start();
        assertTrue(ok.await(10, TimeUnit.SECONDS));
    }

    @Test
    void refusesToDeleteRegularFile() throws Exception {
        Path file = dir.resolve("precious.txt");
        Files.writeString(file, "do not delete");

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> server(file).start());

        assertTrue(e.getMessage().contains(file.toString()), e.getMessage());
        assertEquals("do not delete", Files.readString(file));
    }

    @Test
    void refusesToDeleteDirectory() throws Exception {
        Path directory = Files.createDirectory(dir.resolve("n2c.sock"));
        Path inside = Files.writeString(directory.resolve("keep.txt"), "keep");

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> server(directory).start());

        assertTrue(e.getMessage().contains(directory.toString()), e.getMessage());
        assertTrue(Files.isDirectory(directory));
        assertEquals("keep", Files.readString(inside));
    }

    @Test
    void failedBindReleasesEventLoopThreads() throws Exception {
        Set<Thread> before = Set.copyOf(Thread.getAllStackTraces().keySet());
        Path socket = dir.resolve("missing").resolve("n2c.sock");

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> server(socket).start());

        assertTrue(e.getMessage().contains(socket.toString()), e.getMessage());
        assertNotNull(e.getCause(), "the bind failure is the cause");
        await(() -> Thread.getAllStackTraces().keySet().stream()
                        .filter(t -> !before.contains(t))
                        .noneMatch(t -> t.isAlive() && isEventLoopThread(t)),
                "the event-loop threads of the failed start to stop");
    }

    private static boolean isEventLoopThread(Thread t) {
        return t.getName().startsWith("kQueueEventLoopGroup") || t.getName().startsWith("epollEventLoopGroup");
    }

    @Test
    void refusesToReplaceSocketOfLiveServer() throws Exception {
        Path socket = dir.resolve("n2c.sock");
        server(socket).start();

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> server(socket).start());

        assertTrue(e.getMessage().contains(socket.toString()), e.getMessage());
        // the first server still answers
        CountDownLatch ok = new CountDownLatch(1);
        client(socket, ok, new HandshakeAgent(N2CVersionTableConstant.v17ToV23(MAGIC))).start();
        assertTrue(ok.await(10, TimeUnit.SECONDS));
    }

    @Test
    void shutdownUnlinksSocket() throws Exception {
        Path socket = dir.resolve("n2c.sock");
        LocalNodeServer server = server(socket);
        server.start();
        SocketChannel connection = rawConnect(socket);
        await(() -> server.activeConnections() == 1, "the connection to be counted");

        server.shutdown();

        assertFalse(Files.exists(socket));
        try (var entries = Files.list(dir)) {
            assertThat(entries).isEmpty();
        }
        assertEquals(0, server.activeConnections());
        assertEquals(-1, connection.read(ByteBuffer.allocate(1)), "the server must close its connections");
    }

    @Test
    void twoServersInOneJvmAreIndependent() throws Exception {
        Path socketA = dir.resolve("a.sock");
        Path socketB = dir.resolve("b.sock");
        LocalNodeServer a = server(socketA);
        LocalNodeServer b = server(socketB);
        a.start();
        b.start();
        SocketChannel toA = rawConnect(socketA);
        SocketChannel toB = rawConnect(socketB);
        await(() -> a.activeConnections() == 1 && b.activeConnections() == 1, "both connections");

        a.shutdown();

        assertEquals(-1, toA.read(ByteBuffer.allocate(1)));
        assertEquals(1, b.activeConnections());
        // B's connection is still served: it answers a handshake
        sendHandshake(toB, N2CVersionTableConstant.v17ToV23(MAGIC));
        byte[] reply = readSegment(toB);
        assertTrue(reply.length > 0);
        assertTrue(Files.exists(socketB));
    }

    @Test
    void segmentForProtocolWithoutAgentClosesConnection() throws Exception {
        Path socket = dir.resolve("n2c.sock");
        server(socket, new ProbeAgent()).start(); // serves protocol 7 only
        SocketChannel connection = rawConnect(socket);
        sendHandshake(connection, N2CVersionTableConstant.v17ToV23(MAGIC));
        readSegment(connection);

        sendSegment(connection, 9, new byte[]{(byte) 0x81, 0x01}); // tx monitor: no agent on this server

        assertEquals(-1, connection.read(ByteBuffer.allocate(1)), "the server must close, not leave the client hanging");
    }

    @Test
    void segmentForFinishedAgentClosesConnection() throws Exception {
        Path socket = dir.resolve("n2c.sock");
        server(socket, new ProbeAgent(true)).start();
        SocketChannel connection = rawConnect(socket);
        sendHandshake(connection, N2CVersionTableConstant.v17ToV23(MAGIC));
        readSegment(connection);

        sendSegment(connection, 7, new byte[]{(byte) 0x81, 0x00});

        assertEquals(-1, connection.read(ByteBuffer.allocate(1)), "the server must close, not leave the client hanging");
    }

    @Test
    void providersRequireAnExecutor() {
        NullPointerException e = assertThrows(NullPointerException.class,
                () -> new N2CProviders(null, null, null, null, null));
        assertTrue(e.getMessage().contains("providerExecutor"), e.getMessage());
    }

    @Test
    void localConnectionLifecycleIsNotLoggedAtInfo() throws Exception {
        List<LoggingEvent> events = new CopyOnWriteArrayList<>();
        AppenderSkeleton appender = capturing(events);
        List<Logger> loggers = List.of(Logger.getLogger(NodeServerSession.class),
                Logger.getLogger(MiniProtoServerInboundHandler.class));
        loggers.forEach(l -> l.addAppender(appender));
        try {
            Path socket = dir.resolve("n2c.sock");
            LocalNodeServer server = server(socket);
            server.start();
            SocketChannel connection = rawConnect(socket);
            sendHandshake(connection, N2CVersionTableConstant.v17ToV23(MAGIC));
            readSegment(connection);
            connection.close();
            await(() -> server.activeConnections() == 0, "the session to be released");
            await(() -> events.stream().anyMatch(e -> e.getRenderedMessage().startsWith("Client disconnected")),
                    "the disconnect to be logged");

            // Ogmios opens two connections per request: connect, close and disconnect are DEBUG on a local socket
            assertThat(events).filteredOn(e -> e.getLevel().isGreaterOrEqual(Level.INFO))
                    .extracting(LoggingEvent::getRenderedMessage)
                    .noneMatch(m -> m.startsWith("Client connected") || m.startsWith("Closing session")
                            || m.startsWith("Client disconnected"));
        } finally {
            loggers.forEach(l -> l.removeAppender(appender));
        }
    }

    @Test
    void n2nSessionCloseIsStillLoggedAtInfo() {
        List<LoggingEvent> events = new CopyOnWriteArrayList<>();
        AppenderSkeleton appender = capturing(events);
        Logger logger = Logger.getLogger(NodeServerSession.class);
        logger.addAppender(appender);
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            NodeServerSession session = new NodeServerSession(channel, N2NVersionTableConstant.v11AndAbove(42),
                    null, null, null);
            session.close();

            assertThat(events).filteredOn(e -> e.getRenderedMessage().startsWith("Closing session"))
                    .extracting(LoggingEvent::getLevel).isNotEmpty().containsOnly(Level.INFO);
        } finally {
            logger.removeAppender(appender);
            channel.finishAndReleaseAll();
        }
    }

    private static AppenderSkeleton capturing(List<LoggingEvent> events) {
        return new AppenderSkeleton() {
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
    }

    @Test
    void queryOnlyHandshakeClosesConnection() throws Exception {
        Path socket = dir.resolve("n2c.sock");
        LocalNodeServer server = server(socket);
        server.start();
        SocketChannel connection = rawConnect(socket);

        sendHandshake(connection, new VersionTable(Map.of(
                N2CVersionTableConstant.PROTOCOL_V23, new N2CVersionData(MAGIC, true))));

        byte[] reply = readSegment(connection);
        assertEquals(0x82, reply[0] & 0xFF, "MsgQueryReply is a two-element array");
        assertEquals(3, reply[1], "MsgQueryReply has tag 3");
        assertEquals(-1, connection.read(ByteBuffer.allocate(1)), "the server must close after a query reply");
        await(() -> server.activeConnections() == 0, "the session to be released");
    }
}
