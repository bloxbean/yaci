package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.EbAnnouncement;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.core.model.byron.ByronBlockHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbHead;
import com.bloxbean.cardano.yaci.core.network.TCPNodeClient;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.ChainSyncAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.ChainsyncAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.keepalive.KeepAliveAgent;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent.TxsBatch;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.bloxbean.cardano.yaci.core.util.HexUtil;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * LeiosFetch throughput of {@link PipelinedLeiosFetchAgent} on one connection (ADR 0018 phase 1 exit criterion).
 * <p>
 * For each certified EB from {@code fromBlock} on, it requests the EB, checks it against its announcement, then
 * requests all its transaction batches at once and checks them, as the sync will (ADR 0018 D3). Up to
 * {@code maxInFlight} EBs are in progress at once; the agent's caps decide what is on the wire. The checks run on a
 * small CPU pool, never on the event loop. The digest covers every EB's transactions, so runs against different peers
 * can be compared.
 * <p>
 * Usage: {@code host port magic fromBlock count [maxInFlight] [maxInFlightKB] [targetsFile]}. The targets (certified
 * EBs and their announcements) are read from {@code targetsFile} if it exists, else collected over ChainSync from the
 * peer, one header at a time, and saved there.
 * <p>
 * {@code ./gradlew :helper:leiosFetchBench -PbenchArgs="127.0.0.1 3101 164 9200 200 150 5120 /tmp/targets.txt"}
 */
public class LeiosFetchBench {
    private static final String FROM_BLOCK = "# fromBlock ";

    record Target(long blockNo, LeiosPoint point, EbAnnouncement announcement) {
    }

    public static void main(String[] args) {
        int status = 1;
        try {
            bench(args);
            status = 0;
        } catch (Throwable e) {
            e.printStackTrace();
        } finally {
            System.exit(status); //Netty and pool threads must not keep Gradle waiting, on success or failure
        }
    }

    private static void bench(String[] args) throws Exception {
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        long magic = Long.parseLong(args[2]);
        long fromBlock = Long.parseLong(args[3]);
        int count = Integer.parseInt(args[4]);
        if (count < 1)
            throw new IllegalArgumentException("count must be at least 1");
        int maxInFlight = args.length > 5 ? Integer.parseInt(args[5]) : PipelinedLeiosFetchAgent.DEFAULT_MAX_IN_FLIGHT;
        long capBytes = args.length > 6 ? Long.parseLong(args[6]) * 1024
                : PipelinedLeiosFetchAgent.DEFAULT_MAX_IN_FLIGHT_BYTES;
        Path targetsFile = args.length > 7 ? Path.of(args[7]) : null;

        List<Target> targets = targetsFile != null && Files.exists(targetsFile) ? load(targetsFile, fromBlock, count)
                : collect(host, port, magic, fromBlock, count);
        if (targetsFile != null && !Files.exists(targetsFile))
            save(targetsFile, fromBlock, targets);
        System.out.printf("%s:%d: %d certified EBs from block %d%n", host, port, targets.size(), fromBlock);
        run(host, port, magic, targets, maxInFlight, capBytes);
    }

    /**
     * Headers from origin: for each certifying block, its parent's announcement and slot. A rollback after the first
     * header fails the collection: the pairing of blocks with their parents' announcements would no longer hold.
     */
    static List<Target> collect(String host, int port, long magic, long fromBlock, int count) throws Exception {
        HandshakeAgent handshake = new HandshakeAgent(N2NVersionTableConstant.v11AndAbove(magic));
        ChainsyncAgent chainSync = new ChainsyncAgent(new Point[]{Point.ORIGIN});
        TCPNodeClient client = new TCPNodeClient(host, port, handshake, new KeepAliveAgent(), chainSync);
        List<Target> out = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> failure = new AtomicReference<>();
        HeaderBody[] parent = new HeaderBody[1];
        chainSync.addListener(new ChainSyncAgentListener() {
            @Override
            public void intersactFound(Tip tip, Point point) {
                chainSync.sendNextMessage();
            }

            @Override
            public void rollforward(Tip tip, BlockHeader header, byte[] originalHeaderBytes) {
                HeaderBody body = header.getHeaderBody();
                HeaderBody previous = parent[0];
                if (previous != null && body.getBlockNumber() >= fromBlock
                        && Boolean.TRUE.equals(body.getLeiosCertInBody()) && previous.getEbAnnouncement() != null) {
                    EbAnnouncement announcement = previous.getEbAnnouncement();
                    out.add(new Target(body.getBlockNumber(), new LeiosPoint(previous.getSlot(),
                            HexUtil.decodeHexString(announcement.getHash())), announcement));
                }
                parent[0] = body;
                if (out.size() >= count)
                    done.countDown();
                else
                    chainSync.sendNextMessage();
            }

            @Override
            public void rollforwardByronEra(Tip tip, ByronBlockHead head, byte[] originalHeaderBytes) {
                chainSync.sendNextMessage();
            }

            @Override
            public void rollforwardByronEra(Tip tip, ByronEbHead head, byte[] originalHeaderBytes) {
                chainSync.sendNextMessage();
            }

            @Override
            public void rollbackward(Tip tip, Point toPoint) {
                if (parent[0] == null) { //the first reply after the intersection: nothing collected yet
                    chainSync.sendNextMessage();
                    return;
                }
                failure.set("A rollback to " + toPoint + " during collection; run it again");
                done.countDown();
            }
        });
        handshake.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
                chainSync.sendNextMessage();
            }
        });
        try {
            client.start();
            if (!done.await(600, TimeUnit.SECONDS))
                throw new IllegalStateException("Found only " + out.size() + " certified EBs");
            if (failure.get() != null)
                throw new IllegalStateException(failure.get());
        } finally {
            client.shutdown();
        }
        return new ArrayList<>(out.subList(0, count));
    }

    static void run(String host, int port, long magic, List<Target> targets, int maxInFlight, long capBytes)
            throws Exception {
        HandshakeAgent handshake = new HandshakeAgent(N2NVersionTableConstant.v11AndAbove(magic));
        PipelinedLeiosFetchAgent agent = new PipelinedLeiosFetchAgent(maxInFlight, capBytes);
        KeepAliveAgent keepAlive = new KeepAliveAgent();
        TCPNodeClient client = new TCPNodeClient(host, port, handshake, keepAlive, agent);
        ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor();
        ExecutorService cpu = Executors.newFixedThreadPool(4);
        try {
            client.start(); //returns once the handshake is done
            measure(agent, keepAlive, targets, maxInFlight, capBytes, ticker, cpu);
        } finally {
            ticker.shutdownNow();
            cpu.shutdownNow();
            client.shutdown();
        }
    }

    private static void measure(PipelinedLeiosFetchAgent agent, KeepAliveAgent keepAlive, List<Target> targets,
                                int maxInFlight, long capBytes, ScheduledExecutorService ticker, ExecutorService cpu)
            throws Exception {
        long readyBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!agent.isReady() && System.nanoTime() < readyBy)
            Thread.sleep(10);
        if (!agent.isReady())
            throw new IllegalStateException("The peer's handshake does not allow LeiosFetch");

        ticker.scheduleAtFixedRate(() -> keepAlive.sendKeepAlive(7), 20, 20, TimeUnit.SECONDS);

        AtomicLong bytes = new AtomicLong();
        AtomicLong txs = new AtomicLong();
        Map<Long, Integer> digest = new ConcurrentHashMap<>();
        List<Long> latencies = Collections.synchronizedList(new ArrayList<>());
        CompletableFuture<Void> all = new CompletableFuture<>();
        AtomicInteger next = new AtomicInteger();
        AtomicInteger finished = new AtomicInteger();

        //keeps maxInFlight EBs in progress: each one finished starts the next
        Runnable[] startNext = new Runnable[1];
        startNext[0] = () -> {
            int i = next.getAndIncrement();
            if (i >= targets.size())
                return;
            Target target = targets.get(i);
            long started = System.nanoTime();
            fetchOne(agent, target, cpu, bytes, txs).whenComplete((hash, error) -> {
                if (error != null) {
                    all.completeExceptionally(error);
                    return;
                }
                digest.put(target.blockNo(), hash);
                latencies.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                if (finished.incrementAndGet() == targets.size())
                    all.complete(null);
                else
                    cpu.execute(startNext[0]);
            });
        };
        long start = System.nanoTime();
        for (int i = 0; i < Math.min(maxInFlight, targets.size()); i++)
            cpu.execute(startNext[0]);
        all.get(600, TimeUnit.SECONDS);
        double seconds = (System.nanoTime() - start) / 1e9;

        long sum = digest.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .mapToLong(e -> e.getValue()).reduce(17, (a, b) -> a * 31 + b);
        List<Long> sorted = new ArrayList<>(latencies);
        Collections.sort(sorted);
        System.out.printf("1x%d cap %dKB: %d EBs, %d txs, %.1f MB in %.1f s -> %.2f EBs/s, %.2f MB/s; "
                        + "per-EB median %d ms p90 %d ms; maxDepth %d; digest %x%n",
                maxInFlight, capBytes / 1024, digest.size(), txs.get(), bytes.get() / 1e6, seconds,
                digest.size() / seconds, bytes.get() / 1e6 / seconds, sorted.get(sorted.size() / 2),
                sorted.get((int) (sorted.size() * 0.9)), agent.getMaxDepthReached(), sum);
    }

    /** One EB: the EB, checked; then all its batches at once, each checked. Completes with the EB's digest. */
    private static CompletableFuture<Integer> fetchOne(PipelinedLeiosFetchAgent agent, Target target,
                                                       ExecutorService cpu, AtomicLong bytes, AtomicLong txs) {
        AttemptDeadline deadline = new AttemptDeadline(System.nanoTime() + TimeUnit.MINUTES.toNanos(5),
                new CompletableFuture<>());
        return agent.fetchBlock(target.point(), target.announcement().getSize())
                .thenApplyAsync(eb -> {
                    try {
                        return EndorserBlockResolver.checkEndorserBlock(eb.getCbor(), target.announcement(),
                                deadline);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }, cpu)
                .thenCompose(entries -> {
                    List<int[]> ranges = EndorserBlockResolver.batches(entries,
                            EndorserBlockResolver.MAX_TXS_REQUEST_BYTES);
                    List<TxsBatch> batches = new ArrayList<>();
                    for (int[] range : ranges) {
                        long size = 0;
                        for (int i = range[0]; i < range[1]; i++)
                            size += entries.get(i).size();
                        batches.add(new TxsBatch(EndorserBlockResolver.range(range[0], range[1]), size));
                    }
                    List<CompletableFuture<LeiosRawCbor>> replies = agent.fetchBlockTxs(target.point(), batches);
                    return CompletableFuture.allOf(replies.toArray(CompletableFuture[]::new))
                            .thenApplyAsync(ignored -> checkTransactions(entries, ranges, replies, bytes, txs,
                                    target.announcement().getSize()), cpu);
                });
    }

    private static int checkTransactions(List<RawEbReferences.Entry> entries, List<int[]> ranges,
                                         List<CompletableFuture<LeiosRawCbor>> replies, AtomicLong bytes,
                                         AtomicLong txs, long ebBytes) {
        long total = ebBytes;
        int hash = 1;
        for (int i = 0; i < ranges.size(); i++) {
            int[] range = ranges.get(i);
            List<byte[]> list = new MsgLeiosBlockTxs(replies.get(i).join()).getTransactions();
            EndorserBlockResolver.checkTransactions(list, entries.subList(range[0], range[1]), range[0]);
            for (byte[] tx : list) {
                total += tx.length;
                hash = 31 * hash + Arrays.hashCode(tx);
            }
            txs.addAndGet(list.size());
        }
        bytes.addAndGet(total);
        return hash;
    }

    /** The first line records the block the targets were collected from; then one target per line. */
    private static void save(Path file, long fromBlock, List<Target> targets) throws Exception {
        List<String> lines = new ArrayList<>();
        lines.add(FROM_BLOCK + fromBlock);
        targets.forEach(t -> lines.add(t.blockNo() + " " + t.point().getSlot() + " "
                + t.announcement().getHash() + " " + t.announcement().getSize()));
        Files.write(file, lines);
    }

    private static List<Target> load(Path file, long fromBlock, int count) throws Exception {
        List<String> lines = Files.readAllLines(file);
        if (lines.isEmpty() || !lines.get(0).equals(FROM_BLOCK + fromBlock))
            throw new IllegalStateException(file + " was not collected from block " + fromBlock);
        List<Target> targets = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.trim().split(" ");
            EbAnnouncement announcement = new EbAnnouncement(f[2], Long.parseLong(f[3]));
            targets.add(new Target(Long.parseLong(f[0]),
                    new LeiosPoint(Long.parseLong(f[1]), HexUtil.decodeHexString(f[2])), announcement));
        }
        if (targets.size() < count)
            throw new IllegalStateException(file + " holds " + targets.size() + " targets, not " + count);
        return targets.subList(0, count);
    }
}
