package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;

/**
 * Where a range's published blocks and markers go (ADR 0018 D4 callbacks). The range decides what is published and
 * when; this decides how it reaches the listener.
 * <p>
 * {@link #synchronous} hands each call to the start's listener chain on the calling thread: the transaction mapping,
 * {@code CompleteBlockAssembler}, then the start's {@link DeliveryQueue}, which delivers to the application in order,
 * off the protocol loop (D2).
 */
interface RangeDelivery {
    void batchStarted();

    /** A block of the range, in chain order. A listener exception propagates to the caller. */
    void block(RangeBlock block);

    void parsingError(BlockParseRuntimeException e);

    /**
     * The listener threw for a block {@link #block} delivered: its {@code onParsingError}, part of that delivery. It
     * is not a new callback to admit, so a {@code stop()} from inside the failing callback does not drop it (I-Stop).
     */
    default void blockFailed(BlockParseRuntimeException e) {
        parsingError(e);
    }

    /** The range's last callback; {@code range} is the range it ends (terminal identity, D2). */
    void batchDone(Object range);

    void noBlockFound(Object range, Point from, Point to);

    /** A genuine connection loss (not a private replacement). */
    void disconnected();

    /** Today's delivery: each call goes straight to {@code target}, as {@code BlockfetchAgent} would call it. */
    static RangeDelivery synchronous(BlockfetchAgentListener target) {
        return new RangeDelivery() {
            @Override
            public void batchStarted() {
                target.batchStarted();
            }

            @Override
            public void block(RangeBlock block) {
                block.deliverTo(target);
            }

            @Override
            public void parsingError(BlockParseRuntimeException e) {
                target.onParsingError(e);
            }

            @Override
            public void batchDone(Object range) {
                target.batchDone();
            }

            @Override
            public void noBlockFound(Object range, Point from, Point to) {
                target.noBlockFound(from, to);
            }

            @Override
            public void disconnected() {
                target.onDisconnect();
            }
        };
    }
}
