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

/**
 * A side connection's dial refused or cancelled leaks nothing: no event loop group, no descriptor (ADR 0018 r20,
 * Fable F29, Codex F50). Lifted from Fable's round 5 probe.
 */
class SideDialLeakTest {
    private static long fds() {
        return ((com.sun.management.UnixOperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean())
                .getOpenFileDescriptorCount();
    }

    private static Block certifying(EbAnnouncementCache cache) throws Exception {
        Block certifying = BlockSerializer.INSTANCE.deserialize(FakeN2NPeer.fixture("block-10027.hex"));
        cache.put(certifying.getHeader().getHeaderBody().getPrevHash(), 204753,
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
        assertThat(fds() - before).as("no event loop group per refused dial").isLessThan(20);
        resolver.close();
    }

    @Test
    void aDialStoppedRightAfterItsAdmissionLeaksNothing() throws Exception {
        EbAnnouncementCache cache = new EbAnnouncementCache();
        Block certifying = certifying(cache);
        settle();
        long before = fds();
        for (int i = 0; i < 20; i++) {
            EndorserBlockResolver resolver = new EndorserBlockResolver(() -> new PeerAddress("127.0.0.1", 1),
                    () -> 42L, cache, null);
            CompletableFuture<Void> stop = new CompletableFuture<>();
            Object lock = new Object();
            AttemptDeadline deadline = new AttemptDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(10), stop,
                    lock);
            Thread worker = new Thread(() -> {
                try {
                    resolver.completeCounted(certifying, null, deadline);
                } catch (Exception e) {
                    //refused, cancelled or failed: all fine here
                }
            });
            worker.start();
            if (i % 2 == 0)
                Thread.sleep(1); //vary where the stop lands: before, during or after admission
            synchronized (lock) { //stop(): cancel under the admission lock, then close the source
                stop.complete(null);
            }
            resolver.close();
            worker.join(15_000);
        }
        settle();

        assertThat(fds() - before).as("Codex F50: a connect admitted before a stop is closed, nothing leaks")
                .isLessThan(20);
    }
}
