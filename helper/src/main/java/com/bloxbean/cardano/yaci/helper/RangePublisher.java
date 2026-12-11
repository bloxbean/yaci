package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import lombok.extern.slf4j.Slf4j;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * What one {@code fetch(from, to)} has published (ADR 0018 D4 callbacks, D2 exactly once), in front of
 * {@link RangeDelivery}:
 * <ul>
 *   <li>{@code batchStarted} once per range, immediately before its first published block, or at D4c's wire
 *       {@code StartBatch} if nothing was published before (V1: never repeated). A marker's exception goes to the
 *       connection's channel error handling, as today; it never becomes a block's {@code onParsingError} (D1).</li>
 *   <li>A listener exception on a block, checked or not, becomes that block's {@code onParsingError}, in its place,
 *       with the block's
 *       bytes, as {@code BlockfetchAgent} reports it today. It is delivered even if the start was retired from
 *       inside the failing callback (I-Stop keeps that one callback), and exactly once.</li>
 *   <li>The resume position: the last block queued for delivery ({@link DeliveryQueue}). Queued blocks are
 *       delivered across a reconnect, so the range goes on after it: no block is fetched or delivered twice.</li>
 *   <li>The seam: a request that starts at a block already delivered repeats it; that one block is dropped by its
 *       exact hash before it reaches {@code CompleteBlockAssembler}.</li>
 *   <li>Nothing else is published once the start is retired.</li>
 * </ul>
 */
@Slf4j
final class RangePublisher {
    private final RangeDelivery delivery;
    private final BooleanSupplier retired;
    private final Consumer<Exception> markerFailure;
    private boolean batchStarted;
    private RangeHeader lastQueued;
    private String seamHash;

    /**
     * @param retired       true once the start is retired or halted (read on every call)
     * @param markerFailure where a marker's exception goes: the connection's channel error handling
     */
    RangePublisher(RangeDelivery delivery, BooleanSupplier retired, Consumer<Exception> markerFailure) {
        this.delivery = delivery;
        this.retired = retired;
        this.markerFailure = markerFailure;
    }

    boolean isRetired() {
        return retired.getAsBoolean();
    }

    /** The resume position: the last block queued for delivery, or null if none. */
    RangeHeader lastQueued() {
        return lastQueued;
    }

    /** The next request starts at {@link #lastQueued()}: its first block, if that one, is dropped. */
    void armSeam() {
        seamHash = lastQueued != null ? lastQueued.hash() : null;
    }

    void exposeBatchStarted() {
        if (batchStarted || retired.getAsBoolean())
            return;
        batchStarted = true;
        try {
            delivery.batchStarted();
        } catch (Exception e) {
            markerFailure.accept(e);
        }
    }

    /** Publishes one block of the range; a listener exception becomes its {@code onParsingError}, never thrown. */
    void publish(RangeBlock block) {
        if (retired.getAsBoolean())
            return;
        String seam = seamHash;
        seamHash = null;
        if (seam != null && seam.equals(block.header().hash()))
            return; //the repeated first block of a continuation request
        exposeBatchStarted();
        if (retired.getAsBoolean())
            return; //stopped from inside batchStarted
        lastQueued = block.header(); //a continuation never delivers it again, also if it fails below
        try {
            delivery.block(block); //with its bytes: kept for its onParsingError
        } catch (DeliveryQueue.AdmittedBlockFailure e) { //its listener threw, inside the admitted delivery (D4c)
            log.error("Error in delivering block {}", block.header().point(), e.listenerException());
            try {
                delivery.blockFailed(block.parsingError(e.listenerException())); //part of that block: passes a stop inside it
            } catch (Exception again) {
                markerFailure.accept(again);
            }
        } catch (Exception e) { //preparing it failed (checked too): no callback of it was admitted
            log.error("Error in preparing block {}", block.header().point(), e);
            try {
                delivery.parsingError(block.parsingError(e)); //ordered, admitted as any callback
            } catch (Exception again) {
                markerFailure.accept(again);
            }
        }
    }

    /** A block that failed to parse, on today's path (D4c): reported in its place, as today. */
    void parsingError(BlockParseRuntimeException e) {
        if (!retired.getAsBoolean())
            delivery.parsingError(e);
    }

    /** The range's last callback; {@code range} is the range it ends (the start's next fetch is admitted by it). */
    void batchDone(Object range) {
        if (!retired.getAsBoolean())
            delivery.batchDone(range);
    }

    void noBlockFound(Object range, Point from, Point to) {
        if (!retired.getAsBoolean())
            delivery.noBlockFound(range, from, to);
    }
}
