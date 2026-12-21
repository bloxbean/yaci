package com.bloxbean.cardano.yaci.core.protocol.localtx;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.util.Waits;
import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.n2c.golden.N2cTranscript;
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
import com.bloxbean.cardano.yaci.core.protocol.localtx.messages.MsgSubmitTx;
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
import java.time.Duration;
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

    private static final String TRANSCRIPT = "/n2c/golden/node-11.0.1-preview/transcript.jsonl";
    private static final int SUBMIT_CONN = 14;
    /** RejectTx [2, ApplyTxErr]; ApplyTxErr = [[eraIndex, eraError]] with eraIndex 6 (Conway): what precedes the era error. */
    private static final byte[] REJECT_HEADER = HexUtil.decodeHexString("8202818206");

    /** What cardano-node 11.0.1 recorded for Ogmios's submitTransaction: the SubmitTx and its RejectTx. */
    private static N2cTranscript.Exchange recordedSubmit() {
        List<N2cTranscript.Exchange> exchanges = N2cTranscript.load(TRANSCRIPT).exchanges(SUBMIT_CONN, PROTO);
        assertThat(exchanges).as("conn 14, protocol 6").hasSize(1);
        return exchanges.get(0);
    }

    /** The era error inside the recorded RejectTx: everything after the HFC envelope header. */
    private static byte[] recordedEraError(byte[] recordedReject) {
        assertThat(Arrays.copyOfRange(recordedReject, 0, REJECT_HEADER.length))
                .as("the recorded RejectTx starts with the HFC ApplyTxErr envelope").isEqualTo(REJECT_HEADER);
        return Arrays.copyOfRange(recordedReject, REJECT_HEADER.length, recordedReject.length);
    }

    @Test
    void decodesOgmiosSubmit() throws Exception {
        N2cTranscript.Exchange recorded = recordedSubmit();
        // Ogmios's SubmitTx: [0, [6, tag24(bstr tx)]]; the tx is what the node's own decoder read out of the tag
        Array msg = (Array) CborSerializationUtil.deserializeOne(recorded.request());
        Array tagged = (Array) msg.getDataItems().get(1);
        int recordedEra = ((UnsignedInteger) tagged.getDataItems().get(0)).getValue().intValue();
        byte[] recordedTx = ((co.nstant.in.cbor.model.ByteString) tagged.getDataItems().get(1)).getBytes();
        assertThat(recordedEra).isEqualTo(6);
        assertThat(recordedTx.length).isGreaterThan(255);
        assertThat(Arrays.copyOfRange(recorded.request(), recorded.request().length - recordedTx.length,
                recorded.request().length)).as("the tx is the tail of the recorded SubmitTx").isEqualTo(recordedTx);

        StubProvider provider = new StubProvider();
        SocketChannel connection = rawHandshake(start(provider));
        sendSegment(connection, PROTO, recorded.request());
        readFrame(connection);

        assertThat(provider.eras).containsExactly(recordedEra);
        assertThat(provider.txs).hasSize(1);
        assertThat(provider.txs.get(0)).isEqualTo(recordedTx);
    }

    @Test
    void rejectBytesMatchNode() throws Exception {
        N2cTranscript.Exchange recorded = recordedSubmit();
        byte[] recordedReject = recorded.response();
        StubProvider provider = new StubProvider();
        provider.answer = new SubmitResult.Rejected(6, recordedEraError(recordedReject));
        SocketChannel connection = rawHandshake(start(provider));

        sendSegment(connection, PROTO, recorded.request());
        Frame reply = readFrame(connection);

        assertThat(reply.protocol()).as("server-to-client protocol 6").isEqualTo(0x8000 | PROTO);
        assertThat(HexUtil.encodeHexString(reply.payload())).isEqualTo(HexUtil.encodeHexString(recordedReject));
    }

    /** The whole recorded connection 14, replayed from Ogmios's side against a LocalNodeServer. */
    @Test
    void replaysRecordedSubmitConnection() throws Exception {
        N2cTranscript transcript = N2cTranscript.load(TRANSCRIPT);
        assertThat(transcript.protocols(SUBMIT_CONN)).containsExactly(0, PROTO);
        N2cTranscript.Exchange handshake = transcript.exchanges(SUBMIT_CONN, 0).get(0);
        N2cTranscript.Exchange submit = recordedSubmit();

        StubProvider provider = new StubProvider();
        provider.answer = new SubmitResult.Rejected(6, recordedEraError(submit.response()));
        Path socket = start(provider);
        SocketChannel connection = SocketChannel.open(UnixDomainSocketAddress.of(socket));
        raw.add(connection);

        sendSegment(connection, 0, handshake.request());
        Frame accepted = readFrame(connection);
        assertThat(accepted.protocol()).isEqualTo(0x8000);
        assertThat(HexUtil.encodeHexString(accepted.payload())).as("the handshake reply")
                .isEqualTo(HexUtil.encodeHexString(handshake.response()));

        sendSegment(connection, PROTO, submit.request());
        Frame rejected = readFrame(connection);
        assertThat(rejected.protocol()).isEqualTo(0x8000 | PROTO);
        assertThat(HexUtil.encodeHexString(rejected.payload())).as("the RejectTx")
                .isEqualTo(HexUtil.encodeHexString(submit.response()));
    }

    /**
     * The shape of what cardano-node 11.0.1 sent for an already-spent tx: the era error is itself CBOR the server
     * must carry untouched, here [[7, "All inputs are spent..."]], a Conway failure list holding a mempool-level
     * failure (constructor 7, text), not a structured ledger-rule error such as BadInputsUTxO.
     */
    @Test
    void recordedRejectIsAnOpaqueEraError() {
        byte[] eraError = recordedEraError(recordedSubmit().response());
        Array failures = (Array) CborSerializationUtil.deserializeOne(eraError);
        Array failure = (Array) failures.getDataItems().get(0);
        assertThat(((UnsignedInteger) failure.getDataItems().get(0)).getValue().intValue()).isEqualTo(7);
        assertThat(failure.getDataItems().get(1).toString()).startsWith("All inputs are spent.");
    }

    @Test
    void rejectedRejectsNegativeEraIndex() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new SubmitResult.Rejected(-1, new byte[]{(byte) 0x80}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void msgSubmitTxRejectsConflictingEraIndex() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new MsgSubmitTx(TxBodyType.CONWAY, new byte[]{1}, 5))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new MsgSubmitTx(null, new byte[]{1}, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new MsgSubmitTx(TxBodyType.CONWAY, new byte[]{1}, 6).getEraIndex()).isEqualTo(6);
        assertThat(new MsgSubmitTx(null, new byte[]{1}, 2).getEraIndex()).isEqualTo(2);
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
            } catch (InterruptedException _) {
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
        // the late provider answer must go nowhere, and the second submit never reaches it
        assertThat(Waits.within(Duration.ofMillis(200), () -> calls.get() > 1)).as("a second provider call").isFalse();
        assertThat(calls.get()).isEqualTo(1);
        assertThat(connection.read(ByteBuffer.allocate(1))).as("still closed, nothing written late").isEqualTo(-1);
    }

    @Test
    void acceptReplyIsProtocolSixResponse() throws Exception {
        SocketChannel connection = rawHandshake(start(new StubProvider()));

        sendSegment(connection, PROTO, submitTx(6, oddTx()));
        Frame reply = readFrame(connection);

        assertThat(reply.protocol()).isEqualTo(0x8006);
        assertThat(HexUtil.encodeHexString(reply.payload())).isEqualTo("8101");
    }

    @Test
    void nullProviderResultClosesConnection() throws Exception {
        SocketChannel connection = rawHandshake(start((eraIndex, tx) -> null));

        sendSegment(connection, PROTO, submitTx(6, oddTx()));

        assertThat(connection.read(ByteBuffer.allocate(1))).as("the server must close the connection").isEqualTo(-1);
    }

    @Test
    void undecodableSubmitClosesConnection() throws Exception {
        StubProvider provider = new StubProvider();
        SocketChannel connection = rawHandshake(start(provider));

        sendSegment(connection, PROTO, HexUtil.decodeHexString("82008206" + "42aabb")); // bstr without tag 24

        assertThat(connection.read(ByteBuffer.allocate(1))).as("the server must close the connection").isEqualTo(-1);
        assertThat(provider.txs).isEmpty();
    }

    @Test
    void doneEndsTheProtocolWithoutSubmitting() throws Exception {
        StubProvider provider = new StubProvider();
        SocketChannel connection = rawHandshake(start(provider));

        sendSegment(connection, PROTO, HexUtil.decodeHexString("8103")); // MsgDone
        sendSegment(connection, PROTO, submitTx(6, oddTx())); // nothing may be submitted after it

        assertThat(Waits.within(Duration.ofMillis(300), () -> !provider.txs.isEmpty())).as("a late submit").isFalse();
        assertThat(provider.txs).isEmpty();
        connection.configureBlocking(false);
        assertThat(connection.read(ByteBuffer.allocate(1))).as("no reply to Done or to the late SubmitTx")
                .isLessThanOrEqualTo(0);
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

    private record Frame(int protocol, byte[] payload) {
    }

    private static Frame readFrame(SocketChannel channel) throws IOException {
        ByteBuffer header = readFully(channel, 8);
        header.getInt();
        int protocol = header.getShort() & 0xFFFF;
        int length = header.getShort() & 0xFFFF;
        byte[] payload = new byte[length];
        readFully(channel, length).get(payload);
        return new Frame(protocol, payload);
    }

    private static byte[] readSegment(SocketChannel channel) throws IOException {
        return readFrame(channel).payload();
    }
}
