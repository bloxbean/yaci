package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.helper.model.Transaction;

import java.util.List;

/**
 * A certifying block in a windowed start's delivery queue, waiting for its endorser block (ADR 0018 D2). It is the
 * logical block: its deadline, attempts and outcome belong to it, not to a connection, so they survive reconnects
 * and replacements, and its bytes as received stay with it for a skip-mode delivery.
 * <p>
 * Its outcome is decided once, by {@link DeliveryQueue}'s commit rule, under the queue's lock: {@code READY} (its EB
 * arrived in time), {@code SKIPPED} or {@code HALTED} (the budget ran out at the front), or {@code CANCELLED} (the
 * start was stopped). The fetch state below it is {@link WaitingBlocks}', on the start's loop.
 */
final class WaitingBlock {
    enum State {WAITING, READY, SKIPPED, HALTED, CANCELLED}

    final Era era;
    final Block block;
    final List<Transaction> transactions;
    /** The 45 s budget, started when the block reaches the front. */
    final long budgetNanos;

    // ---- the queue's, under its lock ----
    volatile State state = State.WAITING;
    /** Its bytes as received: the queue charges them (D5), and a skip or a listener exception delivers them. */
    byte[] bytes;
    boolean atFront;
    long deadlineNanos;
    Block complete;
    List<Transaction> completeTransactions;
    /** The EB transaction bytes its entry holds once complete (D5: they move from the fetch's credit to it). */
    long endorserBlockBytes;

    // ---- WaitingBlocks', on the start's loop ----
    /** The attempt in progress, or null: a late result of another one is ignored. */
    Object attempt;
    /** The attempt in progress was started ahead of the front: a failure of it is internal (ADR 0017 D4). */
    boolean attemptAhead;
    /** Attempts counted at the front, as {@code CompleteBlockAssembler} counts them. */
    int attempts;
    String lastReason = "the budget ran out";
    /** The front's attempt waits for an accepted connection. */
    boolean awaitingConnection;
    /** Its place in the queue, for putting it back after a failed fetch ahead. */
    long order;
    long frontSinceNanos;
    /** Cancels the front's deadline timer. */
    Runnable cancelDeadline;
    /** Counted among the blocks fetched ahead of the front. */
    boolean countedAhead;
    /** A fetch ahead waiting for prefetch credit: run at once when the block reaches the front. */
    Runnable pendingCredit;

    WaitingBlock(Era era, Block block, List<Transaction> transactions, long budgetNanos) {
        this.era = era;
        this.block = block;
        this.transactions = transactions;
        this.budgetNanos = budgetNanos;
    }

    HeaderBody header() {
        return block.getHeader().getHeaderBody();
    }

    @Override
    public String toString() {
        return "block " + header().getBlockNumber() + " (" + header().getBlockHash() + ")";
    }
}
