package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2NVersionData;
import com.bloxbean.cardano.yaci.helper.listener.BlockFetchAgentListenerAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.bloxbean.cardano.yaci.helper.EndorserBlockResolverTest.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The connection lifecycle of a windowed start ({@link StartConnection}, ADR 0018 D1, D3, D4c): retirement that never
 * waits, the private replacement of D4c entry, its promotion, a refused replacement, and a stop in the gap.
 */
class WindowedRangeLifecycleTest {
    private static final long RECONNECT_MILLIS = 200;
    private static final long HANDSHAKE_TIMEOUT_MILLIS = 30_000;

    private FakeRangePeer peer;
    private RangeRecorder listener;
    private WindowedRangeClient client;
    private BlockRangeSync sync;

    @BeforeEach
    void setUp() throws Exception {
        peer = new FakeRangePeer();
        listener = new RangeRecorder();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (client != null)
            client.shutdown();
        if (sync != null)
            sync.stop();
        peer.close();
    }

    /**
     * A windowed client as SyncControl builds one, without CompleteBlockAssembler: its delivery queue in front of
     * {@code app}. (SyncControl closes the queue on stop; these tests stop the client alone.)
     */
    static WindowedRangeClient windowedClient(String host, int port,
                                              com.bloxbean.cardano.yaci.core.network.NodeClientConfig config,
                                              com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener app,
                                              StartConnection.Timings timings, long budget) {
        DeliveryQueue queue = new DeliveryQueue(app, budget, 50);
        return new WindowedRangeClient(host, port, FakeRangePeer.MAGIC, RangeSettings.of(3, 4, 2L * 1024 * 1024),
                config, new BlockFetchAgentListenerAdapter(queue), queue, () -> false, timings);
    }

    /** A windowed client with short reconnect and promotion delays (no CompleteBlockAssembler in front). */
    private void startClient(long promotionMillis) {
        newClient(promotionMillis, HANDSHAKE_TIMEOUT_MILLIS);
        client.start(); //as SyncControl starts it
    }

    private void newClient(long promotionMillis, long handshakeTimeoutMillis) {
        client = windowedClient("127.0.0.1", peer.port(),
                com.bloxbean.cardano.yaci.core.network.NodeClientConfig.builder()
                        .initialRetryDelayMs((int) RECONNECT_MILLIS).build(),
                listener, new StartConnection.Timings(promotionMillis, handshakeTimeoutMillis), 32L << 20);
    }

    /** The window holding block 9 gets block 10 in its place: a verification fault, so D4c. */
    private void wrongBlockAt9(List<RangeTestBlock> c, FakeRangePeer.Ending ending) {
        AtomicBoolean done = new AtomicBoolean();
        peer.rangeHook = (connection, number, path) -> {
            int i = path.indexOf(c.get(8));
            if (i >= 0 && done.compareAndSet(false, true)) {
                List<RangeTestBlock> wrong = new ArrayList<>(path.subList(0, i));
                wrong.add(c.get(9));
                return new FakeRangePeer.Reply(wrong, ending);
            }
            return new FakeRangePeer.Reply(path, FakeRangePeer.Ending.BATCH_DONE);
        };
    }

    private static List<String> batch(List<RangeTestBlock> blocks) {
        List<String> calls = new ArrayList<>(List.of("batchStarted"));
        blocks.forEach(b -> calls.add("block " + b.hash()));
        calls.add("batchDone");
        return calls;
    }

    @Test
    void anExternalStopHoldingTheServiceMonitorWhileBatchDoneWaitsForItDoesNotDeadlock() throws Exception {
        //yaci-store's shape: batchDone and an external stop both take the service's monitor (Codex 1)
        List<RangeTestBlock> c = WindowedRangeTest.chain(10);
        peer.select(c);
        Object service = new Object();
        CountDownLatch inBatchDone = new CountDownLatch(1);
        CountDownLatch batchDoneReturned = new CountDownLatch(1);
        listener.onCall = call -> {
            if (call.equals("batchDone")) {
                inBatchDone.countDown();
                synchronized (service) { //shutdownRangeSync: blocks while the external stop holds the monitor
                    sync.stop();
                }
                batchDoneReturned.countDown();
            }
        };
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                LeiosConfig.builder().oneConnection(true).securityParameter(3).windowBlocks(4).build());
        CountDownLatch serviceHeld = new CountDownLatch(1);
        CountDownLatch externalStopped = new CountDownLatch(1);
        Thread external = new Thread(() -> {
            synchronized (service) {
                serviceHeld.countDown();
                try {
                    inBatchDone.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    return;
                }
                sync.stop(); //the event loop is inside batchDone, holding the agent's and the client's monitors
                externalStopped.countDown();
            }
        }, "external-stop");
        sync.start(listener);
        external.start();
        serviceHeld.await();

        sync.fetch(c.get(0).point(), c.get(9).point());

        assertThat(externalStopped.await(10, TimeUnit.SECONDS)).as("the external stop returned").isTrue();
        assertThat(batchDoneReturned.await(10, TimeUnit.SECONDS)).as("batchDone returned").isTrue();
        assertThat(sync.isRunning()).isFalse();
    }

    @Test
    void aPrivateReplacementThatTakesTooLongIsPromotedToOneDisconnectAndTheRangeStillCompletes() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        wrongBlockAt9(c, FakeRangePeer.Ending.BATCH_DONE);
        CountDownLatch release = new CountDownLatch(1);
        peer.holdHandshake = release; //the fresh connection's handshake waits
        startClient(500);
        assertThat(listener.count("disconnect")).as("the first connection's start, as today").isEqualTo(1);

        client.fetch(c.get(0).point(), c.get(19).point());
        waitUntil(() -> listener.count("disconnect") == 2, 10_000); //promoted
        assertThat(client.isRunning()).as("running through the replacement").isTrue();
        release.countDown();
        waitUntil(listener::ended, 20_000);
        Thread.sleep(200);

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(listener.count("disconnect")).isEqualTo(2);
        assertThat(client.d4cRanges()).isEqualTo(1);
    }

    @Test
    void aStopBetweenD4csLastChecksAndItsDirectGrantWritesNoRequest() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        wrongBlockAt9(c, FakeRangePeer.Ending.BATCH_DONE);
        DeliveryQueue queue = new DeliveryQueue(listener, 32L << 20, 50);
        client = new WindowedRangeClient("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                RangeSettings.of(3, 4, 2L * 1024 * 1024),
                com.bloxbean.cardano.yaci.core.network.NodeClientConfig.builder()
                        .initialRetryDelayMs((int) RECONNECT_MILLIS).build(),
                new BlockFetchAgentListenerAdapter(queue), queue, () -> false,
                new StartConnection.Timings(StartConnection.Timings.DEFAULT.promotionMillis(),
                        HANDSHAKE_TIMEOUT_MILLIS));
        CountDownLatch atGrant = new CountDownLatch(1);
        client.beforeDirectGrant = () -> { //on the loop: the range passed its liveness checks, the grant follows
            queue.close(); //stop(), as SyncControl does it
            client.shutdown();
            atGrant.countDown();
        };
        client.start();

        client.fetch(c.get(0).point(), c.get(19).point());
        assertThat(atGrant.await(20, TimeUnit.SECONDS)).isTrue();
        waitUntil(() -> client.lifecycle().isTerminated(), 10_000);

        assertThat(peer.connections.get()).as("D4c's fresh connection was up").isEqualTo(2);
        assertThat(peer.received.stream().filter(r -> r.connection() == 2 && r.protocol() == 3))
                .as("no BlockFetch request on it").isEmpty();
    }

    @Test
    void aStopAfterAWindowsGrantEndsTheRangeWithNoCallbackAfterIt() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        assertNothingAfterAStopAt(WindowedRange.Request.WINDOW, stack -> true, c, RangeSettings.of(3, 4, 2L * 1024 * 1024));
    }

    @Test
    void aStopAfterD4csDirectGrantEndsTheRangeWithNoCallbackAfterIt() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        wrongBlockAt9(c, FakeRangePeer.Ending.BATCH_DONE);
        assertNothingAfterAStopAt(WindowedRange.Request.D4C, stack -> true, c, RangeSettings.of(3, 4, 2L * 1024 * 1024));
    }

    @Test
    void aStopAtTheHeaderRefillOfARollForwardEndsItWithoutAnException() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        assertNothingAfterAStopAt(WindowedRange.Request.HEADERS, //two headers in flight: rollForward refills the pipeline
                stack -> stack.stream().anyMatch(frame -> frame.getMethodName().equals("rollForward")), c,
                RangeSettings.of(3, 4, 2L * 1024 * 1024, 2, 2));
    }

    /**
     * Pauses the loop where a {@code what} request (from a call chain {@code where} accepts) is about to be submitted;
     * another thread stops the start meanwhile (closes its queue, retires its client) and returns. Then the loop goes
     * on. A request already handed to Netty may still be written (I-Stop); here the range is retired first, so: no
     * request is submitted from then on, no callback is delivered, and no exception reaches the channel.
     */
    private void assertNothingAfterAStopAt(WindowedRange.Request what,
                                           java.util.function.Predicate<List<StackTraceElement>> where,
                                           List<RangeTestBlock> c, RangeSettings settings) throws Exception {
        DeliveryQueue queue = new DeliveryQueue(listener, 32L << 20, 50);
        client = new WindowedRangeClient("127.0.0.1", peer.port(), FakeRangePeer.MAGIC, settings,
                com.bloxbean.cardano.yaci.core.network.NodeClientConfig.builder()
                        .initialRetryDelayMs((int) RECONNECT_MILLIS).build(),
                new BlockFetchAgentListenerAdapter(queue), queue, () -> false,
                new StartConnection.Timings(StartConnection.Timings.DEFAULT.promotionMillis(),
                        HANDSHAKE_TIMEOUT_MILLIS));
        AtomicBoolean fired = new AtomicBoolean();
        AtomicBoolean stopReturned = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger submittedAfterStop = new java.util.concurrent.atomic.AtomicInteger();
        List<Throwable> channelErrors = new java.util.concurrent.CopyOnWriteArrayList<>();
        AtomicReference<List<String>> callsAtStop = new AtomicReference<>();
        CountDownLatch stopped = new CountDownLatch(1);
        client.writeHook = (request, write) -> {
            Runnable counted = () -> {
                if (stopReturned.get())
                    submittedAfterStop.incrementAndGet();
                write.run();
            };
            if (request != what || !where.test(List.of(Thread.currentThread().getStackTrace()))
                    || !fired.compareAndSet(false, true))
                return counted;
            io.netty.channel.ChannelPipeline pipeline = client.lifecycle().current().channel().pipeline();
            pipeline.addLast(new io.netty.channel.ChannelInboundHandlerAdapter() {
                @Override
                public void exceptionCaught(io.netty.channel.ChannelHandlerContext ctx, Throwable cause) {
                    channelErrors.add(cause);
                }
            });
            Thread stopper = new Thread(() -> {
                queue.close(); //stop(), as SyncControl does it
                client.shutdown();
            });
            stopper.start();
            try {
                stopper.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!stopper.isAlive()) {
                callsAtStop.set(List.copyOf(listener.withoutDisconnects()));
                stopReturned.set(true);
                stopped.countDown();
            }
            return counted;
        };
        client.start();

        client.fetch(c.get(0).point(), c.get(19).point());
        assertThat(stopped.await(20, TimeUnit.SECONDS)).as("stop() returned while the loop was paused").isTrue();
        waitUntil(() -> client.lifecycle().isTerminated(), 10_000);
        Thread.sleep(300);

        assertThat(submittedAfterStop.get()).as("no range work started after stop()").isZero();
        assertThat(listener.withoutDisconnects()).as("no callback after stop()").isEqualTo(callsAtStop.get());
        assertThat(channelErrors).as("no exception from the transition that was refused").isEmpty();
    }

    @Test
    void aStopDuringAHeaderBatchCountsOnlyTheRequestNextSubmittedBeforeIt() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        DeliveryQueue queue = new DeliveryQueue(listener, 32L << 20, 50);
        client = windowedClient(queue, RangeSettings.of(3, 4, 2L * 1024 * 1024, 2, 2));
        java.util.concurrent.atomic.AtomicInteger offered = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger outstandingAtSecond =
                new java.util.concurrent.atomic.AtomicInteger(-1);
        CountDownLatch done = new CountDownLatch(1);
        client.writeHook = (request, write) -> {
            boolean refill = request == WindowedRange.Request.HEADERS && List.of(Thread.currentThread().getStackTrace()).stream()
                    .anyMatch(frame -> frame.getMethodName().equals("rollBackward"));
            if (!refill)
                return write;
            int n = offered.incrementAndGet();
            if (n == 1) //the first RequestNext of the refill batch: written, then the start is stopped
                return () -> {
                    write.run();
                    stopFromAnotherThread(queue);
                };
            if (n == 2) { //the second is offered after stop() returned: refused, and not counted
                outstandingAtSecond.set(client.lifecycle().current() != null
                        ? client.lifecycle().current().chainSync.getOutstanding() : -2);
                done.countDown();
            }
            return write;
        };
        client.start();

        client.fetch(c.get(0).point(), c.get(19).point());
        assertThat(done.await(20, TimeUnit.SECONDS)).as("a second RequestNext of the batch was offered").isTrue();
        waitUntil(() -> client.lifecycle().isTerminated(), 10_000);

        assertThat(outstandingAtSecond.get()).as("only the submitted RequestNext is outstanding").isEqualTo(1);
        assertThat(offered.get()).isEqualTo(2);
    }

    @Test
    void aWriteThatClosesTheConnectionInlineEndsTheTransitionAndTheRangeResumes() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        DeliveryQueue queue = new DeliveryQueue(listener, 32L << 20, 50);
        client = windowedClient(queue, RangeSettings.of(3, 4, 2L * 1024 * 1024, 2, 2));
        AtomicBoolean fired = new AtomicBoolean();
        List<Throwable> channelErrors = new java.util.concurrent.CopyOnWriteArrayList<>();
        client.writeHook = (request, write) -> {
            boolean refill = request == WindowedRange.Request.HEADERS && List.of(Thread.currentThread().getStackTrace()).stream()
                    .anyMatch(frame -> frame.getMethodName().equals("rollForward"));
            if (!refill || !fired.compareAndSet(false, true))
                return write;
            RangeLink link = client.lifecycle().current();
            link.channel().pipeline().addLast(new io.netty.channel.ChannelInboundHandlerAdapter() {
                @Override
                public void exceptionCaught(io.netty.channel.ChannelHandlerContext ctx, Throwable cause) {
                    channelErrors.add(cause);
                }
            });
            return () -> { //accepted, then the write fails and closes the connection inline, on the loop
                write.run();
                link.channel().close();
            };
        };
        client.start();

        client.fetch(c.get(0).point(), c.get(19).point());
        waitUntil(listener::ended, 20_000);
        Thread.sleep(200);

        assertThat(fired.get()).isTrue();
        assertThat(channelErrors).as("the transition did not go on over the cleared path").isEmpty();
        assertThat(listener.withoutDisconnects()).as("resumed on the reconnect").isEqualTo(batch(c));
        assertThat(peer.connections.get()).isEqualTo(2);
    }

    private WindowedRangeClient windowedClient(DeliveryQueue queue, RangeSettings settings) {
        return new WindowedRangeClient("127.0.0.1", peer.port(), FakeRangePeer.MAGIC, settings,
                com.bloxbean.cardano.yaci.core.network.NodeClientConfig.builder()
                        .initialRetryDelayMs((int) RECONNECT_MILLIS).build(),
                new BlockFetchAgentListenerAdapter(queue), queue, () -> false,
                new StartConnection.Timings(StartConnection.Timings.DEFAULT.promotionMillis(),
                        HANDSHAKE_TIMEOUT_MILLIS));
    }

    /** stop() as SyncControl does it, from another thread, returned before this one goes on. */
    private void stopFromAnotherThread(DeliveryQueue queue) {
        Thread stopper = new Thread(() -> {
            queue.close();
            client.shutdown();
        });
        stopper.start();
        try {
            stopper.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void replacementAcceptedAfterStopCannotSendKeepAliveOrPublishVersion() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        wrongBlockAt9(c, FakeRangePeer.Ending.BATCH_DONE);
        peer.silentHandshake.add(2);
        startClient(StartConnection.Timings.DEFAULT.promotionMillis());
        AcceptVersion first = client.getAcceptedVersion();

        client.fetch(c.get(0).point(), c.get(19).point());
        waitUntil(() -> peer.received.stream().anyMatch(r -> r.connection() == 2 && r.protocol() == 0), 10_000);
        RangeLink replacement = client.lifecycle().current();
        // The reply was already on the loop when stop posted its asynchronous close.
        replacement.channel().eventLoop().submit(() -> {
            client.shutdown();
            replacement.handshake.receiveResponse(replacement.channel(),
                    new AcceptVersion(15, new N2NVersionData(FakeRangePeer.MAGIC, false, 0, false)));
        }).sync();
        waitUntil(() -> client.lifecycle().isTerminated(), 10_000);

        assertThat(client.getAcceptedVersion()).isSameAs(first);
        assertThat(peer.received.stream().filter(r -> r.connection() == 2 && r.protocol() != 0)).isEmpty();
    }

    @Test
    void aStopDuringTheReplacementGapLeavesNoConnection() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        wrongBlockAt9(c, FakeRangePeer.Ending.BATCH_DONE);
        CountDownLatch release = new CountDownLatch(1);
        peer.holdHandshake = release;
        startClient(StartConnection.Timings.DEFAULT.promotionMillis());

        client.fetch(c.get(0).point(), c.get(19).point());
        waitUntil(() -> peer.connections.get() == 2, 10_000);
        assertThat(client.isRunning()).as("a private replacement keeps the start running (C11)").isTrue();
        List<String> before = List.copyOf(listener.calls);

        client.shutdown();
        assertThat(client.isRunning()).isFalse();
        release.countDown();
        waitUntil(() -> client.lifecycle().isTerminated(), 10_000); //the start's loop is gone with it

        assertThat(peer.connections.get()).as("no connection after the stop").isEqualTo(2);
        assertThat(peer.received.stream().filter(r -> r.connection() == 2 && r.protocol() != 0)).isEmpty();
        assertThat(listener.calls.subList(before.size(), listener.calls.size()))
                .allMatch(call -> call.equals("disconnect"));
    }

    @Test
    void aRefusedReplacementHandshakeIsRetriedAndStaysPrivate() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        wrongBlockAt9(c, FakeRangePeer.Ending.BATCH_DONE);
        peer.refuseHandshake.add(2);
        startClient(StartConnection.Timings.DEFAULT.promotionMillis());

        client.fetch(c.get(0).point(), c.get(19).point());
        waitUntil(listener::ended, 20_000);
        Thread.sleep(200);

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(peer.connections.get()).isEqualTo(3);
        assertThat(listener.count("disconnect")).as("only the first connection's start").isEqualTo(1);
    }

    @Test
    void d4cEntryRacingAPeerCloseOpensOneFreshConnection() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        wrongBlockAt9(c, FakeRangePeer.Ending.CLOSE); //the wrong block, then the peer closes too
        startClient(StartConnection.Timings.DEFAULT.promotionMillis());

        client.fetch(c.get(0).point(), c.get(19).point());
        waitUntil(listener::ended, 20_000);
        Thread.sleep(500);

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(peer.connections.get()).isEqualTo(2);
        assertThat(listener.count("disconnect")).as("the close was D4c's: private").isEqualTo(1);
    }

    @Test
    void aFetchWhileARangeIsInProgressFailsFastWithoutWaitingForTheCallback() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(10);
        peer.select(c);
        peer.delayRange = 4; //after the two anchors and the first window: the range stays in progress on the wire,
        peer.delayRangeMillis = 3_000; //else it can end there (FINISHING) and the fetch below is held, not refused
        CountDownLatch inOnBlock = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        listener.onCall = call -> {
            if (call.startsWith("block")) {
                inOnBlock.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS); //a listener blocked in a callback
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        startClient(StartConnection.Timings.DEFAULT.promotionMillis());
        client.fetch(c.get(0).point(), c.get(9).point());
        assertThat(inOnBlock.await(10, TimeUnit.SECONDS)).isTrue();

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                client.fetch(c.get(0).point(), c.get(9).point());
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        caller.start();
        caller.join(2_000);

        assertThat(caller.isAlive()).as("fetch() did not wait for the callback").isFalse();
        assertThat(failure.get()).isInstanceOf(IllegalStateException.class);
        listener.onCall = null;
        release.countDown();
        waitUntil(listener::ended, 20_000);
    }

    @Test
    void aSilentHandshakeTimesOutAndTheNextConnectionServes() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(10);
        peer.select(c);
        peer.silentHandshake.add(1);
        newClient(StartConnection.Timings.DEFAULT.promotionMillis(), 300);

        client.start(); //returns once connection 2's handshake was accepted
        client.fetch(c.get(0).point(), c.get(9).point());
        waitUntil(listener::ended, 20_000);

        assertThat(peer.connections.get()).isEqualTo(2);
        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
    }

    @Test
    void aStopWhileTheFirstHandshakeIsUnansweredEndsTheStartAndItsLoop() throws Exception {
        peer.select(WindowedRangeTest.chain(3));
        peer.silentHandshake.add(1);
        newClient(StartConnection.Timings.DEFAULT.promotionMillis(), HANDSHAKE_TIMEOUT_MILLIS);
        CountDownLatch started = new CountDownLatch(1);
        Thread starter = new Thread(() -> {
            client.start();
            started.countDown();
        });
        starter.start();
        waitUntil(() -> peer.received(0, 0).size() == 1, 10_000); //the link is up, its handshake unanswered

        client.shutdown();

        assertThat(started.await(5, TimeUnit.SECONDS)).as("start() returned").isTrue();
        waitUntil(() -> client.lifecycle().isTerminated(), 10_000);
        assertThat(peer.connections.get()).isEqualTo(1);
    }

    @Test
    void aPromotedDisconnectComesBeforeAnythingTheReplacementDelivers() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        wrongBlockAt9(c, FakeRangePeer.Ending.BATCH_DONE);
        CountDownLatch handshake = new CountDownLatch(1);
        peer.holdHandshake = handshake;
        CountDownLatch inPromoted = new CountDownLatch(1);
        CountDownLatch leavePromoted = new CountDownLatch(1);
        startClient(300);
        listener.onCall = call -> {
            if (call.equals("disconnect")) { //the promoted one: the first after the start's
                inPromoted.countDown();
                handshake.countDown(); //the replacement's handshake completes while this callback runs
                try {
                    leavePromoted.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        client.fetch(c.get(0).point(), c.get(19).point());
        assertThat(inPromoted.await(10, TimeUnit.SECONDS)).isTrue();
        int before = listener.calls.size();
        Thread.sleep(500); //the handshake reply has arrived by now; nothing may be delivered while we are inside
        assertThat(listener.calls).hasSize(before);
        listener.onCall = null;
        leavePromoted.countDown();
        waitUntil(listener::ended, 20_000);

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        int promoted = java.util.stream.IntStream.range(1, listener.calls.size())
                .filter(i -> listener.calls.get(i).equals("disconnect")).findFirst().orElse(-1);
        assertThat(promoted).isPositive();
        assertThat(listener.calls.subList(promoted, listener.calls.size()))
                .as("the replacement's blocks come after the promoted disconnect")
                .contains("block " + c.get(8).hash());
    }

    // ---- review round 3 ----

    private WindowedRangeClient client(com.bloxbean.cardano.yaci.core.network.NodeClientConfig config,
                                       long handshakeTimeoutMillis) {
        return windowedClient("127.0.0.1", peer.port(), config, listener,
                new StartConnection.Timings(15_000, handshakeTimeoutMillis), 32L << 20);
    }

    @Test
    void theStartUpNotificationRunsOnTheStartingThreadSoAMonitorItHoldsCannotDeadlock() throws Exception {
        //yaci-store holds its service monitor across restart(this); its onDisconnect takes the same monitor
        peer.select(WindowedRangeTest.chain(3));
        Object service = new Object();
        List<Thread> threads = new java.util.concurrent.CopyOnWriteArrayList<>();
        listener.onCall = call -> {
            if (call.equals("disconnect")) {
                synchronized (service) {
                    threads.add(Thread.currentThread());
                }
            }
        };
        sync = new BlockRangeSync("127.0.0.1", peer.port(), FakeRangePeer.MAGIC,
                LeiosConfig.builder().oneConnection(true).build());
        Thread starter = new Thread(() -> {
            synchronized (service) {
                sync.start(listener);
            }
        }, "starter");
        starter.start();
        starter.join(10_000);

        assertThat(starter.isAlive()).as("start() returned").isFalse();
        assertThat(sync.isRunning()).isTrue();
        assertThat(threads).containsExactly(starter);
    }

    @Test
    void theHandshakeTimeoutStartsAfterTheStartUpNotificationAndAStopThereSendsNoProposal() throws Exception {
        peer.select(WindowedRangeTest.chain(3));
        listener.onCall = call -> {
            if (call.equals("disconnect")) {
                try {
                    Thread.sleep(600); //longer than the handshake timeout
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        client = client(com.bloxbean.cardano.yaci.core.network.NodeClientConfig.defaultConfig(), 300);
        client.start();
        assertThat(client.isRunning()).isTrue();
        assertThat(peer.connections.get()).as("no timeout was charged for the callback").isEqualTo(1);
        client.shutdown();

        FakeRangePeer quiet = new FakeRangePeer();
        try {
            quiet.select(WindowedRangeTest.chain(3));
            RangeRecorder stopping = new RangeRecorder();
            WindowedRangeClient[] holder = new WindowedRangeClient[1];
            stopping.onCall = call -> {
                if (call.equals("disconnect"))
                    holder[0].shutdown(); //stopped from inside the start-up notification
            };
            holder[0] = windowedClient("127.0.0.1", quiet.port(),
                    com.bloxbean.cardano.yaci.core.network.NodeClientConfig.defaultConfig(), stopping,
                    StartConnection.Timings.DEFAULT, 32L << 20);
            holder[0].start(); //as SyncControl starts it
            waitUntil(() -> holder[0].lifecycle().isTerminated(), 10_000);
            assertThat(quiet.received(0, 0)).as("no version proposal after the stop").isEmpty();
        } finally {
            quiet.close();
        }
    }

    @Test
    void anInterruptedStartRetiresTheStartAndKeepsTheInterrupt() throws Exception {
        peer.select(WindowedRangeTest.chain(3));
        peer.silentHandshake.add(1);
        client = client(com.bloxbean.cardano.yaci.core.network.NodeClientConfig.defaultConfig(), 30_000);
        AtomicBoolean interruptKept = new AtomicBoolean();
        Thread starter = new Thread(() -> {
            client.start();
            interruptKept.set(Thread.currentThread().isInterrupted());
        });
        starter.start();
        waitUntil(() -> peer.received(0, 0).size() == 1, 10_000);
        starter.interrupt();
        starter.join(5_000);

        assertThat(starter.isAlive()).isFalse();
        assertThat(interruptKept.get()).isTrue();
        assertThat(client.isRunning()).isFalse();
        waitUntil(() -> client.lifecycle().isTerminated(), 10_000);
    }

    @Test
    void whenThePolicyGivesUpTheStartEndsAndTheFailureIsThrown() {
        var config = com.bloxbean.cardano.yaci.core.network.NodeClientConfig.builder()
                .maxRetryAttempts(1).initialRetryDelayMs(100).propagateStartupFailure(true).build();
        client = windowedClient("no-such-host.invalid", 3001, config, listener, StartConnection.Timings.DEFAULT,
                32L << 20);

        org.assertj.core.api.Assertions.assertThatThrownBy(client::start)
                .isInstanceOf(com.bloxbean.cardano.yaci.core.network.NodeClientException.class);
        assertThat(client.isRunning()).isFalse();
    }

    @Test
    void aLocalBindAddressInUseFallsBackToAnEphemeralPortWhenConfigured() throws Exception {
        peer.select(WindowedRangeTest.chain(3));
        try (java.net.ServerSocket taken = new java.net.ServerSocket(0, 1,
                java.net.InetAddress.getByName("127.0.0.1"))) {
            var config = com.bloxbean.cardano.yaci.core.network.NodeClientConfig.builder()
                    .localBindHost("127.0.0.1").localBindPort(taken.getLocalPort())
                    .localBindFallbackToEphemeral(true).build();
            client = client(config, 30_000);
            client.start();
            assertThat(client.isRunning()).isTrue();
            assertThat(peer.connections.get()).isEqualTo(1);
        }
    }

    @Test
    void aThrowingPromotedDisconnectGoesToErrorHandlingAndTheRangeCompletes() throws Exception {
        List<RangeTestBlock> c = WindowedRangeTest.chain(20);
        peer.select(c);
        wrongBlockAt9(c, FakeRangePeer.Ending.BATCH_DONE);
        CountDownLatch release = new CountDownLatch(1);
        peer.holdHandshake = release;
        startClient(300);
        listener.onCall = call -> {
            if (call.equals("disconnect")) {
                release.countDown();
                throw new IllegalStateException("onDisconnect failed");
            }
        };

        client.fetch(c.get(0).point(), c.get(19).point());
        waitUntil(listener::ended, 20_000);

        assertThat(listener.withoutDisconnects()).isEqualTo(batch(c));
        assertThat(listener.count("disconnect")).isEqualTo(2);
    }
}
