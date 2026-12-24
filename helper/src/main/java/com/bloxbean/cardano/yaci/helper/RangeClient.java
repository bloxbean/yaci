package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.helper.api.Fetcher;

/**
 * The client of one {@link BlockRangeSync} start: today's {@link BlockFetcher} ({@link #of}), or the windowed client
 * of {@link LeiosConfig#isOneConnection()} ({@link WindowedRangeClient}).
 */
interface RangeClient extends Fetcher<Block> {
    void fetch(Point from, Point to);

    /** The address the start's connection reached, else its configured one (side connections dial it). */
    PeerAddress mainPeer();

    /** The version the current connection's handshake accepted, or null. */
    AcceptVersion getAcceptedVersion();

    void sendKeepAliveMessage(int cookie);

    int getLastKeepAliveResponseCookie();

    long getLastKeepAliveResponseTime();

    /** Today's client, unchanged: every call goes to {@code fetcher}. */
    static RangeClient of(BlockFetcher fetcher) {
        return new RangeClient() {
            @Override
            public void start(java.util.function.Consumer<Block> receiver) {
                fetcher.start(receiver);
            }

            @Override
            public void shutdown() {
                fetcher.shutdown();
            }

            @Override
            public boolean isRunning() {
                return fetcher.isRunning();
            }

            @Override
            public void fetch(Point from, Point to) {
                fetcher.fetch(from, to);
            }

            @Override
            public PeerAddress mainPeer() {
                return fetcher.mainPeer();
            }

            @Override
            public AcceptVersion getAcceptedVersion() {
                return fetcher.getAcceptedVersion();
            }

            @Override
            public void sendKeepAliveMessage(int cookie) {
                fetcher.sendKeepAliveMessage(cookie);
            }

            @Override
            public int getLastKeepAliveResponseCookie() {
                return fetcher.getLastKeepAliveResponseCookie();
            }

            @Override
            public long getLastKeepAliveResponseTime() {
                return fetcher.getLastKeepAliveResponseTime();
            }
        };
    }
}
