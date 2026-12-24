package com.bloxbean.cardano.yaci.core.protocol.chainsync.n2c;

import com.bloxbean.cardano.yaci.core.util.Waits;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.yaci.core.n2c.golden.GoldenProviders;
import com.bloxbean.cardano.yaci.core.n2c.golden.GoldenProviders.RecordedChain;
import com.bloxbean.cardano.yaci.core.n2c.golden.N2cTranscript;
import com.bloxbean.cardano.yaci.core.network.server.LocalNodeServer;
import com.bloxbean.cardano.yaci.core.network.server.N2CProviders;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.FindIntersect;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.IntersectFound;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Rollbackward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.IntersectFoundSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.RollbackwardSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.TipSerializer;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ProposedVersions;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.apache.log4j.AppenderSkeleton;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;
import org.apache.log4j.spi.LoggingEvent;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import static com.bloxbean.cardano.yaci.core.n2c.golden.GoldenProviders.rollForwardTip;
import static com.bloxbean.cardano.yaci.core.n2c.golden.GoldenProviders.storedForm;
import static org.assertj.core.api.Assertions.assertThat;

/** Raw sockets against a {@link LocalNodeServer} serving a stub {@link ChainState} over local chain sync. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LocalChainSyncServerAgentTest {
    private static final long MAGIC = 2;
    private static final int PROTO = 5;
    private static final byte[] REQUEST_NEXT = HexUtil.decodeHexString("8100");
    private static final byte[] AWAIT_REPLY = HexUtil.decodeHexString("8101");
    private static final N2cTranscript TRANSCRIPT = N2cTranscript.load("/n2c/golden/node-11.0.1-preview/transcript.jsonl");

    @TempDir
    Path dir;

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final List<LocalNodeServer> servers = new ArrayList<>();
    private final List<SocketChannel> raw = new ArrayList<>();

    @AfterEach
    void cleanUp() throws IOException {
        for (SocketChannel c : raw) c.close();
        servers.forEach(LocalNodeServer::shutdown);
        executor.shutdownNow();
    }

    private LocalNodeServer server(ChainState chain) {
        Path socket = dir.resolve("n2c-" + servers.size() + ".sock");
        LocalNodeServer server = new LocalNodeServer(socket, MAGIC, new N2CProviders(chain, null, null, null, executor));
        servers.add(server);
        server.start();
        return server;
    }

    private Path socketOf(LocalNodeServer server) {
        return dir.resolve("n2c-" + servers.indexOf(server) + ".sock");
    }

    @Test
    void rollForwardCopiesBlockBytes() throws Exception {
        StubChain chain = new StubChain(1, 3);
        SocketChannel connection = rawHandshake(socketOf(server(chain)));
        intersectAndRollBack(connection, chain.pointAt(1));

        sendSegment(connection, PROTO, REQUEST_NEXT);
        byte[] rollForward = readSegment(connection);

        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.write(0x83); // array(3)
        expected.write(0x02); // RollForward
        expected.write(0xd8);
        expected.write(0x18); // tag 24
        expected.write(0x47); // bstr(7)
        expected.writeBytes(chain.blockAt(2)); // non-canonical on purpose: any re-encode would change it
        expected.writeBytes(CborSerializationUtil.serialize(TipSerializer.INSTANCE.serializeDI(chain.tip())));
        assertThat(HexUtil.encodeHexString(rollForward)).isEqualTo(HexUtil.encodeHexString(expected.toByteArray()));
    }

    /**
     * cardano-node 11.0.1's answers on the driver's chain-sync connection (19): FindIntersect at origin, at a tip and
     * 10 blocks behind it, then RollBackward and two RollForwards. The chain state holds each block as block-fetch
     * stores it, so the server's bytes must equal the node's exactly.
     */
    @Test
    void rollForwardBytesMatchNode() throws Exception {
        List<N2cTranscript.Exchange> exchanges = TRANSCRIPT.exchanges(19, PROTO);
        assertThat(exchanges).hasSize(6);
        // The points FindIntersect offered, the tip every reply reports, and the two blocks rolled forward, stored
        // as block-fetch would have stored them
        RecordedChain chain = GoldenProviders.driverChain();

        SocketChannel connection = rawHandshake(socketOf(server(chain)));
        for (int i = 0; i < exchanges.size(); i++) {
            N2cTranscript.Exchange exchange = exchanges.get(i);
            sendSegment(connection, PROTO, exchange.request());
            assertThat(HexUtil.encodeHexString(readMessage(connection))).as("reply " + i)
                    .isEqualTo(HexUtil.encodeHexString(exchange.response()));
        }
    }

    /**
     * Ogmios's own follower (connection 1), parked at the tip: each RequestNext gets AwaitReply, and the block that
     * arrives next is the RollForward, as cardano-node 11.0.1 sent them.
     */
    @Test
    void awaitReplyThenRollForwardMatchNode() throws Exception {
        List<N2cTranscript.Message> first = TRANSCRIPT.messages(1, PROTO, false);
        byte[] firstRollForward = first.get(0).bytes(); // answers a request made before the recording began
        Tip firstTip = rollForwardTip(firstRollForward);
        RecordedChain chain = new RecordedChain();
        chain.put(firstTip.getPoint(), storedForm(firstRollForward), firstTip.getBlock());
        chain.setTip(firstTip);
        LocalNodeServer server = server(chain);
        SocketChannel connection = rawHandshake(socketOf(server));
        intersectAndRollBack(connection, firstTip.getPoint());

        List<N2cTranscript.Exchange> exchanges = TRANSCRIPT.exchanges(1, PROTO);
        assertThat(exchanges).hasSize(7);
        assertThat(exchanges.stream().filter(e -> e.responses().size() == 2)).as("waits ended by a block").hasSize(6);
        for (N2cTranscript.Exchange exchange : exchanges) {
            List<byte[]> replies = exchange.responses();
            sendSegment(connection, PROTO, exchange.request());
            assertThat(HexUtil.encodeHexString(readMessage(connection))).as("AwaitReply")
                    .isEqualTo(HexUtil.encodeHexString(replies.get(0)));
            assertNothingPending(connection);
            if (replies.size() == 1)
                continue; // the recording ended before the next block
            assertThat(replies).hasSize(2);

            Tip tip = rollForwardTip(replies.get(1));
            chain.put(tip.getPoint(), storedForm(replies.get(1)), tip.getBlock());
            chain.setTip(tip);
            server.notifyNewDataAvailable();
            assertThat(HexUtil.encodeHexString(readMessage(connection))).as("RollForward to block " + tip.getBlock())
                    .isEqualTo(HexUtil.encodeHexString(replies.get(1)));
        }
    }

    @Test
    void emptyChainOriginIntersectFound() throws Exception {
        StubChain chain = new StubChain(1, 0);
        SocketChannel connection = rawHandshake(socketOf(server(chain)));

        sendSegment(connection, PROTO, new FindIntersect(new Point[]{Point.ORIGIN}).serialize());
        assertThat(HexUtil.encodeHexString(readSegment(connection))).as("IntersectFound(origin, tip [[], 0])")
                .isEqualTo("8305" + "80" + "828000");

        sendSegment(connection, PROTO, REQUEST_NEXT);
        assertThat(HexUtil.encodeHexString(readSegment(connection))).as("RollBackward(origin, tip [[], 0])")
                .isEqualTo("8303" + "80" + "828000");
        sendSegment(connection, PROTO, REQUEST_NEXT);
        assertThat(readSegment(connection)).isEqualTo(AWAIT_REPLY);
    }

    @Test
    void rollForwardLargerThanOneSegment() throws Exception {
        StubChain chain = new StubChain(1, 1);
        byte[] big = new byte[70_000];
        big[0] = (byte) 0x9f; // indefinite-length array of 69,998 zeros, then break
        big[big.length - 1] = (byte) 0xff;
        chain.addBlock(2, big);
        SocketChannel connection = rawHandshake(socketOf(server(chain)));
        intersectAndRollBack(connection, chain.pointAt(1));

        sendSegment(connection, PROTO, REQUEST_NEXT);
        byte[] rollForward = readMessage(connection);

        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.writeBytes(HexUtil.decodeHexString("8302" + "d818" + "5a00011170")); // bstr, four-byte length 70000
        expected.writeBytes(big);
        expected.writeBytes(CborSerializationUtil.serialize(TipSerializer.INSTANCE.serializeDI(chain.tip())));
        assertThat(rollForward.length).isGreaterThan(65_535);
        assertThat(rollForward).isEqualTo(expected.toByteArray());
    }

    @Test
    void originIntersectFound() throws Exception {
        StubChain chain = new StubChain(1, 5);
        SocketChannel connection = rawHandshake(socketOf(server(chain)));

        sendSegment(connection, PROTO, new FindIntersect(new Point[]{Point.ORIGIN}).serialize());
        byte[] reply = readSegment(connection);

        assertThat(HexUtil.encodeHexString(reply)).as("IntersectFound [5, origin []...]").startsWith("830580");
        IntersectFound found = IntersectFoundSerializer.INSTANCE.deserialize(reply);
        assertThat(found.getPoint()).isEqualTo(Point.ORIGIN);
        assertThat(found.getTip()).isEqualTo(chain.tip());
    }

    @Test
    void healthLoop() throws Exception {
        StubChain chain = new StubChain(1, 5);
        LocalNodeServer server = server(chain);
        SocketChannel connection = rawHandshake(socketOf(server));

        sendSegment(connection, PROTO, new FindIntersect(new Point[]{Point.ORIGIN}).serialize());
        assertThat(IntersectFoundSerializer.INSTANCE.deserialize(readSegment(connection)).getPoint()).isEqualTo(Point.ORIGIN);

        Point tip = chain.pointAt(5);
        sendSegment(connection, PROTO, new FindIntersect(new Point[]{tip}).serialize());
        IntersectFound found = IntersectFoundSerializer.INSTANCE.deserialize(readSegment(connection));
        assertThat(found.getPoint()).isEqualTo(tip);

        sendSegment(connection, PROTO, REQUEST_NEXT);
        assertThat(RollbackwardSerializer.INSTANCE.deserialize(readSegment(connection)).getPoint()).isEqualTo(tip);

        sendSegment(connection, PROTO, REQUEST_NEXT);
        assertThat(readSegment(connection)).isEqualTo(AWAIT_REPLY);
        assertNothingPending(connection);

        chain.addBlock(6);
        server.notifyNewDataAvailable();
        assertThat(rollForwardBlock(readSegment(connection))).isEqualTo(chain.blockAt(6));
    }

    @Test
    void pipelinedRequestsAnsweredInOrder() throws Exception {
        StubChain chain = new StubChain(1, 120);
        SocketChannel connection = rawHandshake(socketOf(server(chain)));
        sendSegment(connection, PROTO, new FindIntersect(new Point[]{chain.pointAt(1)}).serialize());
        readSegment(connection);

        ByteBuffer all = ByteBuffer.allocate(100 * (8 + REQUEST_NEXT.length));
        for (int i = 0; i < 100; i++)
            all.putInt(0).putShort((short) PROTO).putShort((short) REQUEST_NEXT.length).put(REQUEST_NEXT);
        all.flip();
        while (all.hasRemaining()) connection.write(all);

        Rollbackward first = RollbackwardSerializer.INSTANCE.deserialize(readSegment(connection));
        assertThat(first.getPoint()).isEqualTo(chain.pointAt(1));
        for (int n = 2; n <= 100; n++) {
            assertThat(rollForwardBlock(readSegment(connection))).as("reply for block " + n).isEqualTo(chain.blockAt(n));
        }
        assertNothingPending(connection);
    }

    @Test
    void rollbackSendsRollBackward() throws Exception {
        StubChain chain = new StubChain(1, 10);
        LocalNodeServer server = server(chain);
        SocketChannel connection = rawHandshake(socketOf(server));
        intersectAndRollBack(connection, chain.pointAt(8));
        sendSegment(connection, PROTO, REQUEST_NEXT);
        assertThat(rollForwardBlock(readSegment(connection))).isEqualTo(chain.blockAt(9));
        sendSegment(connection, PROTO, REQUEST_NEXT);
        assertThat(rollForwardBlock(readSegment(connection))).isEqualTo(chain.blockAt(10));
        sendSegment(connection, PROTO, REQUEST_NEXT);
        assertThat(readSegment(connection)).isEqualTo(AWAIT_REPLY);

        Point forkPoint = chain.pointAt(9);
        chain.switchForkAfter(9);
        chain.addBlock(10);
        chain.addBlock(11);
        server.notifyNewDataAvailable();

        Rollbackward rollBackward = RollbackwardSerializer.INSTANCE.deserialize(readSegment(connection));
        assertThat(rollBackward.getPoint()).as("the newest common point").isEqualTo(forkPoint);
        assertThat(rollBackward.getTip()).isEqualTo(chain.tip());

        sendSegment(connection, PROTO, REQUEST_NEXT);
        assertThat(rollForwardBlock(readSegment(connection))).as("the new fork's block 10").isEqualTo(chain.blockAt(10));
    }

    @Test
    void prunedNextBlockClosesConnection() throws Exception {
        List<String> warnings = new CopyOnWriteArrayList<>();
        AppenderSkeleton appender = new AppenderSkeleton() {
            @Override
            protected void append(LoggingEvent event) {
                if (event.getLevel() == Level.WARN)
                    warnings.add(event.getRenderedMessage());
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
        Logger logger = Logger.getLogger(LocalChainSyncServerAgent.class);
        logger.addAppender(appender);
        try {
            StubChain chain = new StubChain(1, 5);
            chain.prune(3);
            SocketChannel connection = rawHandshake(socketOf(server(chain)));
            intersectAndRollBack(connection, chain.pointAt(1));
            sendSegment(connection, PROTO, REQUEST_NEXT);
            assertThat(rollForwardBlock(readSegment(connection))).isEqualTo(chain.blockAt(2));

            sendSegment(connection, PROTO, REQUEST_NEXT);

            assertThat(connection.read(ByteBuffer.allocate(1))).as("the server must close the connection").isEqualTo(-1);
            String hash = chain.pointAt(3).getHash();
            assertThat(warnings).as("a WARN naming the pruned point").anyMatch(w -> w.contains(hash) && w.contains("slot 30 "));
        } finally {
            logger.removeAppender(appender);
        }
    }

    /** The next block is rolled back between the lookup and the read: the client gets the new fork's block instead. */
    @Test
    void nextBlockRolledBackDuringReadServesTheNewFork() throws Exception {
        StubChain chain = new StubChain(1, 5) {
            private boolean switched;

            @Override
            public byte[] getBlock(byte[] blockHash) {
                if (!switched) {
                    switched = true;
                    switchForkAfter(2);
                    addBlock(3);
                }
                return super.getBlock(blockHash);
            }
        };
        SocketChannel connection = rawHandshake(socketOf(server(chain)));
        intersectAndRollBack(connection, chain.pointAt(2));

        sendSegment(connection, PROTO, REQUEST_NEXT);

        assertThat(rollForwardBlock(readSegment(connection))).as("the new fork's block 3").isEqualTo(chain.blockAt(3));
    }

    /** As above, but the client's own position is now the tip: it waits, and gets the next block when it comes. */
    @Test
    void nextBlockRolledBackDuringReadLeavesTheClientAtTheTip() throws Exception {
        StubChain chain = new StubChain(1, 5) {
            private boolean switched;

            @Override
            public byte[] getBlock(byte[] blockHash) {
                if (!switched) {
                    switched = true;
                    switchForkAfter(2);
                }
                return super.getBlock(blockHash);
            }
        };
        LocalNodeServer server = server(chain);
        SocketChannel connection = rawHandshake(socketOf(server));
        intersectAndRollBack(connection, chain.pointAt(2));

        sendSegment(connection, PROTO, REQUEST_NEXT);
        assertThat(readSegment(connection)).isEqualTo(AWAIT_REPLY);

        chain.addBlock(3);
        server.notifyNewDataAvailable();
        assertThat(rollForwardBlock(readSegment(connection))).isEqualTo(chain.blockAt(3));
    }

    /** A host may notify while holding a lock its chain reads need: the notifying thread must not wait for them. */
    @Test
    void notifyDoesNotWaitForAReadThatNeedsTheHostsLock() throws Exception {
        ReentrantLock hostLock = new ReentrantLock();
        CountDownLatch reading = new CountDownLatch(1);
        AtomicBoolean armed = new AtomicBoolean();
        StubChain chain = new StubChain(1, 5) {
            @Override
            public ChainTip getTip() {
                if (armed.get())
                    reading.countDown();
                hostLock.lock();
                try {
                    return super.getTip();
                } finally {
                    hostLock.unlock();
                }
            }
        };
        LocalNodeServer server = server(chain);
        SocketChannel connection = rawHandshake(socketOf(server));
        intersectAndRollBack(connection, chain.pointAt(2));

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch notified = new CountDownLatch(1);
        // The lock is let go after 5 s at the latest, so a failure here does not also hang the server's shutdown
        executor.execute(() -> {
            hostLock.lock();
            try {
                locked.countDown();
                reading.await();
                executor.execute(() -> {
                    server.notifyNewDataAvailable();
                    notified.countDown();
                });
                notified.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } finally {
                hostLock.unlock();
            }
        });
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
        armed.set(true);
        sendSegment(connection, PROTO, REQUEST_NEXT); // its read waits for the host's lock, holding the agent
        assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(notified.await(3, TimeUnit.SECONDS)).as("notify returns while the host's lock is held").isTrue();
        assertThat(rollForwardBlock(readSegment(connection))).isEqualTo(chain.blockAt(3));
    }

    /** A read that fails while a parked client is being served closes the connection, as it does on a request. */
    @Test
    void failedReadOnNewDataClosesConnection() throws Exception {
        AtomicBoolean broken = new AtomicBoolean();
        StubChain chain = new StubChain(1, 2) {
            @Override
            public ChainTip getTip() {
                if (broken.get())
                    throw new IllegalStateException("the store is closed");
                return super.getTip();
            }
        };
        LocalNodeServer server = server(chain);
        SocketChannel connection = rawHandshake(socketOf(server));
        intersectAndRollBack(connection, chain.pointAt(2));
        sendSegment(connection, PROTO, REQUEST_NEXT);
        assertThat(readSegment(connection)).isEqualTo(AWAIT_REPLY);

        broken.set(true);
        server.notifyNewDataAvailable();

        assertThat(connection.read(ByteBuffer.allocate(1))).as("the server must close the connection").isEqualTo(-1);
    }

    // ---- helpers ----

    private void intersectAndRollBack(SocketChannel connection, Point point) throws IOException {
        sendSegment(connection, PROTO, new FindIntersect(new Point[]{point}).serialize());
        assertThat(IntersectFoundSerializer.INSTANCE.deserialize(readSegment(connection)).getPoint()).isEqualTo(point);
        sendSegment(connection, PROTO, REQUEST_NEXT);
        assertThat(RollbackwardSerializer.INSTANCE.deserialize(readSegment(connection)).getPoint()).isEqualTo(point);
    }

    /**
     * The stored block inside a {@code [2, tag24(bstr block), tip]} RollForward: the stub's blocks are
     * {@code 9f 06 43 xx xx xx ff}, 7 bytes after {@code 83 02 d8 18 47}.
     */
    private static byte[] rollForwardBlock(byte[] message) {
        assertThat(HexUtil.encodeHexString(message)).as("RollForward [2, tag24(bstr(7))...]").startsWith("8302d81847");
        byte[] block = new byte[7];
        System.arraycopy(message, 5, block, 0, 7);
        return block;
    }

    /** One whole message, joined from as many segments as it takes. */
    private static byte[] readMessage(SocketChannel channel) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        while (true) {
            buf.writeBytes(readSegment(channel));
            byte[] all = buf.toByteArray();
            try {
                if (CborSpan.skip(all, 0, all.length) == all.length)
                    return all;
            } catch (CborRuntimeException _) {
                // the rest is in the next segment
            }
        }
    }

    private static void assertNothingPending(SocketChannel channel) throws Exception {
        assertThat(Waits.readWithin(channel, Duration.ofMillis(150))).as("nothing more is written").isZero();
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

    /**
     * Block n sits in slot 10n. Its stored bytes are an indefinite-length array {@code [6, h'n n fork']}, never the
     * canonical form, so a server that decodes and re-encodes them gets caught.
     */
    private static class StubChain implements ChainState {
        private record Entry(long slot, long number, String hash, byte[] block) {
        }

        private final ConcurrentSkipListMap<Long, Entry> bySlot = new ConcurrentSkipListMap<>();
        private final Map<String, Entry> byHash = new ConcurrentHashMap<>();
        private final Set<String> pruned = ConcurrentHashMap.newKeySet();
        private volatile int fork;
        private volatile ChainTip tip;

        StubChain(int from, int to) {
            for (int n = from; n <= to; n++) addBlock(n);
        }

        void addBlock(int n) {
            addBlock(n, new byte[]{(byte) 0x9f, 0x06, 0x43, (byte) n, (byte) (n >> 8), (byte) fork, (byte) 0xff});
        }

        void addBlock(int n, byte[] block) {
            byte[] hash = new byte[32];
            hash[0] = (byte) n;
            hash[1] = (byte) (n >> 8);
            hash[2] = (byte) fork;
            hash[31] = (byte) 0xaa;
            Entry entry = new Entry(10L * n, n, HexUtil.encodeHexString(hash), block);
            bySlot.put(entry.slot, entry);
            byHash.put(entry.hash, entry);
            tip = new ChainTip(entry.slot, hash, n);
        }

        void switchForkAfter(int n) {
            rollbackTo(10L * n);
            fork++;
        }

        void prune(int n) {
            pruned.add(bySlot.get(10L * n).hash);
        }

        Point pointAt(int n) {
            Entry e = bySlot.get(10L * n);
            return new Point(e.slot, e.hash);
        }

        byte[] blockAt(int n) {
            return bySlot.get(10L * n).block;
        }

        Tip tip() {
            return new Tip(new Point(tip.getSlot(), HexUtil.encodeHexString(tip.getBlockHash())), tip.getBlockNumber());
        }

        @Override
        public byte[] getBlock(byte[] blockHash) {
            String hex = HexUtil.encodeHexString(blockHash);
            Entry e = byHash.get(hex);
            return e == null || pruned.contains(hex) ? null : e.block;
        }

        @Override
        public boolean hasBlock(byte[] blockHash) {
            return getBlock(blockHash) != null;
        }

        @Override
        public Point findNextBlock(Point currentPoint) {
            Long next = currentPoint.getHash() == null ? bySlot.ceilingKey(0L) : bySlot.higherKey(currentPoint.getSlot());
            if (next == null) return null;
            Entry e = bySlot.get(next);
            return new Point(e.slot, e.hash);
        }

        @Override
        public boolean hasPoint(Point point) {
            if (point.getHash() == null) return tip != null;
            return byHash.containsKey(point.getHash());
        }

        @Override
        public void rollbackTo(Long slot) {
            bySlot.tailMap(slot, false).forEach((s, e) -> byHash.remove(e.hash));
            bySlot.tailMap(slot, false).clear();
            Entry last = bySlot.lastEntry().getValue();
            tip = new ChainTip(last.slot, HexUtil.decodeHexString(last.hash), last.number);
        }

        @Override
        public ChainTip getTip() {
            return tip;
        }

        @Override
        public ChainTip getHeaderTip() {
            return getTip(); // headers and bodies share one tip here
        }

        @Override
        public Point getFirstBlock() {
            return findNextBlock(Point.ORIGIN);
        }

        @Override public void storeBlock(byte[] blockHash, Long blockNumber, Long slot, byte[] block) { /* read-only: the server never stores */ }
        @Override public void storeBlockHeader(byte[] blockHash, Long blockNumber, Long slot, byte[] blockHeader) { /* read-only: the server never stores */ }
        @Override public byte[] getBlockHeader(byte[] blockHash) { return null; }
        @Override public byte[] getBlockByNumber(Long blockNumber) { return null; }
        @Override public byte[] getBlockHeaderByNumber(Long blockNumber) { return null; }
        @Override public Point findNextBlockHeader(Point currentPoint) { return null; }
        @Override public List<Point> findBlocksInRange(Point from, Point to) { return List.of(); }
        @Override public Point findLastPointAfterNBlocks(Point from, long batchSize) { return null; }
        @Override public Long getBlockNumberBySlot(Long slot) { return null; }
        @Override public Long getSlotByBlockNumber(Long blockNumber) { return null; }
    }
}
