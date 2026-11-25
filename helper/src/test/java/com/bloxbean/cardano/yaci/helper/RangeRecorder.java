package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.byron.ByronBlockHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import com.bloxbean.cardano.yaci.helper.model.Transaction;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Records every callback a range listener receives, as one line each: {@code batchStarted}, {@code block <hash>},
 * {@code byron <hash>}, {@code boundary <hash>}, {@code batchDone}, {@code noBlockFound <from> <to>} (slots),
 * {@code disconnect}, {@code parsingError}, and any ChainSync callback (which a range must never send).
 */
final class RangeRecorder implements BlockChainDataListener {
    final List<String> calls = new CopyOnWriteArrayList<>();
    volatile Consumer<String> onCall;
    volatile String throwOnBlock;

    private void record(String call) {
        calls.add(call);
        Consumer<String> hook = onCall;
        if (hook != null)
            hook.accept(call);
    }

    /** The calls without the {@code disconnect}s that each connection start reports, as today. */
    List<String> withoutDisconnects() {
        return calls.stream().filter(c -> !c.equals("disconnect")).toList();
    }

    long count(String call) {
        return calls.stream().filter(call::equals).count();
    }

    boolean ended() {
        return calls.stream().anyMatch(c -> c.equals("batchDone") || c.startsWith("noBlockFound"));
    }

    @Override
    public void onBlock(Era era, Block block, List<Transaction> transactions) {
        String hash = block.getHeader().getHeaderBody().getBlockHash();
        record("block " + hash);
        if (hash.equals(throwOnBlock))
            throw new IllegalStateException("listener failure");
    }

    @Override
    public void onByronBlock(ByronMainBlock byronBlock) {
        record("byron " + byronBlock.getHeader().getBlockHash());
    }

    @Override
    public void onByronEbBlock(ByronEbBlock byronEbBlock) {
        record("boundary " + byronEbBlock.getHeader().getBlockHash());
    }

    @Override
    public void batchStarted() {
        record("batchStarted");
    }

    @Override
    public void batchDone() {
        record("batchDone");
    }

    @Override
    public void noBlockFound(Point from, Point to) {
        record("noBlockFound " + from.getSlot() + " " + to.getSlot());
    }

    @Override
    public void onDisconnect() {
        record("disconnect");
    }

    @Override
    public void onParsingError(BlockParseRuntimeException e) {
        record("parsingError");
    }

    @Override
    public void onRollback(Point point) {
        record("onRollback");
    }

    @Override
    public void intersactFound(Tip tip, Point point) {
        record("intersactFound");
    }

    @Override
    public void intersactNotFound(Tip tip) {
        record("intersactNotFound");
    }

    @Override
    public void rollforward(Tip tip, BlockHeader blockHeader, byte[] bytes) {
        record("rollforward");
    }

    @Override
    public void rollforwardByronEra(Tip tip, ByronBlockHead byronBlockHead, byte[] bytes) {
        record("rollforward");
    }

    @Override
    public void rollforwardByronEra(Tip tip, ByronEbHead byronEbHead, byte[] bytes) {
        record("rollforward");
    }
}
