package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.bloxbean.cardano.yaci.helper.EndorserBlockResolverTest.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

class N2NPeerFetcherTest {
    @Test
    void independentBodyFetchDoesNotReplenishOutstandingHeaderRequests() throws Exception {
        var prior = RangeTestBlock.babbage(7, 121, "99".repeat(32), 1000, 0);
        var next = RangeTestBlock.babbage(8, 124, prior.hash(), 1000, 0);
        try (var peer = new FakeRangePeer()) {
            peer.select(List.of(prior, next));
            peer.delayRollForwardUntilRange = true;
            var fetcher = new N2NPeerFetcher("127.0.0.1", peer.port(), prior.point(), FakeRangePeer.MAGIC,
                    NodeClientConfig.builder().autoReconnect(false).maxRetryAttempts(0).build());
            try {
                fetcher.pauseChainSync();
                fetcher.start(null);
                fetcher.startChainSyncOnly(prior.point(), true);
                fetcher.resumeChainSync();
                // A full window of 100 requests plus the replacement for the initial rollback.
                waitUntil(() -> peer.received(2, 0).size() == 101, 5000);
                fetcher.fetch(prior.point(), prior.point());
                waitUntil(() -> peer.received(2, 0).size() >= 102, 5000);
                // A round trip on the same connection fences any additional messages from the callback.
                fetcher.sendKeepAliveMessage(4321);
                waitUntil(() -> fetcher.getLastKeepAliveResponseCookie() == 4321, 5000);
                assertThat(peer.received(2, 0)).hasSize(102);
            } finally {
                fetcher.shutdown();
            }
        }
    }
}
