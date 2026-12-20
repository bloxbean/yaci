package com.bloxbean.cardano.yaci.core.protocol.localtxmonitor;

import com.bloxbean.cardano.yaci.core.network.server.LocalNodeServer;
import com.bloxbean.cardano.yaci.core.network.server.N2CProviders;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ProposedVersions;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgReplyGetSizes;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgReplyHasTx;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.messages.MsgReplyNextTx;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.serializers.LocalTxMonitorSerializers;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.LocalTxMonitorProvider;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.MempoolSnapshot;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.MempoolSnapshot.MempoolTx;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Raw sockets against a {@link LocalNodeServer} with a stub mempool provider. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LocalTxMonitorServerAgentTest {
    private static final long MAGIC = 2;
    private static final int PROTO = 9;
    private static final String PROVIDER_THREAD = "ltm-provider-";

    @TempDir
    Path dir;

    private final AtomicInteger threads = new AtomicInteger();
    private final ExecutorService executor = Executors.newCachedThreadPool(
            r -> new Thread(r, PROVIDER_THREAD + threads.incrementAndGet()));
    private final List<LocalNodeServer> servers = new ArrayList<>();
    private final List<SocketChannel> raw = new ArrayList<>();

    @AfterEach
    void cleanUp() throws IOException {
        for (SocketChannel c : raw) c.close();
        servers.forEach(LocalNodeServer::shutdown);
        executor.shutdownNow();
    }

    /** Serves {@code snapshot}; {@code changedAfter} hands out {@code change} and records what it was asked. */
    private static class StubProvider implements LocalTxMonitorProvider {
        volatile MempoolSnapshot snapshot;
        final List<Long> changedAfterCalls = new CopyOnWriteArrayList<>();
        final AtomicReference<String> changedAfterThread = new AtomicReference<>();
        final CompletableFuture<MempoolSnapshot> change = new CompletableFuture<>();

        StubProvider(MempoolSnapshot snapshot) {
            this.snapshot = snapshot;
        }

        @Override
        public MempoolSnapshot current() {
            return snapshot;
        }

        @Override
        public CompletableFuture<MempoolSnapshot> changedAfter(long version) {
            changedAfterCalls.add(version);
            changedAfterThread.set(Thread.currentThread().getName());
            return change;
        }
    }

    private Path start(LocalTxMonitorProvider provider) {
        Path socket = dir.resolve("n2c-" + servers.size() + ".sock");
        LocalNodeServer server = new LocalNodeServer(socket, MAGIC,
                new N2CProviders(null, null, null, provider, executor));
        servers.add(server);
        server.start();
        return socket;
    }

    /** Not valid transaction CBOR, on purpose: any decode and re-encode on the way through would change it. */
    private static byte[] oddTx(int seed) {
        byte[] tx = new byte[300];
        for (int i = 0; i < tx.length; i++) tx[i] = (byte) (i * 7 + seed);
        tx[0] = (byte) 0x9f; // indefinite-length array
        tx[tx.length - 1] = (byte) 0xff;
        return tx;
    }

    private static byte[] id(int b) {
        byte[] id = new byte[32];
        java.util.Arrays.fill(id, (byte) b);
        return id;
    }

    private static MempoolSnapshot snapshot(long slot, long version, MempoolTx... txs) {
        return new MempoolSnapshot(slot, version, List.of(txs), 16_777_216L, 1_000L);
    }

    private static byte[] cbor(String hex) {
        return HexUtil.decodeHexString(hex);
    }

    /** {@code [6, [era, tag24(bstr tx)]]}, built by hand with a two-byte length. */
    private static byte[] replyNextTx(int era, byte[] tx) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x82); // array(2)
        out.write(0x06); // ReplyNextTx
        out.write(0x82); // array(2): era index, tagged tx
        out.write(era);
        out.write(0xd8);
        out.write(0x18); // tag 24
        out.write(0x59); // bstr, two-byte length
        out.write(tx.length >> 8);
        out.write(tx.length & 0xFF);
        out.writeBytes(tx);
        return out.toByteArray();
    }

    /** {@code [7, [era, bstr(32)]]}: the hard-fork-combinator transaction id, as a node client sends it. */
    private static byte[] hasTxInEra(int era, byte[] txId) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(cbor("8207" + "82" + String.format("%02x", era) + "5820"));
        out.writeBytes(txId);
        return out.toByteArray();
    }

    private static final byte[] ACQUIRE = cbor("8101");
    private static final byte[] NEXT_TX = cbor("8105");
    private static final byte[] GET_SIZES = cbor("8109");

    @Test
    void acquireNextTxUntilEmpty() throws Exception {
        byte[] tx1 = oddTx(3);
        byte[] tx2 = oddTx(5);
        StubProvider provider = new StubProvider(snapshot(1234, 7, new MempoolTx(6, id(1), tx1), new MempoolTx(5, id(2), tx2)));
        SocketChannel connection = rawHandshake(start(provider));

        sendSegment(connection, PROTO, ACQUIRE);
        assertThat(readSegment(connection)).isEqualTo(cbor("8202" + "1904d2"));

        sendSegment(connection, PROTO, NEXT_TX);
        assertThat(readSegment(connection)).isEqualTo(replyNextTx(6, tx1));
        sendSegment(connection, PROTO, NEXT_TX);
        assertThat(readSegment(connection)).isEqualTo(replyNextTx(5, tx2));
        sendSegment(connection, PROTO, NEXT_TX);
        assertThat(readSegment(connection)).isEqualTo(cbor("8106"));
    }

    @Test
    void hasTxIgnoresEra() throws Exception {
        StubProvider provider = new StubProvider(snapshot(10, 1, new MempoolTx(6, id(0xab), oddTx(1))));
        SocketChannel connection = rawHandshake(start(provider));
        sendSegment(connection, PROTO, ACQUIRE);
        readSegment(connection);

        for (int era : new int[]{6, 5, 4, 3}) {
            sendSegment(connection, PROTO, hasTxInEra(era, id(0xab)));
            assertThat(readSegment(connection)).as("era " + era).isEqualTo(cbor("8208f5"));
        }
        sendSegment(connection, PROTO, hasTxInEra(6, id(0xcd)));
        assertThat(readSegment(connection)).as("absent id").isEqualTo(cbor("8208f4"));

        // the bare form Yaci's own client sends, [7, bstr(32)]
        ByteArrayOutputStream bare = new ByteArrayOutputStream();
        bare.writeBytes(cbor("82075820"));
        bare.writeBytes(id(0xab));
        sendSegment(connection, PROTO, bare.toByteArray());
        assertThat(readSegment(connection)).as("bare id").isEqualTo(cbor("8208f5"));
    }

    @Test
    void getSizesReportsCapacitySizeCount() throws Exception {
        StubProvider provider = new StubProvider(new MempoolSnapshot(10, 1,
                List.of(new MempoolTx(6, id(1), oddTx(1)), new MempoolTx(6, id(2), oddTx(2)), new MempoolTx(6, id(3), oddTx(3))),
                16_777_216L, 70_000L));
        SocketChannel connection = rawHandshake(start(provider));
        sendSegment(connection, PROTO, ACQUIRE);
        readSegment(connection);

        sendSegment(connection, PROTO, GET_SIZES);
        // [10, [16777216, 70000, 3]]
        assertThat(readSegment(connection)).isEqualTo(cbor("820a83" + "1a01000000" + "1a00011170" + "03"));
    }

    @Test
    void awaitAcquireParksUntilChange() throws Exception {
        StubProvider provider = new StubProvider(snapshot(100, 1, new MempoolTx(6, id(1), oddTx(1))));
        Path socket = start(provider);
        SocketChannel waiting = rawHandshake(socket);
        sendSegment(waiting, PROTO, ACQUIRE);
        assertThat(readSegment(waiting)).isEqualTo(cbor("8202" + "1864"));

        sendSegment(waiting, PROTO, ACQUIRE); // acquired already: this is AwaitAcquire
        awaitCalled(provider);
        assertThat(provider.changedAfterCalls).containsExactly(1L);
        assertThat(provider.changedAfterThread.get()).as("not an event loop thread").startsWith(PROVIDER_THREAD);
        assertNothingPending(waiting);

        // the event loop is not blocked meanwhile: another connection is answered
        SocketChannel other = rawHandshake(socket);
        sendSegment(other, PROTO, ACQUIRE);
        readSegment(other);
        sendSegment(other, PROTO, GET_SIZES);
        assertThat(readSegment(other)).isEqualTo(cbor("820a83" + "1a01000000" + "1903e8" + "01"));
        assertNothingPending(waiting);

        byte[] newTx = oddTx(9);
        provider.change.complete(snapshot(200, 2, new MempoolTx(6, id(9), newTx), new MempoolTx(6, id(8), oddTx(8))));
        assertThat(readSegment(waiting)).isEqualTo(cbor("8202" + "18c8"));

        // and the new snapshot is the one walked now
        sendSegment(waiting, PROTO, NEXT_TX);
        assertThat(readSegment(waiting)).isEqualTo(replyNextTx(6, newTx));
    }

    @Test
    void wireShapesMatchSpec() throws Exception {
        // TODO(golden T8b): compare against the transcript's proto 9 exchange
        StubProvider provider = new StubProvider(new MempoolSnapshot(1234, 1, List.of(), 16_777_216L, 0));
        SocketChannel connection = rawHandshake(start(provider));

        sendSegment(connection, PROTO, ACQUIRE);
        byte[] acquired = readSegment(connection);
        assertThat(acquired).as("Acquired [2, slot]").isEqualTo(cbor("8202" + "1904d2"));

        sendSegment(connection, PROTO, NEXT_TX);
        byte[] emptyNext = readSegment(connection);
        assertThat(emptyNext).as("ReplyNextTx, empty [6]").isEqualTo(cbor("8106"));

        sendSegment(connection, PROTO, hasTxInEra(6, id(1)));
        byte[] hasTx = readSegment(connection);
        assertThat(hasTx).as("ReplyHasTx false [8, false]").isEqualTo(cbor("8208f4"));

        sendSegment(connection, PROTO, GET_SIZES);
        byte[] sizes = readSegment(connection);
        assertThat(sizes).as("ReplyGetSizes [10, [cap, 0, 0]]").isEqualTo(cbor("820a83" + "1a01000000" + "00" + "00"));

        // Yaci's client serializers read the same shapes back
        MsgReplyNextTx next = LocalTxMonitorSerializers.MsgReplyNextTxSerializer.INSTANCE.deserialize(emptyNext);
        assertThat(next.getTransaction()).isNull();
        assertThat(LocalTxMonitorSerializers.MsgReplyHasTxSerializer.INSTANCE.deserialize(hasTx)).isInstanceOf(MsgReplyHasTx.class);
        MsgReplyGetSizes decoded = LocalTxMonitorSerializers.MsgReplyGetSizesSerializer.INSTANCE.deserialize(sizes);
        assertThat(decoded.getCapacityInBytes()).isEqualTo(16_777_216);
        assertThat(decoded.getNumberOfTxs()).isZero();
    }

    @Test
    void replyNextTxRoundTripsThroughYaciClientDecoder() throws Exception {
        byte[] tx = oddTx(4);
        StubProvider provider = new StubProvider(snapshot(10, 1, new MempoolTx(5, id(1), tx)));
        SocketChannel connection = rawHandshake(start(provider));
        sendSegment(connection, PROTO, ACQUIRE);
        readSegment(connection);
        sendSegment(connection, PROTO, NEXT_TX);

        MsgReplyNextTx decoded = LocalTxMonitorSerializers.MsgReplyNextTxSerializer.INSTANCE.deserialize(readSegment(connection));
        assertThat(decoded.getEra()).isEqualTo(5);
        assertThat(decoded.getTransaction()).isEqualTo(tx);
    }

    @Test
    void protocolViolationClosesConnection() throws Exception {
        StubProvider provider = new StubProvider(snapshot(10, 1));
        SocketChannel connection = rawHandshake(start(provider));

        sendSegment(connection, PROTO, NEXT_TX); // nothing acquired yet

        assertThat(connection.read(ByteBuffer.allocate(1))).as("the server must close the connection").isEqualTo(-1);
    }

    @Test
    void messageWhileParkedClosesConnection() throws Exception {
        StubProvider provider = new StubProvider(snapshot(10, 1));
        SocketChannel connection = rawHandshake(start(provider));
        sendSegment(connection, PROTO, ACQUIRE);
        readSegment(connection);
        sendSegment(connection, PROTO, ACQUIRE);
        awaitCalled(provider);

        sendSegment(connection, PROTO, GET_SIZES); // the server has agency while it waits

        assertThat(connection.read(ByteBuffer.allocate(1))).as("the server must close the connection").isEqualTo(-1);
    }

    @Test
    void connectionDroppedWhileParkedIsNotWrittenTo() throws Exception {
        StubProvider provider = new StubProvider(snapshot(10, 1));
        Path socket = start(provider);
        SocketChannel parked = rawHandshake(socket);
        sendSegment(parked, PROTO, ACQUIRE);
        readSegment(parked);
        sendSegment(parked, PROTO, ACQUIRE);
        awaitCalled(provider);

        parked.close();
        Thread.sleep(200); // let the server see the disconnect
        provider.change.complete(snapshot(20, 2)); // must go nowhere, and must not throw into the provider

        // the server is unharmed
        SocketChannel other = rawHandshake(socket);
        sendSegment(other, PROTO, ACQUIRE);
        assertThat(readSegment(other)).isEqualTo(cbor("8202" + "0a"));
    }

    // ---- helpers ----

    private static void awaitCalled(StubProvider provider) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (provider.changedAfterCalls.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(provider.changedAfterCalls).as("changedAfter was called").isNotEmpty();
    }

    /** Nothing has been written to {@code channel} (waits a moment first, so a wrong reply has time to arrive). */
    private static void assertNothingPending(SocketChannel channel) throws Exception {
        Thread.sleep(150);
        channel.configureBlocking(false);
        try {
            assertThat(channel.read(ByteBuffer.allocate(1))).as("no reply while parked").isZero();
        } finally {
            channel.configureBlocking(true);
        }
    }

    private SocketChannel rawHandshake(Path socket) throws IOException {
        SocketChannel channel = SocketChannel.open(UnixDomainSocketAddress.of(socket));
        raw.add(channel);
        sendSegment(channel, 0, new ProposedVersions(N2CVersionTableConstant.v17ToV23(MAGIC)).serialize());
        byte[] reply = readSegment(channel);
        assertThat(reply[1]).as("MsgAcceptVersion").isEqualTo((byte) 1);
        return channel;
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

    private static byte[] readSegment(SocketChannel channel) throws IOException {
        ByteBuffer header = readFully(channel, 8);
        header.getInt();
        header.getShort();
        int length = header.getShort() & 0xFFFF;
        byte[] payload = new byte[length];
        readFully(channel, length).get(payload);
        return payload;
    }
}
