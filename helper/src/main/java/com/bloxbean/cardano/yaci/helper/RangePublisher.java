package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;

/**
 * What one {@code fetch(from, to)} has published (ADR 0018 D4 callbacks, D2 exactly once), in front of
 * {@link RangeDelivery}:
 * <ul>
 *   <li>{@code batchStarted} once per range, immediately before its first published block, or at D4c's wire
 *       {@code StartBatch} if nothing was published before (V1: never repeated).</li>
 *   <li>The resume position: the last block whose delivery returned. A block whose listener threw does not move
 *       it, as {@code BlockfetchAgent}'s cursor today.</li>
 *   <li>The seam: a request that starts at a block already delivered repeats it; that one block is dropped by its
 *       exact hash before it reaches {@code CompleteBlockAssembler}.</li>
 *   <li>Nothing is published once the range is stopped.</li>
 * </ul>
 */
final class RangePublisher {
    private final RangeDelivery delivery;
    private boolean batchStarted;
    private RangeHeader lastDelivered;
    private String seamHash;
    private boolean listenerFailed;
    private volatile boolean stopped;

    RangePublisher(RangeDelivery delivery) {
        this.delivery = delivery;
    }

    /** The resume position: the last block delivered, or null if none. */
    RangeHeader lastDelivered() {
        return lastDelivered;
    }

    /** The next request starts at {@link #lastDelivered()}: its first block, if that one, is dropped. */
    void armSeam() {
        seamHash = lastDelivered != null ? lastDelivered.hash() : null;
    }

    void exposeBatchStarted() {
        if (batchStarted || stopped)
            return;
        batchStarted = true;
        delivery.batchStarted();
    }

    /**
     * Publishes one block of the range. A listener exception propagates, so {@code BlockfetchAgent} turns it into
     * {@code onParsingError} with the block's bytes, as today; {@link #takeListenerFailure()} then tells the
     * range that this parse error is the listener's.
     */
    void publish(RangeBlock block) {
        if (stopped)
            return;
        String seam = seamHash;
        seamHash = null;
        if (seam != null && seam.equals(block.header().hash()))
            return; //the repeated first block of a continuation request
        listenerFailed = true;
        exposeBatchStarted();
        delivery.block(block);
        listenerFailed = false;
        lastDelivered = block.header();
    }

    /** @return true, once, if the last {@link #publish} threw from the listener */
    boolean takeListenerFailure() {
        boolean failed = listenerFailed;
        listenerFailed = false;
        return failed;
    }

    void parsingError(BlockParseRuntimeException e) {
        if (!stopped)
            delivery.parsingError(e);
    }

    void batchDone() {
        if (!stopped)
            delivery.batchDone();
    }

    void noBlockFound(Point from, Point to) {
        if (!stopped)
            delivery.noBlockFound(from, to);
    }

    void stop() {
        stopped = true;
    }
}
