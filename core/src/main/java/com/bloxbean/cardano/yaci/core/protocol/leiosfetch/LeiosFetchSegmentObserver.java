package com.bloxbean.cardano.yaci.core.protocol.leiosfetch;

import io.netty.channel.Channel;

/**
 * Told by the connection's mux decoder of each non-empty LeiosFetch segment received from the responder, before the
 * segment completes a message: a reply arriving slowly still shows progress.
 */
public interface LeiosFetchSegmentObserver {
    /** @param channel the connection the segment arrived on */
    void segmentReceived(Channel channel);
}
