package com.bloxbean.cardano.yaci.core.protocol;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;

/**
 * Why this side closed a connection, kept on the channel itself (ADR 0018 D3, V6): an agent that closes the connection
 * marks it first, so its owner can tell a local close from the peer's, whichever agent closed it and however soon
 * the next connection replaces it.
 */
public final class LocalClose {
    private static final AttributeKey<String> CAUSE = AttributeKey.valueOf("yaci.localCloseCause");

    private LocalClose() {
    }

    /** Records that this side closes {@code channel}, and why; the first cause is kept. */
    public static void mark(Channel channel, String cause) {
        if (channel != null)
            channel.attr(CAUSE).setIfAbsent(cause);
    }

    /** Why this side closed {@code channel}, or null if it did not (a peer's close, or still open). */
    public static String causeOf(Channel channel) {
        return channel != null ? channel.attr(CAUSE).get() : null;
    }
}
