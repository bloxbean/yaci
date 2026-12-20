package com.bloxbean.cardano.yaci.core.protocol.localtx;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.network.UnixSocketNodeClient;
import com.bloxbean.cardano.yaci.core.network.server.LocalNodeServer;
import com.bloxbean.cardano.yaci.core.network.server.N2CProviders;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ProposedVersions;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgAcceptTx;
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgRejectTx;
import com.bloxbean.cardano.yaci.core.protocol.localtx.model.TxSubmissionRequest;
import com.bloxbean.cardano.yaci.core.protocol.localtx.serializers.LocalTxSubmissionSerializers;
import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider;
import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider.SubmitResult;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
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
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/** Raw sockets and Yaci's {@link LocalTxSubmissionAgent} client against a {@link LocalNodeServer} with a stub provider. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LocalTxSubmissionServerAgentTest {
    private static final long MAGIC = 2;
    private static final int PROTO = 6;
    private static final String PROVIDER_THREAD = "ltx-provider-";

    @TempDir
    Path dir;

    private final AtomicInteger threads = new AtomicInteger();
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

    /** Records every call; answers with {@code answer}. */
    private static class StubProvider implements LocalTxSubmissionProvider {
        final List<Integer> eras = new CopyOnWriteArrayList<>();
        final List<byte[]> txs = new CopyOnWriteArrayList<>();
        volatile SubmitResult answer = new SubmitResult.Accepted();

        @Override
        public SubmitResult submit(int eraIndex, byte[] txCbor) {
            eras.add(eraIndex);
            txs.add(txCbor);
            return answer;
        }
    }

    private Path start(LocalTxSubmissionProvider provider) {
        Path socket = dir.resolve("n2c-" + servers.size() + ".sock");
        LocalNodeServer server = new LocalNodeServer(socket, MAGIC,
                new N2CProviders(null, null, provider, null, executor));
        servers.add(server);
        server.start();
        return socket;
    }

    /**
     * Not valid transaction CBOR, on purpose: an indefinite-length array, so any decode and re-encode on the way
     * through the server would change the bytes. Long enough for a two-byte byte-string length.
     */
    private static byte[] oddTx() {
        byte[] tx = new byte[300];
        for (int i = 0; i < tx.length; i++) tx[i] = (byte) (i * 7 + 3);
        tx[0] = (byte) 0x9f;
        tx[tx.length - 1] = (byte) 0xff;
        return tx;
    }

    /**
     * The HFC envelope a cardano-node client sends, as Ogmios does: {@code [0, [eraIndex, tag24(bstr txCbor)]]}.
     * Built by hand, with a two-byte length, not through Yaci's client serializer.
     */
    private static byte[] submitTx(int eraIndex, byte[] tx) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x82); // array(2)
        out.write(0x00); // MsgSubmitTx
        out.write(0x82); // array(2): era index, tagged tx
        out.write(eraIndex); // eraIndex < 24
        out.write(0xd8);
        out.write(0x18); // tag 24
        out.write(0x59); // bstr, two-byte length
        out.write(tx.length >> 8);
        out.write(tx.length & 0xFF);
        out.writeBytes(tx);
        return out.toByteArray();
    }

    @Test
    void decodesOgmiosSubmit() throws Exception {
        // TODO(golden T7b): compare against the transcript's proto 6 exchange
        StubProvider provider = new StubProvider();
        SocketChannel connection = rawHandshake(start(provider));
        byte[] tx = oddTx();

        sendSegment(connection, PROTO, submitTx(6, tx));
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8101");

        assertThat(provider.eras).containsExactly(6);
        assertThat(provider.txs).hasSize(1);
        assertThat(provider.txs.get(0)).isEqualTo(tx);
    }

    @Test
    void rejectEnvelopeRoundTrip() throws Exception {
        // TODO(golden T7b): compare against the transcript's proto 6 exchange
        // [_ [1, {_ 0: h'aa'}]]: an indefinite-length era error that a re-encode would not reproduce
        byte[] eraError = HexUtil.decodeHexString("9f8201bf0041aaffff");
        StubProvider provider = new StubProvider();
        provider.answer = new SubmitResult.Rejected(6, eraError);
        SocketChannel connection = rawHandshake(start(provider));

        sendSegment(connection, PROTO, submitTx(6, oddTx()));
        byte[] reply = readSegment(connection);

        // RejectTx [2, ApplyTxErr]; ApplyTxErr = [[eraIndex, eraError]], with the era error spliced in unchanged
        byte[] header = HexUtil.decodeHexString("82028182" + "06");
        assertThat(reply).hasSize(header.length + eraError.length);
        assertThat(Arrays.copyOfRange(reply, 0, header.length)).isEqualTo(header);
        assertThat(Arrays.copyOfRange(reply, header.length, reply.length)).isEqualTo(eraError);

        // and Yaci's client decoder reads it back to the same era index and era error
        MsgRejectTx decoded = LocalTxSubmissionSerializers.MsgRejectTxSerializer.INSTANCE.deserialize(reply);
        Array msg = (Array) CborSerializationUtil.deserializeOne(HexUtil.decodeHexString(decoded.getReasonCbor()));
        assertThat(((UnsignedInteger) msg.getDataItems().get(0)).getValue().intValue()).isEqualTo(2);
        Array applyTxErr = (Array) msg.getDataItems().get(1);
        assertThat(applyTxErr.getDataItems()).hasSize(1);
        Array era = (Array) applyTxErr.getDataItems().get(0);
        assertThat(((UnsignedInteger) era.getDataItems().get(0)).getValue().intValue()).isEqualTo(6);
        DataItem decodedEraError = era.getDataItems().get(1);
        assertThat(decodedEraError).isEqualTo(CborSerializationUtil.deserializeOne(eraError));
    }

    @Test
    void acceptReplies() throws Exception {
        StubProvider provider = new StubProvider();
        Path socket = start(provider);

        LocalTxSubmissionAgent agent = new LocalTxSubmissionAgent();
        BlockingQueue<Object> events = new LinkedBlockingQueue<>();
        agent.addListener(new LocalTxSubmissionListener() {
            @Override
            public void txAccepted(TxSubmissionRequest request, MsgAcceptTx msgAcceptTx) {
                events.add(msgAcceptTx);
            }

            @Override
            public void txRejected(TxSubmissionRequest request, MsgRejectTx msgRejectTx) {
                events.add(msgRejectTx);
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
        client.start();
        assertThat(ok.await(10, TimeUnit.SECONDS)).as("handshake").isTrue();

        byte[] tx = oddTx();
        agent.submitTx(new TxSubmissionRequest(TxBodyType.CONWAY, tx, "00".repeat(32)));
        agent.sendNextMessage();

        Object event = events.poll(10, TimeUnit.SECONDS);
        assertThat(event).as("the client's answer").isInstanceOf(MsgAcceptTx.class);
        assertThat(provider.eras).containsExactly(6);
        assertThat(provider.txs.get(0)).isEqualTo(tx);
    }

    @Test
    void submitRunsOffEventLoop() throws Exception {
        AtomicReference<Thread> calledOn = new AtomicReference<>();
        AtomicReference<Object> eventExecutor = new AtomicReference<>("unset");
        LocalTxSubmissionProvider provider = (eraIndex, tx) -> {
            calledOn.set(Thread.currentThread());
            eventExecutor.set(io.netty.util.internal.ThreadExecutorMap.currentExecutor());
            return new SubmitResult.Accepted();
        };
        SocketChannel connection = rawHandshake(start(provider));

        sendSegment(connection, PROTO, submitTx(6, oddTx()));
        assertThat(HexUtil.encodeHexString(readSegment(connection))).isEqualTo("8101");

        assertThat(eventExecutor.get()).as("a Netty event loop must not run the provider").isNull();
        assertThat(calledOn.get().getName()).startsWith(PROVIDER_THREAD);
    }

    @Test
    void protocolViolationClosesConnection() throws Exception {
        CountDownLatch inProvider = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        LocalTxSubmissionProvider provider = (eraIndex, tx) -> {
            calls.incrementAndGet();
            inProvider.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new SubmitResult.Accepted();
        };
        SocketChannel connection = rawHandshake(start(provider));

        sendSegment(connection, PROTO, submitTx(6, oddTx()));
        assertThat(inProvider.await(10, TimeUnit.SECONDS)).isTrue();
        sendSegment(connection, PROTO, submitTx(6, oddTx())); // the server has agency: not allowed

        assertThat(connection.read(ByteBuffer.allocate(1))).as("the server must close the connection").isEqualTo(-1);
        release.countDown();
        Thread.sleep(200); // the late provider answer must go nowhere, and the second submit never reaches it
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void providerExceptionClosesConnection() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        LocalTxSubmissionProvider provider = (eraIndex, tx) -> {
            calls.incrementAndGet();
            throw new IllegalStateException("mempool exploded");
        };
        SocketChannel connection = rawHandshake(start(provider));

        sendSegment(connection, PROTO, submitTx(6, oddTx()));

        // closed with nothing written: the first read is end-of-stream, not an Accept or Reject segment
        assertThat(connection.read(ByteBuffer.allocate(1))).as("the server must close the connection").isEqualTo(-1);
        assertThat(calls.get()).isEqualTo(1);
    }

    // ---- raw socket helpers ----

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
