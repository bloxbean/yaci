package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.EbAnnouncement;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static com.bloxbean.cardano.yaci.helper.EndorserBlockResolverTest.waitUntil;

/**
 * A side connection's dial refused or cancelled leaks nothing: no event loop group, no descriptor (ADR 0018 r20,
 * Fable F29, Codex F50). Lifted from Fable's round 5 probe.
 */
class SideDialLeakTest {
    /** Open descriptors where the platform tells (Unix), else -1: a supplemental check only (Codex F64). */
    private static long fds() {
        return ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.UnixOperatingSystemMXBean
                unix ? unix.getOpenFileDescriptorCount() : -1;
    }

    private static Block certifying(EbAnnouncementCache cache) throws Exception {
        Block certifying = BlockSerializer.INSTANCE.deserialize(FakeN2NPeer.fixture("block-31396.hex"));
        cache.put(certifying.getHeader().getHeaderBody().getPrevHash(), 655205,
                EbAnnouncement.builder().hash("ab".repeat(32)).size(100).build());
        return certifying;
    }

    private static void settle() throws InterruptedException {
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(700);
        }
    }

    @Test
    void refusedDialsCreateNoSideConnection() throws Exception {
        EbAnnouncementCache cache = new EbAnnouncementCache();
        Block certifying = certifying(cache);
        EndorserBlockResolver resolver = new EndorserBlockResolver(() -> new PeerAddress("127.0.0.1", 1), () -> 42L,
                cache, null);
        settle();
        long before = fds();
        int refused = 0;
        for (int i = 0; i < 20; i++) {
            AttemptDeadline cancelled = new AttemptDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                    CompletableFuture.completedFuture(null));
            try {
                resolver.completeCounted(certifying, null, cancelled);
            } catch (CancellationException e) {
                refused++;
            }
        }
        settle();

        assertThat(refused).isEqualTo(20);
        assertThat(resolver.currentSide()).isNull();
        assertThat(resolver.sidesOpened()).as("Fable F29: nothing created for a refused dial").isZero();
        if (before >= 0)
            assertThat(fds() - before).as("no event loop group per refused dial").isLessThan(20);
        resolver.close();
    }

    @Test
    void aDialStoppedBetweenItsAdmissionAndItsConnectConnectsNothingAndLeaksNothing() throws Exception {
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 50,
                java.net.InetAddress.getByName("127.0.0.1"))) {
            java.util.concurrent.atomic.AtomicInteger accepted = new java.util.concurrent.atomic.AtomicInteger();
            Thread acceptor = new Thread(() -> { //any connect attempt shows here (Codex F68)
                while (!server.isClosed()) {
                    try {
                        server.accept().close();
                        accepted.incrementAndGet();
                    } catch (Exception e) {
                        return;
                    }
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();
            EbAnnouncementCache cache = new EbAnnouncementCache();
            Block certifying = certifying(cache);
            EndorserBlockResolver resolver = new EndorserBlockResolver(
                    () -> new PeerAddress("127.0.0.1", server.getLocalPort()), () -> 42L, cache, null);
            java.util.concurrent.CountDownLatch atGuard = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicReference<Thread> connector = new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<io.netty.channel.EventLoopGroup> group =
                    new java.util.concurrent.atomic.AtomicReference<>();
            resolver.beforeConnectorGuard = () -> { //the stock connector, admitted, before its guard
                connector.set(Thread.currentThread());
                try {
                    group.set(workerGroup(resolver.currentSide().client)); //captured at the barrier
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                atGuard.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            java.util.concurrent.CountDownLatch workerAtRetire = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch releaseWorker = new java.util.concurrent.CountDownLatch(1);
            resolver.beforeWorkerRetiresSide = () -> { //the handshake worker, held before it retires the side
                workerAtRetire.countDown();
                try {
                    releaseWorker.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            CompletableFuture<Void> stop = new CompletableFuture<>();
            Object lock = new Object();
            AttemptDeadline deadline = new AttemptDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(10), stop,
                    lock);
            Thread worker = new Thread(() -> {
                try {
                    resolver.completeCounted(certifying, null, deadline);
                } catch (Exception e) {
                    //cancelled: expected
                }
            });
            worker.start();
            assertThat(atGuard.await(10, TimeUnit.SECONDS)).as("the dial was admitted").isTrue();

            synchronized (lock) { //stop(): cancel under the admission lock
                stop.complete(null);
            }
            assertThat(workerAtRetire.await(10, TimeUnit.SECONDS)).as("the worker holds the side open").isTrue();
            release.countDown(); //the connector decides by its own guard, the side not yet retired by the worker
            connector.get().join(10_000);
            Thread.sleep(300);
            assertThat(connector.get().isAlive()).as("Codex F60/F61: the connector ended").isFalse();
            assertThat(accepted.get()).as("Codex F68/F73: it never entered client.start()").isZero();
            releaseWorker.countDown();
            worker.join(10_000);

            assertThat(worker.isAlive()).isFalse();
            assertThat(resolver.sidesOpened()).isEqualTo(1L);
            assertThat(group.get().awaitTermination(10, TimeUnit.SECONDS)).as("its event loop group terminated")
                    .isTrue();
            assertThat(resolver.currentSide()).as("retired: this side only").isNull();
            resolver.close();
        }
    }

    private static io.netty.channel.EventLoopGroup workerGroup(Object client) throws Exception {
        java.lang.reflect.Field field = com.bloxbean.cardano.yaci.core.network.NodeClient.class
                .getDeclaredField("workerGroup");
        field.setAccessible(true);
        return (io.netty.channel.EventLoopGroup) field.get(client);
    }
}
