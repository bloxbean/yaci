package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static com.bloxbean.cardano.yaci.helper.EndorserBlockResolverTest.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PeerLeiosDeliveryTest {
    private FakeRangePeer peer;
    private PeerClient client;
    private RangeTestBlock prior;
    private RangeTestBlock first;
    private RangeTestBlock last;
    private BlockHeader parent;
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private volatile EndorserBlockUnavailableEvent unavailable;
    private volatile byte[] ranking;
    private volatile byte[] refs;
    private volatile List<byte[]> txs;

    @BeforeEach
    void setup() throws Exception {
        prior = RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31395.hex"));
        parent = BlockSerializer.INSTANCE.deserialize(prior.blockBytes()).getHeader();
        first = RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31396.hex"));
        last = RangeTestBlock.fromBlockBytes(FakeN2NPeer.fixture("block-31397.hex"));
        peer = new FakeRangePeer();
        peer.select(List.of(prior, first, last));
        peer.acceptV16 = true;
        peer.leiosBlockReply = FakeN2NPeer.fixture("msg-leios-block-d0a14566.hex");
        peer.leiosTxsReply = FakeN2NPeer.fixture("msg-leios-block-txs-d0a14566.hex");
        client = new PeerClient("127.0.0.1", peer.port(), prior.point(),
                N2NVersionTableConstant.forLeiosFetch(FakeRangePeer.MAGIC),
                NodeClientConfig.builder().autoReconnect(false).maxRetryAttempts(0).build());
    }

    private void connect() throws Exception {
        client.connect(new BlockChainDataListener() {
            @Override public Function<String, BlockHeader> leiosParentLookup() { return hash -> parent; }
            @Override public void onCertifiedBlock(Block block, List<Transaction> mapped, byte[] rb,
                                                   byte[] references, List<byte[]> endorsed) {
                ranking = rb;
                refs = references;
                txs = endorsed;
                calls.add("certified " + mapped.size());
            }
            @Override public void onBlock(Era era, Block block, List<Transaction> mapped) {
                calls.add("regular " + mapped.size());
            }
            @Override public void onRollback(Point point) { calls.add("rollback"); }
            @Override public void onEndorserBlockUnavailable(EndorserBlockUnavailableEvent event) {
                unavailable = event;
                calls.add(event.getOutcome().name());
            }
            @Override public void batchDone() { calls.add("done"); }
            @Override public void onDisconnect() { calls.add("disconnected"); }
        }, null);
    }

    @AfterEach
    void stop() throws Exception {
        try {
            client.stop();
        } finally {
            peer.close();
        }
    }

    @Test
    void plainPeerStopCanBeRepeatedInsideDisconnect() throws Exception {
        peer.acceptV16 = false;
        var armed = new AtomicBoolean();
        client.connect(new BlockChainDataListener() {
            @Override public void onDisconnect() {
                if (armed.compareAndSet(true, false)) {
                    client.stop();
                    calls.add("callback returned");
                }
            }
        }, null);
        armed.set(true);
        Thread stopper = Thread.ofPlatform().daemon().start(client::stop);
        stopper.join(5000);
        assertThat(stopper.isAlive()).isFalse();
        waitUntil(() -> calls.contains("callback returned"), 5000);
        assertThat(client.isRunning()).isFalse();
    }

    @Test
    void concurrentStopWhileRollbackOwnsTheChainSyncAgentDoesNotDeadlock() throws Exception {
        CountDownLatch inRollback = new CountDownLatch(1);
        CountDownLatch disposing = new CountDownLatch(1);
        client.connect(new BlockChainDataListener() {
            @Override public Function<String, BlockHeader> leiosParentLookup() { return hash -> parent; }
            @Override public void onRollback(Point point) {
                inRollback.countDown();
                try {
                    if (!disposing.await(5, TimeUnit.SECONDS)) return;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                client.stop();
                calls.add("rollback returned");
            }
        }, null);

        var original = ClientRetirement.beforeShutdown;
        Thread stopper = Thread.ofPlatform().daemon().unstarted(client::stop);
        try {
            ClientRetirement.beforeShutdown = owner -> {
                if (Thread.currentThread() == stopper) disposing.countDown();
            };
            client.startHeaderSync(prior.point());
            assertThat(inRollback.await(5, TimeUnit.SECONDS)).isTrue();
            stopper.start();
            stopper.join(5000);
            assertThat(stopper.isAlive()).isFalse();
            assertThat(calls).containsExactly("rollback returned");
        } finally {
            disposing.countDown();
            ClientRetirement.beforeShutdown = original;
        }
    }

    @Test
    void listenerErrorDropsTheTailAndCompletionAndAllowsReentrantStop() throws Exception {
        client.connect(new BlockChainDataListener() {
            @Override public Function<String, BlockHeader> leiosParentLookup() { return hash -> parent; }
            @Override public void onBlock(Era era, Block block, List<Transaction> mapped) {
                calls.add("block " + mapped.size());
                throw new AssertionError("listener failed");
            }
            @Override public void batchDone() { calls.add("done"); }
            @Override public void onDisconnect() {
                client.stop();
                calls.add("disconnected");
            }
        }, null);
        client.fetch(first.point(), last.point());
        waitUntil(() -> calls.contains("disconnected"), 5000);
        assertThat(calls).containsExactly("block 236", "disconnected");
        assertThat(client.isRunning()).isFalse();
    }

    @Test
    void v15OversizedTxWindowClosesTheSocketWithoutAnEmptyReply() throws Exception {
        peer.acceptV16 = false;
        connect();
        client.enableTxSubmission(); // FakeRangePeer requests 64 IDs on Init
        waitUntil(() -> calls.contains("disconnected"), 5000);
        waitUntil(() -> !client.isRunning(), 5000);
        client.submitTxBytes("ab".repeat(32), HexUtil.decodeHexString("84a0a0f6f5"), TxBodyType.CONWAY);
        assertThat(peer.received(4, 6)).hasSize(1);
        assertThat(peer.received(4, 1)).isEmpty();
    }

    @Test
    void deliversOnlyCompleteBlocksOnOneSocket() throws Exception {
        connect();
        client.enableTxSubmission();
        client.submitTxBytes("ab".repeat(32), HexUtil.decodeHexString("84a0a0f6f5"), TxBodyType.DIJKSTRA);
        client.fetch(first.point(), last.point());
        waitUntil(() -> calls.contains("done"), 10000);
        assertThat(calls).containsExactly("certified 236", "regular 68", "done");
        assertThat(ranking).isEqualTo(first.blockBytes());
        assertThat(HexUtil.encodeHexString(RawEbReferences.of(refs).hash())).isEqualTo(EndorserBlockResolverTest.EB);
        assertThat(txs).hasSize(236);
        assertThat(peer.connections.get()).isOne();
        assertThat(peer.received(19, 1)).hasSize(1);
        waitUntil(() -> !peer.received(4, 3).isEmpty(), 5000);
        assertThat(HexUtil.encodeHexString(peer.received(4, 1).get(0).payload()))
                .isEqualTo("82019f8282075820" + "ab".repeat(32) + "05ff");
        assertThat(HexUtil.encodeHexString(peer.received(4, 3).get(0).payload()))
                .isEqualTo("82039f8207d8184584a0a0f6f5ff");
    }

    @Test
    void doesNotRetryVersionMismatch() throws Exception {
        peer.refuseHandshake.add(1);
        connect();
        assertThat(client.getProtocolVersion()).isEmpty();
        assertThat(peer.connections.get()).isOne();
        assertThat(peer.ranges.get()).isZero();
    }

    @Test
    void headerOnlyObserverAlsoRetriesAnUndecodableV16Offer() {
        peer.undecodableV16 = true;
        client.connect(new BlockChainDataListener() {}, null);
        assertThat(client.getProtocolVersion().orElseThrow().getVersionNumber()).isEqualTo(15);
        assertThat(peer.connections.get()).isEqualTo(2);
        assertThat(peer.received(19, 1)).isEmpty();
    }

    @Test
    void retriesAnUndecodableV16OfferOnAFreshSocket() throws Exception {
        peer.undecodableV16 = true;
        connect();
        assertThat(client.getProtocolVersion().orElseThrow().getVersionNumber()).isEqualTo(15);
        client.fetch(last.point(), last.point());
        waitUntil(() -> calls.contains("done"), 5000);
        assertThat(calls).containsExactly("regular 68", "done");
        assertThat(peer.connections.get()).isEqualTo(2);
        assertThat(peer.received(19, 1)).isEmpty();
    }

    @Test
    void v15DeliversOrdinaryBlocksWithoutLeiosFetch() throws Exception {
        peer.acceptV16 = false;
        connect();
        client.fetch(last.point(), last.point());
        waitUntil(() -> calls.contains("done"), 5000);
        assertThat(calls).containsExactly("regular 68", "done");
        assertThat(peer.connections.get()).isOne();
        assertThat(peer.received(19, 1)).isEmpty();
    }

    @Test
    void v15CertificateClosesTheRangeBeforeAnyLeiosRequestOrTailDelivery() throws Exception {
        peer.acceptV16 = false;
        connect();
        client.fetch(first.point(), last.point());
        waitUntil(() -> !client.isRunning(), 5000);
        assertThat(peer.ranges.get()).isOne();
        assertThat(peer.received(19, 1)).isEmpty();
        waitUntil(() -> calls.contains("disconnected"), 5000);
        assertThat(calls).containsExactly("SYNC_HALTED", "disconnected");
        assertThat(unavailable.getReason()).contains("V16", "V15");
        assertThat(unavailable.getCertifyingBlockHash()).isEqualTo(first.hash());
        assertThat(unavailable.getAttempt()).isOne();
    }

    @Test
    void wrongParentCannotReleaseTheTailOfTheRange() throws Exception {
        parent = BlockSerializer.INSTANCE.deserialize(last.blockBytes()).getHeader();
        connect();
        client.fetch(first.point(), last.point());
        waitUntil(() -> !client.isRunning(), 5000);
        assertThat(peer.received(19, 1)).isEmpty();
        assertThat(calls).doesNotContain("regular 68", "done");
    }

    @Test
    void stalledFrontIsCancelledOnStop() throws Exception {
        peer.leiosBlockReply = null;
        connect();
        client.fetch(first.point(), last.point());
        waitUntil(() -> !peer.received(19, 1).isEmpty(), 5000);
        assertThatThrownBy(() -> client.fetch(last.point(), last.point())).hasMessageContaining("in progress");
        client.stop();
        assertThat(calls).doesNotContain("certified 236", "regular 68", "done");
    }

    @Test
    void disconnectWhileResolvingDoesNotReleaseSuccess() throws Exception {
        peer.closeOnLeiosFetch = ignored -> true;
        connect();
        client.fetch(first.point(), last.point());
        waitUntil(() -> calls.contains("disconnected"), 5000);
        assertThat(calls).doesNotContain("regular 68", "done");
    }

    @Test
    void rollbackCancelsAnOutstandingRange() throws Exception {
        peer.leiosBlockReply = null;
        connect();
        client.fetch(first.point(), last.point());
        waitUntil(() -> !peer.received(19, 1).isEmpty(), 5000);
        client.startHeaderSync(prior.point());
        waitUntil(() -> calls.contains("rollback") && !client.isRunning(), 5000);
        assertThat(calls).doesNotContain("certified 236", "regular 68", "done");
    }

    @Test
    void corruptedTransactionsExhaustTheAttemptBudgetWithoutDeliveringTheTail() throws Exception {
        peer.leiosTxsReply = new byte[]{(byte) 0x82, 4, (byte) 0x80};
        connect();
        client.fetch(first.point(), last.point());
        waitUntil(() -> calls.contains("SYNC_HALTED"), 10000);
        assertThat(calls).filteredOn(c -> !c.equals("disconnected"))
                .containsExactly("RETRYING", "RETRYING", "SYNC_HALTED");
        assertThat(peer.received(19, 1)).hasSize(3);
    }
}
