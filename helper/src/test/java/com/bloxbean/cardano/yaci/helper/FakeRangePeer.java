package com.bloxbean.cardano.yaci.helper;

import co.nstant.in.cbor.CborDecoder;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.messages.MsgBlock;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.IntersectFound;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.IntersectNotFound;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.RollForward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Rollbackward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2NVersionData;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * A node-to-node peer for range tests, over a plain socket. It keeps a selected chain plus any other blocks it still
 * holds (a retained fork), and answers like a node:
 * <ul>
 *   <li>ChainSync: {@code FindIntersect} finds points on the selected chain only; the first {@code RequestNext}
 *       after it is answered by a roll back to the intersection; a read pointer that left the selected chain gets a
 *       roll back to the newest ancestor still on it; at the tip, {@code MsgAwaitReply}.</li>
 *   <li>BlockFetch: a range is served by hash, walking back from {@code to} to {@code from} through any blocks it
 *       holds; else {@code NoBlocks}. A range holding a block in {@link #missingBodies} gets {@code NoBlocks} (a
 *       peer that checks the range exists).</li>
 *   <li>{@link #rangeHook} can change any BlockFetch reply; {@link #onMessage} sees each message before it is
 *       answered, so a test can switch the selected chain at a chosen moment.</li>
 *   <li>{@link #holdRange} holds a {@code RequestRange} unanswered until the next one arrives on its connection,
 *       then answers both in order: that shows a client that pipelines its requests ({@link #pipelined}).</li>
 * </ul>
 */
final class FakeRangePeer implements AutoCloseable {
    static final long MAGIC = 42;

    enum Ending {BATCH_DONE, NO_BLOCKS, CLOSE}

    /** A BlockFetch reply: these blocks, then the ending. */
    record Reply(List<RangeTestBlock> blocks, Ending ending) {
    }

    /** Decides the reply to the {@code number}-th {@code RequestRange} (from 1, over all connections). */
    interface RangeHook {
        Reply reply(int connection, int number, List<RangeTestBlock> path);
    }

    record Received(int connection, int protocol, int tag, byte[] payload) {
        /** A {@code RequestRange}'s points, or a {@code FindIntersect}'s. */
        List<Point> points() {
            try {
                List<DataItem> items = ((Array) CborDecoder.decode(payload).get(0)).getDataItems();
                List<Point> points = new ArrayList<>();
                if (protocol == 3 && tag == 0) {
                    points.add(point(items.get(1)));
                    points.add(point(items.get(2)));
                } else if (protocol == 2 && tag == 4) {
                    for (DataItem item : ((Array) items.get(1)).getDataItems())
                        points.add(point(item));
                }
                return points;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    private final Map<String, RangeTestBlock> known = new ConcurrentHashMap<>();
    private volatile List<RangeTestBlock> selected = List.of();
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    final List<Received> received = new CopyOnWriteArrayList<>();
    final AtomicInteger connections = new AtomicInteger();
    final AtomicInteger ranges = new AtomicInteger();
    final Set<String> missingBodies = ConcurrentHashMap.newKeySet();
    volatile RangeHook rangeHook;
    volatile Consumer<Received> onMessage;
    volatile boolean delayRollForwardUntilRange;
    volatile java.util.function.Predicate<Received> holdRange;
    final AtomicInteger pipelined = new AtomicInteger();
    /** Connections closed by the peer when their handshake arrives, or right after accepting it. */
    final Set<Integer> closeBeforeHandshake = ConcurrentHashMap.newKeySet();
    final Set<Integer> closeAfterHandshake = ConcurrentHashMap.newKeySet();
    /** Connections whose handshake gets no reply at all. */
    final Set<Integer> silentHandshake = ConcurrentHashMap.newKeySet();
    /** Connections whose handshake is refused (by connection number, from 1). */
    final Set<Integer> refuseHandshake = ConcurrentHashMap.newKeySet();
    /** If set, the handshakes of connections after the first wait for it. */
    volatile java.util.concurrent.CountDownLatch holdHandshake;
    /**
     * As cardano-node 11.2.0, whose V16 data needs a fifth item (perasSupport): a proposal with V16 is refused with a
     * decode error for V16 and the connection closed; one without it is accepted at V15.
     */
    volatile boolean undecodableV16;
    volatile boolean acceptV16;
    /** If set, a ChainSync request it accepts is answered with bytes no decoder reads. */
    volatile java.util.function.Predicate<Received> unreadableChainSync;
    /** LeiosFetch replies, sent as they are: {@code [2, eb]} and {@code [4, txs]}; null: no reply. */
    /** If set, each body of the {@link #slowBodyRange}-th RequestRange arrives in 64-byte segments over this long. */
    volatile long slowBodyMillis;
    volatile int slowBodyRange;
    /** With {@link #slowBodyMillis}: the body goes as one mux segment whose payload bytes arrive slowly. */
    volatile boolean slowBodyInOneSegment;
    /** A message it matches is never answered: a peer that stalls on one request. */
    volatile java.util.function.Predicate<Received> ignore;
    /** If set, the {@link #delayRange}-th RequestRange is answered only after this long. */
    volatile long delayRangeMillis;
    volatile int delayRange;
    volatile long delayedRangeReceivedNanos;
    /** If set, a LeiosFetch request on a connection it accepts closes that connection (a peer that pruned the EB). */
    volatile java.util.function.IntPredicate closeOnLeiosFetch;
    volatile byte[] leiosBlockReply;
    /** If set, a {@code FindIntersect} point it matches (connection, point) is not found. */
    volatile java.util.function.BiPredicate<Integer, Point> hiddenFromIntersect;
    volatile byte[] leiosTxsReply;

    FakeRangePeer() throws IOException {
        Thread acceptor = new Thread(this::acceptLoop, "fake-range-peer");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    int port() {
        return server.getLocalPort();
    }

    /** Makes {@code chain} the selected chain; its blocks are held from now on, with any held before. */
    FakeRangePeer select(List<RangeTestBlock> chain) {
        chain.forEach(this::hold);
        selected = List.copyOf(chain);
        return this;
    }

    /** Holds a block that is not on the selected chain (a retained fork): served by hash only. */
    FakeRangePeer hold(RangeTestBlock block) {
        known.put(block.hash(), block);
        return this;
    }

    List<Received> received(int protocol, int tag) {
        return received.stream().filter(r -> r.protocol() == protocol && r.tag() == tag).toList();
    }

    /** The {@code RequestRange}s received, as [from, to]. */
    List<List<Point>> rangesRequested() {
        return received(3, 0).stream().map(Received::points).toList();
    }

    void dropConnections() throws IOException {
        for (Socket socket : sockets)
            socket.close();
    }

    @Override
    public void close() throws IOException {
        server.close();
        dropConnections();
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                socket.setTcpNoDelay(true); //each reply is two writes (header, payload): without this, Linux delays the second ~40 ms
                sockets.add(socket);
                int number = connections.incrementAndGet();
                Thread reader = new Thread(() -> serve(socket, number), "fake-range-peer-" + number);
                reader.setDaemon(true);
                reader.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    /** One connection's ChainSync read pointer, and its held {@code RequestRange}. */
    private static final class Reader {
        RangeTestBlock pointer;
        boolean rollBackFirst;
        Received heldRange;
        Received pendingNext;
    }

    private void serve(Socket socket, int connection) {
        Reader reader = new Reader();
        try (socket) {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            while (true) {
                in.readInt();
                int protocol = in.readUnsignedShort() & 0x7FFF;
                byte[] payload = new byte[in.readUnsignedShort()];
                in.readFully(payload);
                Received message = new Received(connection, protocol, tag(payload), payload);
                received.add(message);
                Consumer<Received> hook = onMessage;
                if (hook != null)
                    hook.accept(message);
                if (!answer(message, reader, out))
                    return;
            }
        } catch (Exception e) {
            //closed
        }
    }

    private boolean answer(Received message, Reader reader, OutputStream out) throws Exception {
        java.util.function.Predicate<Received> ignored = ignore;
        if (ignored != null && ignored.test(message))
            return true;
        switch (message.protocol()) {
            case 0 -> {
                var hold = holdHandshake;
                if (hold != null && message.connection() > 1)
                    hold.await();
                if (silentHandshake.contains(message.connection()))
                    return true;
                if (closeBeforeHandshake.contains(message.connection()))
                    return false;
                if (undecodableV16 && proposedVersions(message.payload()).contains(16L)) {
                    send(out, 0, new com.bloxbean.cardano.yaci.core.protocol.handshake.messages.Refuse(
                            new com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ReasonHandshakeDecodeError(
                                    16, "invalid encoding for perasSupport given the version NodeToNodeV_16: []"))
                            .serialize());
                    return false;
                }
                if (refuseHandshake.contains(message.connection()))
                    send(out, 0, new com.bloxbean.cardano.yaci.core.protocol.handshake.messages.Refuse(
                            new com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ReasonVersionMismatch(
                                    List.of(14L))).serialize());
                else
                    send(out, 0, new AcceptVersion(acceptV16 && proposedVersions(message.payload()).contains(16L) ? 16 : 15,
                            new N2NVersionData(MAGIC, false, 0, false)).serialize());
                if (closeAfterHandshake.contains(message.connection()))
                    return false;
            }
            case 2 -> {
                if (delayRollForwardUntilRange && message.tag() == 0 && !reader.rollBackFirst) {
                    reader.pendingNext = message;
                    return true;
                }
                var unreadable = unreadableChainSync;
                if (unreadable != null && unreadable.test(message))
                    send(out, 2, new byte[]{(byte) 0x81, 0x09}); //tag 9: no ChainSync message
                else
                    chainSync(message, reader, out);
            }
            case 19 -> {
                java.util.function.IntPredicate close = closeOnLeiosFetch;
                if (close != null && close.test(message.connection()))
                    return false;
                byte[] reply = message.tag() == 1 ? leiosBlockReply : message.tag() == 3 ? leiosTxsReply : null;
                if (reply != null)
                    send(out, 19, reply);
            }
            case 3 -> {
                if (message.tag() != 0)
                    return true;
                if (reader.heldRange != null) { //a pipelined request: answer the held one first
                    pipelined.incrementAndGet();
                    Received held = reader.heldRange;
                    reader.heldRange = null;
                    return blockFetch(held, out) && blockFetch(message, out);
                }
                java.util.function.Predicate<Received> hold = holdRange;
                if (hold != null && hold.test(message)) {
                    reader.heldRange = message;
                    return true;
                }
                if (!blockFetch(message, out)) return false;
                if (reader.pendingNext != null) {
                    chainSync(reader.pendingNext, reader, out);
                    reader.pendingNext = null;
                }
            }
            case 4 -> {
                // W49 TxSubmission2, independent of our codec. Request a window larger than ten.
                if (message.tag() == 6) send(out, 4, HexUtil.decodeHexString("8400f5001840"));
                if (message.tag() == 1) send(out, 4, HexUtil.decodeHexString("82029f82075820" + "ab".repeat(32) + "ff"));
                if (message.tag() == 3) send(out, 4, HexUtil.decodeHexString("8400f50101"));
            }
            case 8 -> {
                Array items = (Array) CborDecoder.decode(message.payload()).get(0);
                if (message.tag() == 0)
                    send(out, 8, CborSerializationUtil.serialize(
                            new Array().add(new UnsignedInteger(1)).add(items.getDataItems().get(1))));
            }
            default -> {
            }
        }
        return true;
    }

    private void chainSync(Received message, Reader reader, OutputStream out) throws Exception {
        List<RangeTestBlock> chain = selected;
        Tip tip = tip(chain);
        if (message.tag() == 4) { //FindIntersect
            for (Point point : message.points()) {
                java.util.function.BiPredicate<Integer, Point> hidden = hiddenFromIntersect;
                if (hidden != null && hidden.test(message.connection(), point))
                    continue;
                RangeTestBlock found = onChain(chain, point);
                if (found != null) {
                    reader.pointer = found;
                    reader.rollBackFirst = true;
                    send(out, 2, new IntersectFound(point, tip).serialize());
                    return;
                }
            }
            send(out, 2, new IntersectNotFound(tip).serialize());
        } else if (message.tag() == 0) { //RequestNext
            if (reader.rollBackFirst) {
                reader.rollBackFirst = false;
                send(out, 2, new Rollbackward(reader.pointer.point(), tip).serialize());
                return;
            }
            int index = chain.indexOf(reader.pointer);
            if (index < 0) { //the read pointer left the selected chain
                RangeTestBlock ancestor = reader.pointer;
                while (ancestor != null && !chain.contains(ancestor))
                    ancestor = known.get(ancestor.prevHash());
                if (ancestor == null)
                    throw new IllegalStateException("No common ancestor");
                reader.pointer = ancestor;
                send(out, 2, new Rollbackward(ancestor.point(), tip).serialize());
                return;
            }
            if (index + 1 >= chain.size()) {
                send(out, 2, new byte[]{(byte) 0x81, 0x01}); //MsgAwaitReply
                return;
            }
            reader.pointer = chain.get(index + 1);
            send(out, 2, new RollForward(null, null, null, tip, reader.pointer.wrappedHeader()).serialize());
        }
    }

    private boolean blockFetch(Received message, OutputStream out) throws Exception {
        List<Point> points = message.points();
        List<RangeTestBlock> path = path(points.get(0), points.get(1));
        int number = ranges.incrementAndGet();
        Reply reply = path == null || path.stream().anyMatch(b -> missingBodies.contains(b.hash()))
                ? new Reply(List.of(), Ending.NO_BLOCKS) : new Reply(path, Ending.BATCH_DONE);
        RangeHook hook = rangeHook;
        if (hook != null && path != null)
            reply = hook.reply(message.connection(), number, path);
        if (reply.ending() == Ending.NO_BLOCKS && reply.blocks().isEmpty()) {
            send(out, 3, new byte[]{(byte) 0x81, 0x03});
            return true;
        }
        if (delayRangeMillis > 0 && number == delayRange) {
            delayedRangeReceivedNanos = System.nanoTime();
            Thread.sleep(delayRangeMillis); //the request stays unanswered for this long
        }
        send(out, 3, new byte[]{(byte) 0x81, 0x02}); //StartBatch
        long slow = slowBodyMillis;
        for (RangeTestBlock block : reply.blocks()) {
            byte[] body = new MsgBlock(block.blockBytes()).serialize();
            if (slow > 0 && number == slowBodyRange)
                sendSlowly(out, 3, body, slow);
            else
                send(out, 3, body);
        }
        if (reply.ending() == Ending.CLOSE)
            return false;
        send(out, 3, new byte[]{(byte) 0x81, 0x05}); //BatchDone
        return true;
    }

    /** The blocks from {@code from} to {@code to}, walking back by hash; null if {@code to} does not lead there. */
    private List<RangeTestBlock> path(Point from, Point to) {
        RangeTestBlock block = held(to);
        List<RangeTestBlock> path = new ArrayList<>();
        while (block != null) {
            path.add(0, block);
            if (block.point().equals(from))
                return path;
            if (block.point().getSlot() < from.getSlot())
                return null;
            block = known.get(block.prevHash() == null ? "" : block.prevHash());
        }
        return null;
    }

    private RangeTestBlock held(Point point) {
        RangeTestBlock block = known.get(point.getHash() == null ? "" : point.getHash());
        return block != null && block.point().getSlot() == point.getSlot() ? block : null;
    }

    private static RangeTestBlock onChain(List<RangeTestBlock> chain, Point point) {
        for (RangeTestBlock block : chain)
            if (block.point().equals(point))
                return block;
        return null;
    }

    private static Tip tip(List<RangeTestBlock> chain) {
        if (chain.isEmpty())
            return new Tip(new Point(0, "00".repeat(32)), 0);
        RangeTestBlock last = chain.get(chain.size() - 1);
        return new Tip(last.point(), last.blockNo());
    }

    private static int tag(byte[] payload) {
        try {
            DataItem item = CborDecoder.decode(payload).get(0);
            return ((UnsignedInteger) ((Array) item).getDataItems().get(0)).getValue().intValue();
        } catch (Exception e) {
            return -1;
        }
    }

    private static Point point(DataItem item) {
        List<DataItem> parts = ((Array) item).getDataItems();
        return new Point(((UnsignedInteger) parts.get(0)).getValue().longValue(),
                HexUtil.encodeHexString(((ByteString) parts.get(1)).getBytes()));
    }

    /**
     * Sends {@code payload} in 64-byte segments, {@code totalMillis} spread between them: a body arriving slowly. With
     * {@link #slowBodyInOneSegment}, one segment instead, its payload bytes spread the same way.
     */
    private void sendSlowly(OutputStream out, int protocol, byte[] payload, long totalMillis) throws Exception {
        int segments = (payload.length + 63) / 64;
        if (slowBodyInOneSegment && payload.length <= 65535) {
            synchronized (out) { //nothing else may interleave inside the segment
                byte[] header = new byte[8];
                header[4] = (byte) (((protocol | 0x8000) >> 8) & 0xFF);
                header[5] = (byte) (protocol & 0xFF);
                header[6] = (byte) ((payload.length >> 8) & 0xFF);
                header[7] = (byte) (payload.length & 0xFF);
                out.write(header);
                for (int offset = 0; offset < payload.length; offset += 64) {
                    out.write(payload, offset, Math.min(64, payload.length - offset));
                    out.flush();
                    Thread.sleep(Math.max(1, totalMillis / segments));
                }
            }
            return;
        }
        for (int offset = 0; offset < payload.length; offset += 64) {
            send(out, protocol, java.util.Arrays.copyOfRange(payload, offset, Math.min(payload.length, offset + 64)));
            Thread.sleep(Math.max(1, totalMillis / segments));
        }
    }

    /** The versions a {@code MsgProposeVersions [0, {version => data}]} offers. */
    static Set<Long> proposedVersions(byte[] payload) {
        try {
            Array items = (Array) CborDecoder.decode(payload).get(0);
            Set<Long> versions = new java.util.TreeSet<>();
            for (DataItem key : ((co.nstant.in.cbor.model.Map) items.getDataItems().get(1)).getKeys())
                versions.add(((UnsignedInteger) key).getValue().longValue());
            return versions;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The versions each handshake proposed, in the order they arrived. */
    List<Set<Long>> proposals() {
        return received.stream().filter(r -> r.protocol() == 0).map(r -> proposedVersions(r.payload())).toList();
    }

    private static void send(OutputStream out, int protocol, byte[] payload) throws IOException {
        synchronized (out) {
            int offset = 0;
            do {
                int length = Math.min(65535, payload.length - offset);
                byte[] header = new byte[8];
                header[4] = (byte) (((protocol | 0x8000) >> 8) & 0xFF);
                header[5] = (byte) (protocol & 0xFF);
                header[6] = (byte) ((length >> 8) & 0xFF);
                header[7] = (byte) (length & 0xFF);
                out.write(header);
                out.write(payload, offset, length);
                offset += length;
            } while (offset < payload.length);
            out.flush();
        }
    }
}
