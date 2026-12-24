package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static com.bloxbean.cardano.yaci.helper.EndorserBlockResolverTest.waitUntil;

/**
 * A block whose preparation fails (here, mapping its transactions) on the queued path: no callback of it was admitted,
 * so its {@code onParsingError} is ordered like any callback, after the block before it returns, on the delivery
 * thread (ADR 0018 r18, Fable F21, Codex F34).
 */
class RangePreparationFailureTest {
    @Test
    void aPreparationFailureOnTheQueuedPathIsReportedInOrder() throws Exception {
        List<String> calls = new CopyOnWriteArrayList<>();
        CountDownLatch inFirst = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        BlockChainDataListener app = new BlockChainDataListener() {
            @Override
            public void onBlock(Era era, Block block, List<Transaction> txs) {
                calls.add("block " + block.getHeader().getHeaderBody().getBlockNumber() + " ENTER on "
                        + Thread.currentThread().getName());
                inFirst.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                calls.add("block " + block.getHeader().getHeaderBody().getBlockNumber() + " RETURN");
            }

            @Override
            public void onParsingError(BlockParseRuntimeException e) {
                calls.add("parsingError on " + Thread.currentThread().getName());
            }
        };
        WindowedRangeClient client = WindowedRangeLifecycleTest.windowedClient("127.0.0.1", 1,
                com.bloxbean.cardano.yaci.core.network.NodeClientConfig.defaultConfig(), app,
                StartConnection.Timings.DEFAULT, 32L << 20);
        Field f = WindowedRangeClient.class.getDeclaredField("delivery");
        f.setAccessible(true);
        RangeDelivery delivery = (RangeDelivery) f.get(client);
        RangePublisher publisher = new RangePublisher(delivery, () -> false, e -> calls.add("markerFailure " + e));

        byte[] b1 = RangeTestBlock.babbage(1, 10, "00".repeat(32), 1_000, 0).blockBytes();
        Block one = BlockSerializer.INSTANCE.deserialize(b1);
        byte[] b2 = RangeTestBlock.babbage(2, 20, one.getHeader().getHeaderBody().getBlockHash(), 1_000, 0)
                .blockBytes();
        Block two = BlockSerializer.INSTANCE.deserialize(b2).toBuilder().transactionBodies(null).build();

        publisher.publish(RangeBlock.of(one, b1));
        inFirst.await(10, TimeUnit.SECONDS); //block 1's callback is running on the delivery thread, and blocked
        Thread.currentThread().setName("PROTOCOL-LOOP-STANDIN");
        publisher.publish(RangeBlock.of(two, b2)); //mapping throws in the queued path
        Thread.sleep(200);
        assertThat(calls).as("nothing of block 2 while block 1's callback runs").hasSize(1);
        assertThat(calls.get(0)).startsWith("block 1 ENTER");
        release.countDown();
        waitUntil(() -> calls.size() == 3, 10_000);
        assertThat(calls.get(1)).isEqualTo("block 1 RETURN");
        assertThat(calls.get(2)).startsWith("parsingError on yaci-delivery");
        client.shutdown();
    }
}
