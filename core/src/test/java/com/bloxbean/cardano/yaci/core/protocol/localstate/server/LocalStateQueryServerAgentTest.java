package com.bloxbean.cardano.yaci.core.protocol.localstate.server;

import com.bloxbean.cardano.yaci.core.util.Waits;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.network.UnixSocketNodeClient;
import com.bloxbean.cardano.yaci.core.network.server.LocalNodeServer;
import com.bloxbean.cardano.yaci.core.network.server.N2CProviders;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2CVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ProposedVersions;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.localstate.LocalStateQueryAgent;
import com.bloxbean.cardano.yaci.core.protocol.localstate.LocalStateQueryListener;
import com.bloxbean.cardano.yaci.core.protocol.localstate.LocalStateQueryServerAgent;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Query;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.QueryResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgFailure;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.ChainPointQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.CurrentEraQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.CurrentProtocolParamsQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.GenesisConfigQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.SystemStartQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.SystemStartResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.UtxoByTxInQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.UtxoByTxInQueryResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.ServerQueryRoundTripTest.StubSnapshot;
import com.bloxbean.cardano.yaci.core.types.NonNegativeInterval;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.apache.log4j.AppenderSkeleton;
import org.apache.log4j.Logger;
import org.apache.log4j.spi.LoggingEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/** Yaci's {@link LocalStateQueryAgent} client, and raw sockets, against a {@link LocalNodeServer} with a stub provider. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LocalStateQueryServerAgentTest {
    private static final long MAGIC = 2;
    private static final Point POINT_A = new Point(87_654_321L, "ab".repeat(32));
    private static final Point POINT_B = new Point(87_654_400L, "cd".repeat(32));

    @TempDir
    Path dir;

    private static final String PROVIDER_THREAD = "lsq-provider-";
    private final java.util.concurrent.atomic.AtomicInteger threads = new java.util.concurrent.atomic.AtomicInteger();
    private final ExecutorService executor = Executors.newCachedThreadPool(
            r -> new Thread(r, PROVIDER_THREAD + threads.incrementAndGet()));
    private final List<LocalNodeServer> servers = new ArrayList<>();
    private final List<UnixSocketNodeClient> clients = new ArrayList<>();
    private final List<SocketChannel> raw = new ArrayList<>();

    @AfterEach
    void cleanUp() throws IOException {
        for (SocketChannel c : raw) c.close();
        clients.forEach(UnixSocketNodeClient::shutdown);
        servers.forEach(LocalNodeServer::shutdown);
        executor.shutdownNow();
    }

    /** Records each target; answers with {@code answer}. */
    static class StubProvider implements LocalStateProvider {
        final List<AcquireTarget> targets = new CopyOnWriteArrayList<>();
        final List<StubSnapshot> handedOut = new CopyOnWriteArrayList<>();
        volatile Function<AcquireTarget, AcquireResult> answer;

        StubProvider(Function<AcquireTarget, AcquireResult> answer) {
            this.answer = answer;
        }

        static StubProvider serving(java.util.function.Supplier<StubSnapshot> snapshots) {
            StubProvider p = new StubProvider(null);
            p.answer = target -> {
                StubSnapshot s = snapshots.get();
                p.handedOut.add(s);
                return new AcquireResult.Acquired(s);
            };
            return p;
        }

        @Override
        public AcquireResult acquire(AcquireTarget target) {
            targets.add(target);
            return answer.apply(target);
        }
    }

    private Path start(LocalStateProvider provider) {
        Path socket = dir.resolve("n2c-" + servers.size() + ".sock");
        LocalNodeServer server = new LocalNodeServer(socket, MAGIC,
                new N2CProviders(null, provider, null, null, executor));
        servers.add(server);
        server.start();
        return socket;
    }

    /** A Yaci local state query client; every listener callback lands in {@link #events}. */
    private class Client {
        final LocalStateQueryAgent agent = new LocalStateQueryAgent();
        final BlockingQueue<Object> events = new LinkedBlockingQueue<>();
        final UnixSocketNodeClient connection;

        Client(Path socket) throws InterruptedException {
            agent.addListener(new LocalStateQueryListener() {
                @Override
                public void acquired(Point point) {
                    events.add("acquired");
                }

                @Override
                public void acquireFailed(MsgFailure.Reason reason) {
                    events.add(reason);
                }

                @Override
                public void resultReceived(Query query, QueryResult result) {
                    events.add(result);
                }

                @Override
                public void released() {
                    events.add("released");
                }
            });
            CountDownLatch ok = new CountDownLatch(1);
            HandshakeAgent handshake = new HandshakeAgent(N2CVersionTableConstant.v17ToV23(MAGIC));
            handshake.addListener(new HandshakeAgentListener() {
                @Override
                public void handshakeOk() {
                    ok.countDown();
                }
            });
            UnixSocketNodeClient client = new UnixSocketNodeClient(socket.toString(),
                    NodeClientConfig.builder().autoReconnect(false).build(), handshake, agent);
            clients.add(client);
            connection = client;
            client.start();
            assertThat(ok.await(10, TimeUnit.SECONDS)).as("handshake").isTrue();
        }

        void acquire(Point point) {
            agent.acquire(point);
            agent.sendNextMessage();
        }

        void reAcquire(Point point) {
            agent.reAcquire(point);
            agent.sendNextMessage();
        }

        void release() {
            agent.release();
            agent.sendNextMessage();
        }

        void send(Query<?> query) {
            agent.query(query);
            agent.sendNextMessage();
        }

        @SuppressWarnings("unchecked")
        <R extends QueryResult> R query(Query<R> query) throws InterruptedException {
            send(query);
            return (R) next();
        }

        Object next() throws InterruptedException {
            Object event = events.poll(10, TimeUnit.SECONDS);
            if (event == null) fail("no answer within 10 s");
            return event;
        }
    }

    @Test
    void acquireQueryReleaseCycle() throws Exception {
        StubProvider provider = StubProvider.serving(StubSnapshot::new);
        Client client = new Client(start(provider));

        client.acquire(null);
        assertThat(client.next()).isEqualTo("acquired");
        assertThat(provider.targets).containsExactly(new AcquireTarget.VolatileTip());

        assertThat(client.query(new CurrentEraQuery()).era()).isEqualTo(Era.Conway);
        SystemStartResult start = client.query(new SystemStartQuery());
        assertThat(start.getYear()).isEqualTo(2022);
        assertThat(start.getDayOfYear()).isEqualTo(152);
        assertThat(start.getPicoSecondsOfDay()).isZero();

        client.release();
        assertThat(client.next()).isEqualTo("released");
        await(() -> provider.handedOut.get(0).closed, "the released snapshot to be closed");
        assertThat(provider.targets).hasSize(1);
    }

    @Test
    void reAcquireMovesSnapshot() throws Exception {
        StubSnapshot a = new StubSnapshot();
        a.point = POINT_A;
        StubSnapshot b = new StubSnapshot();
        b.point = POINT_B;
        List<StubSnapshot> queue = new ArrayList<>(List.of(a, b));
        StubProvider provider = StubProvider.serving(() -> queue.remove(0));
        Client client = new Client(start(provider));

        client.acquire(null);
        assertThat(client.next()).isEqualTo("acquired");
        assertThat(client.query(new ChainPointQuery()).getChainPoint()).isEqualTo(POINT_A);

        client.reAcquire(null);
        assertThat(client.next()).isEqualTo("acquired");
        await(() -> a.closed, "the old snapshot to be closed");
        assertThat(client.query(new ChainPointQuery()).getChainPoint()).isEqualTo(POINT_B);
        assertThat(b.closed).isFalse();
        assertThat(provider.targets).containsExactly(new AcquireTarget.VolatileTip(), new AcquireTarget.VolatileTip());
    }

    @Test
    void specificPointOutOfWindowFails() throws Exception {
        StubProvider provider = new StubProvider(target ->
                new LocalStateProvider.AcquireResult.Failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD));
        Client client = new Client(start(provider));
        Point old = new Point(10, "01".repeat(32));

        client.acquire(old);
        assertThat(client.next()).isEqualTo(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD);
        assertThat(provider.targets).containsExactly(new AcquireTarget.SpecificPoint(old));

        // back to Idle: the same connection can acquire again
        provider.answer = target -> new LocalStateProvider.AcquireResult.Acquired(new StubSnapshot());
        client.acquire(null);
        assertThat(client.next()).isEqualTo("acquired");
    }

    @Test
    void queryBeforeAcquireClosesConnection() throws Exception {
        StubProvider provider = StubProvider.serving(StubSnapshot::new);
        SocketChannel connection = rawHandshake(start(provider));

        sendSegment(connection, 7, "8203" + "8101"); // MsgQuery GetSystemStart in Idle

        assertThat(connection.read(ByteBuffer.allocate(1))).as("the server must close the connection").isEqualTo(-1);
        assertThat(provider.targets).isEmpty();
    }

    @Test
    void unknownQueryClosesConnectionAndLogs() throws Exception {
        List<String> logs = new CopyOnWriteArrayList<>();
        AppenderSkeleton appender = new AppenderSkeleton() {
            @Override
            protected void append(LoggingEvent event) {
                logs.add(event.getRenderedMessage());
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
        Logger logger = Logger.getLogger(LocalStateQueryServerAgent.class);
        logger.addAppender(appender);
        try {
            StubProvider provider = StubProvider.serving(StubSnapshot::new);
            SocketChannel connection = rawHandshake(start(provider));

            sendSegment(connection, 7, "8108"); // MsgAcquire VolatileTip
            assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8101");
            String getStakePools = "8200820082068110";
            sendSegment(connection, 7, "8203" + getStakePools);

            assertThat(connection.read(ByteBuffer.allocate(1))).as("the server must close the connection")
                    .isEqualTo(-1);
            await(() -> logs.stream().anyMatch(l -> l.contains(getStakePools)), "the query's hex in the log");
            await(() -> provider.handedOut.get(0).closed, "the snapshot to be closed on disconnect");
        } finally {
            logger.removeAppender(appender);
        }
    }

    @Test
    void snapshotNotClosedWhileQueryRuns() throws Exception {
        List<String> sequence = new CopyOnWriteArrayList<>();
        CountDownLatch queryStarted = new CountDownLatch(1);
        CountDownLatch finishQuery = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger closes = new java.util.concurrent.atomic.AtomicInteger();
        StubProvider provider = StubProvider.serving(() -> new StubSnapshot() {
            @Override
            public Map<TransactionInput, byte[]> utxoByTxIn(Set<TransactionInput> in) {
                sequence.add("query-start");
                queryStarted.countDown();
                try {
                    finishQuery.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                sequence.add("query-end");
                return super.utxoByTxIn(in);
            }

            @Override
            public void close() {
                sequence.add("close");
                closes.incrementAndGet();
                super.close();
            }
        });
        Path socket = start(provider);
        LocalNodeServer server = servers.get(servers.size() - 1);
        Client client = new Client(socket);
        client.acquire(null);
        assertThat(client.next()).isEqualTo("acquired");

        client.send(new UtxoByTxInQuery(Era.Conway, Set.of(new TransactionInput(ServerQueryRoundTripTest.H1, 1))));
        assertThat(queryStarted.await(10, TimeUnit.SECONDS)).isTrue();

        // the client drops mid-query; the server sees the disconnect while the lookup is still running
        client.connection.shutdown();
        await(() -> server.activeConnections() == 0, "the server to see the disconnect");
        // give a premature close the chance to run
        assertThat(Waits.within(Duration.ofMillis(300), () -> sequence.contains("close")))
                .as("close() must wait for the running query").isFalse();

        finishQuery.countDown();
        await(() -> closes.get() == 1, "the snapshot to be closed once the query returned");
        assertThat(Waits.within(Duration.ofMillis(200), () -> closes.get() > 1)).as("a second close").isFalse();
        assertThat(sequence).containsExactly("query-start", "query-end", "close");
        assertThat(closes).hasValue(1);
    }

    @Test
    void snapshotAcquiredAfterDisconnectIsClosedOnTheExecutor() throws Exception {
        CountDownLatch acquireStarted = new CountDownLatch(1);
        CountDownLatch finishAcquire = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> closeThread = new java.util.concurrent.atomic.AtomicReference<>();
        StubSnapshot late = new StubSnapshot() {
            @Override
            public void close() {
                closeThread.set(Thread.currentThread().getName());
                super.close();
            }
        };
        StubProvider provider = new StubProvider(target -> {
            acquireStarted.countDown();
            try {
                finishAcquire.await(10, TimeUnit.SECONDS); // the client leaves while the provider is still acquiring
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return new LocalStateProvider.AcquireResult.Acquired(late);
        });
        Path socket = start(provider);
        LocalNodeServer server = servers.get(servers.size() - 1);
        Client client = new Client(socket);
        client.acquire(null);
        assertThat(acquireStarted.await(10, TimeUnit.SECONDS)).isTrue();

        client.connection.shutdown();
        await(() -> server.activeConnections() == 0, "the server to see the disconnect");
        finishAcquire.countDown();

        await(() -> late.closed, "the late snapshot to be closed");
        // a host's close may block (a RocksDB snapshot, a pooled connection): it must not run on an event loop
        assertThat(closeThread.get()).startsWith(PROVIDER_THREAD);
    }

    @Test
    void slowProviderDoesNotBlockOtherConnections() throws Exception {
        CountDownLatch slowCallStarted = new CountDownLatch(1);
        CountDownLatch releaseSlowCall = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> slowCallThread = new java.util.concurrent.atomic.AtomicReference<>();
        StubProvider provider = StubProvider.serving(() -> new StubSnapshot() {
            @Override
            public Map<TransactionInput, byte[]> utxoByTxIn(Set<TransactionInput> in) {
                slowCallThread.set(Thread.currentThread().getName());
                slowCallStarted.countDown();
                try {
                    releaseSlowCall.await(3, TimeUnit.SECONDS); // a slow lookup, until the test lets it go
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return super.utxoByTxIn(in);
            }
        });
        Path socket = start(provider);
        Client a = new Client(socket);
        Client b = new Client(socket);

        a.acquire(null);
        assertThat(a.next()).isEqualTo("acquired");
        b.acquire(null);
        assertThat(b.next()).isEqualTo("acquired");

        a.send(new UtxoByTxInQuery(Era.Conway, Set.of(new TransactionInput(ServerQueryRoundTripTest.H1, 1))));
        assertThat(slowCallStarted.await(10, TimeUnit.SECONDS)).isTrue();
        // connections may sit on different event loops, so timing alone cannot show it: the call runs on the executor
        assertThat(slowCallThread.get()).startsWith(PROVIDER_THREAD);

        long t0 = System.nanoTime();
        SystemStartResult start = b.query(new SystemStartQuery());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertThat(start.getYear()).isEqualTo(2022);
        assertThat(elapsedMs).as("B's GetSystemStart while A's lookup sleeps").isLessThan(1000);
        releaseSlowCall.countDown();

        // A still gets its answer
        assertThat(((UtxoByTxInQueryResult) a.next()).outputs()).hasSize(1);
    }

    /** Captures the agent's log lines for the duration of {@code body}. */
    private static List<String> capturingLogs(ThrowingRunnable body) throws Exception {
        List<String> logs = new CopyOnWriteArrayList<>();
        AppenderSkeleton appender = new AppenderSkeleton() {
            @Override
            protected void append(LoggingEvent event) {
                logs.add(event.getLevel() + " " + event.getRenderedMessage());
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
        Logger logger = Logger.getLogger(LocalStateQueryServerAgent.class);
        logger.addAppender(appender);
        try {
            body.run(logs);
        } finally {
            logger.removeAppender(appender);
        }
        return logs;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run(List<String> logs) throws Exception;
    }

    @Test
    void unknownQueryLogsTheBytesReceived() throws Exception {
        capturingLogs(logs -> {
            StubProvider provider = StubProvider.serving(StubSnapshot::new);
            SocketChannel connection = rawHandshake(start(provider));
            sendSegment(connection, 7, "8108");
            assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8101");

            // GetStakePools with its query tag 16 in a 5-byte head: re-encoding would log 8200820082068110
            String received = "820082008206811a00000010";
            sendSegment(connection, 7, "8203" + received);
            assertThat(connection.read(ByteBuffer.allocate(1))).isEqualTo(-1);
            await(() -> logs.stream().anyMatch(l -> l.contains(received)), "the received bytes in the log");
        });
    }

    @Test
    void nonConwayPParamsIsAnUnknownQuery() throws Exception {
        capturingLogs(logs -> {
            StubProvider provider = StubProvider.serving(() -> {
                StubSnapshot s = new StubSnapshot();
                s.era = Era.Babbage;
                return s;
            });
            SocketChannel connection = rawHandshake(start(provider));
            sendSegment(connection, 7, "8108");
            assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8101");

            String babbagePParams = "82008200820581" + "03"; // QueryIfCurrent Babbage GetCurrentPParams
            sendSegment(connection, 7, "8203" + babbagePParams);
            assertThat(connection.read(ByteBuffer.allocate(1))).isEqualTo(-1);
            await(() -> logs.stream().anyMatch(l -> l.startsWith("WARN") && l.contains(babbagePParams)),
                    "a warning with the query's hex");
            assertThat(logs).noneMatch(l -> l.startsWith("ERROR"));
        });
    }

    @Test
    void dijkstraScopedQueryGetsTheEraMismatch() throws Exception {
        // node 11.0.1 (ouroboros-consensus 3.0.1.0) has Dijkstra in CardanoEras, enabled on N2C V17-V23: on a Conway
        // ledger a Dijkstra-scoped QueryIfCurrent is answered with EraMismatch, and the connection stays open
        StubProvider provider = StubProvider.serving(StubSnapshot::new);
        SocketChannel connection = rawHandshake(start(provider));
        sendSegment(connection, 7, "8108");
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8101");

        sendSegment(connection, 7, "8203" + "8200820082078100"); // QueryIfCurrent Dijkstra GetLedgerTip
        String dijkstra = "8207" + "68" + HexUtil.encodeHexString("Dijkstra".getBytes());
        String conway = "8206" + "66" + HexUtil.encodeHexString("Conway".getBytes());
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8204" + "82" + dijkstra + conway);

        sendSegment(connection, 7, "8203" + "820082028101"); // GetCurrentEra: still served
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("820406");
    }

    @Test
    void dijkstraParametersMatchNode113OverV23AndV24() throws Exception {
        checkDijkstraParams("pparams.hex", N2CVersionTableConstant.PROTOCOL_V23, false);
        checkDijkstraParams("pparams-leverage.hex", N2CVersionTableConstant.PROTOCOL_V24, true);
    }

    private void checkDijkstraParams(String fixture, long version, boolean leverage) throws Exception {
        String expected = dijkstraFixture(fixture);
        String genesis = dijkstraFixture(version == N2CVersionTableConstant.PROTOCOL_V23
                ? "genesis23.hex" : "genesis24.hex");
        var data = new N2CVersionData(MAGIC, false);
        var query = new CurrentProtocolParamsQuery(Era.Dijkstra);
        var params = query.deserializeResult(new AcceptVersion(version, data),
                CborSerializationUtil.deserialize(HexUtil.decodeHexString(expected))).getProtocolParams();
        assertThat(params.getProtocolMajorVer()).isEqualTo(12);
        assertThat(params.getMinPoolMargin()).isEqualTo(UnitInterval.fromString("3/200"));
        assertThat(params.getLeiosCommitteeSize()).isEqualTo(900);
        assertThat(params.getMaxEndorserBlockExSteps()).isEqualTo("200000000000");
        assertThat(params.getRefInputsCostPerDatumByte()).isZero();
        if (leverage) {
            assertThat(params.getMaxPledgeLeverage()).contains(NonNegativeInterval.fromString("25/1"));
            assertThat(params.getPerasBootstrapRound()).isEmpty();
        } else {
            assertThat(params.getMaxPledgeLeverage()).isEmpty();
            assertThat(params.getPerasBootstrapRound()).contains(0L);
        }

        Path socket = start(StubProvider.serving(() -> new StubSnapshot() {
            @Override public Era currentEra() { return Era.Dijkstra; }
            @Override public ProtocolParamUpdate currentPParams() { return params; }
            @Override public byte[] genesisConfig(long negotiated) {
                return negotiated == version ? HexUtil.decodeHexString(genesis.substring(6)) : null;
            }
        }));
        SocketChannel connection = rawHandshake(socket, new VersionTable(Map.of(version, data)));
        sendSegment(connection, 7, "8108");
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8101");
        sendSegment(connection, 7, "8203820082008207810b");
        byte[] reply = readSegment(connection);
        assertThat(HexUtil.encodeHexString(reply)).isEqualTo(genesis);
        var config = new GenesisConfigQuery(Era.Dijkstra).deserializeResult(
                new AcceptVersion(version, data), CborSerializationUtil.deserialize(reply));
        assertThat(config.getSystemStartPicoSecondsOfDay()).isEqualTo(29_367_000_000_000_000L);
        sendSegment(connection, 7, "82038200820082078103");
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo(expected);
        sendSegment(connection, 7, "8203820082028101");
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("820407");
    }

    private static String dijkstraFixture(String fixture) throws IOException {
        String path = "/n2c/golden/node-11.3.0-dijkstra/" + fixture;
        try (var in = LocalStateQueryServerAgentTest.class.getResourceAsStream(path)) {
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim();
        }
    }

    @Test
    void immutableTipAcquireAndReAcquire() throws Exception {
        StubProvider provider = StubProvider.serving(StubSnapshot::new);
        SocketChannel connection = rawHandshake(start(provider));

        sendSegment(connection, 7, "810a"); // MsgAcquire ImmutableTip
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8101");
        sendSegment(connection, 7, "810b"); // MsgReAcquire ImmutableTip
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8101");

        assertThat(provider.targets).containsExactly(new AcquireTarget.ImmutableTip(), new AcquireTarget.ImmutableTip());
        await(() -> provider.handedOut.get(0).closed, "the first snapshot to be closed on re-acquire");
        assertThat(provider.handedOut.get(1).closed).isFalse();
    }

    @Test
    void failedReAcquireDropsTheOldSnapshotAndReturnsToIdle() throws Exception {
        StubProvider provider = StubProvider.serving(StubSnapshot::new);
        SocketChannel connection = rawHandshake(start(provider));
        sendSegment(connection, 7, "8108");
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8101");

        java.util.function.Function<AcquireTarget, LocalStateProvider.AcquireResult> serving = provider.answer;
        provider.answer = target ->
                new LocalStateProvider.AcquireResult.Failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_NOT_ON_CHAIN);
        sendSegment(connection, 7, "8206" + "821a05397fb1" + "5820" + "ab".repeat(32)); // MsgReAcquire a point
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("820201");
        await(() -> provider.handedOut.get(0).closed, "the old snapshot to be closed");

        // Idle again: an acquire is served
        provider.answer = serving;
        sendSegment(connection, 7, "8108");
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8101");
        assertThat(provider.targets).hasSize(3);
    }

    @Test
    void msgDoneEndsTheProtocol() throws Exception {
        StubProvider provider = StubProvider.serving(StubSnapshot::new);
        SocketChannel connection = rawHandshake(start(provider));
        sendSegment(connection, 7, "8108");
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8101");
        sendSegment(connection, 7, "8105" + "8107"); // MsgRelease, MsgDone
        await(() -> provider.handedOut.get(0).closed, "the released snapshot to be closed");

        // Done: the protocol is over and nothing will answer it again, so a further message closes the connection
        // (as for every finished N2C agent) instead of leaving the client waiting
        sendSegment(connection, 7, "8108");
        assertThat(connection.read(ByteBuffer.allocate(1))).as("the server must close the connection").isEqualTo(-1);
        assertThat(provider.targets).hasSize(1);
    }


    // ---- raw socket helpers ----

    private SocketChannel rawHandshake(Path socket) throws IOException {
        return rawHandshake(socket, N2CVersionTableConstant.v17ToV23(MAGIC));
    }

    private SocketChannel rawHandshake(Path socket, VersionTable table) throws IOException {
        SocketChannel channel = SocketChannel.open(UnixDomainSocketAddress.of(socket));
        raw.add(channel);
        sendSegment(channel, 0, HexUtil.encodeHexString(
                new ProposedVersions(table).serialize()));
        byte[] reply = readSegment(channel);
        assertThat(reply[1]).as("MsgAcceptVersion").isEqualTo((byte) 1);
        return channel;
    }

    private static void sendSegment(SocketChannel channel, int protocol, String payloadHex) throws IOException {
        byte[] payload = HexUtil.decodeHexString(payloadHex);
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
}
