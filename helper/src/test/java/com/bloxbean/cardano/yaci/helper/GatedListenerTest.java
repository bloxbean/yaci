package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link GatedListener}: admission at the last step before the listener, and the gate (ADR 0018 D1, I-Stop, V5). */
class GatedListenerTest {
    private static final Block BLOCK = BlockSerializer.INSTANCE.deserialize(
            RangeTestBlock.babbage(7, 121, "99".repeat(32), 1000, 0).blockBytes());

    @Test
    void nothingNewBeginsOnceTheStartIsRetiredExceptItsDisconnectAndTheAdmittedBlocksParsingError() {
        RangeRecorder app = new RangeRecorder();
        AtomicBoolean retired = new AtomicBoolean();
        GatedListener gated = new GatedListener(app, retired);
        //stop() returns while the block's transactions are being mapped, before its final dispatch
        retired.set(true);
        gated.onBlock(Era.Babbage, BLOCK, List.of());
        gated.batchDone();
        gated.onParsingError(new BlockParseRuntimeException(7L, null, new IllegalStateException()));
        gated.onDisconnect();
        assertThat(app.calls).containsExactly("disconnect");

        //a block admitted before the stop, whose listener stopped the start and threw: its parse error is kept
        RangeRecorder throwing = new RangeRecorder();
        AtomicBoolean retiredByListener = new AtomicBoolean();
        throwing.throwOnBlock = BLOCK.getHeader().getHeaderBody().getBlockHash();
        throwing.onCall = call -> retiredByListener.set(true);
        GatedListener admitted = new GatedListener(throwing, retiredByListener);
        assertThatThrownBy(() -> admitted.onBlock(Era.Babbage, BLOCK, List.of()))
                .isInstanceOf(IllegalStateException.class);
        throwing.onCall = null;
        admitted.onParsingError(new BlockParseRuntimeException(7L, null, new IllegalStateException()));
        admitted.onParsingError(new BlockParseRuntimeException(8L, null, new IllegalStateException()));
        assertThat(throwing.calls).containsExactly("block " + BLOCK.getHeader().getHeaderBody().getBlockHash(),
                "parsingError");
    }

    @Test
    void startsSharingAListenerTakeTurnsButANestedOrStartUpCallbackPasses() throws Exception {
        RangeRecorder app = new RangeRecorder();
        GatedListener first = new GatedListener(app, new AtomicBoolean());
        GatedListener second = new GatedListener(app, new AtomicBoolean());
        CountDownLatch inFirst = new CountDownLatch(1);
        CountDownLatch leaveFirst = new CountDownLatch(1);
        app.onCall = call -> {
            if (call.equals("batchDone")) {
                second.onDisconnect(); //nested on the same thread: passes
                GatedListener.startingOnThisThread(second::batchStarted); //a start-up notification: passes
                inFirst.countDown();
                try {
                    leaveFirst.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        Thread firstLoop = new Thread(first::batchDone);
        firstLoop.start();
        assertThat(inFirst.await(10, TimeUnit.SECONDS)).isTrue();
        Thread secondLoop = new Thread(() -> second.intersactNotFound(null));
        secondLoop.start();
        secondLoop.join(300);
        assertThat(secondLoop.isAlive()).as("the other start waits for the running callback").isTrue();
        assertThat(app.calls).containsExactly("batchDone", "disconnect", "batchStarted");

        leaveFirst.countDown();
        firstLoop.join(5_000);
        secondLoop.join(5_000);
        assertThat(app.calls).containsExactly("batchDone", "disconnect", "batchStarted", "intersactNotFound");
    }
}
