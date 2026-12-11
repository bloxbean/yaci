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
 * It has two states, each changed in one place only:
 * <ul>
 *   <li>{@link #state}, its outcome: decided once, by {@link DeliveryQueue}'s commit rule, under the queue's lock:
 *       {@code READY} (its EB arrived in time), {@code SKIPPED} or {@code HALTED} (the budget ran out at the front),
 *       or {@code CANCELLED} (the start was stopped, or a halt before it discarded it).</li>
 *   <li>{@link #fetch}, where getting its EB is: {@link WaitingBlocks}', on the start's loop. The diagram is there.</li>
 * </ul>
 */
final class WaitingBlock {
    enum State {WAITING, READY, SKIPPED, HALTED, CANCELLED}

    /** See {@link WaitingBlocks}: QUEUED → FETCHING → (QUEUED | RETRY_PAUSE → FETCHING …) → DONE. */
    enum Fetch {QUEUED, FETCHING, RETRY_PAUSE, DONE}

    final Era era;
    final Block block;
    /** As received; dropped once the block is complete (kept for a skip only). */
    List<Transaction> transactions;
    /** The 45 s budget, started when the block reaches the front. */
    final long budgetNanos;

    // ---- the queue's, under its lock ----
    volatile State state = State.WAITING;
    /** Its bytes as received: the queue charges them (D5), and a skip or a listener exception delivers them. */
    byte[] bytes;
    /** Set by the queue when it reaches the front; read on the loop before the notification arrives. */
    volatile boolean atFront;
    long deadlineNanos;
    Block complete;
    List<Transaction> completeTransactions;
    /** The EB transaction bytes its entry holds once complete (D5: they move from the fetch's credit to it). */
    long endorserBlockBytes;

    // ---- WaitingBlocks', on the start's loop ----
    Fetch fetch = Fetch.QUEUED;
    /** {@code FETCHING}: the attempt in progress (null otherwise). A result of any other attempt is ignored. */
    WaitingBlocks.Attempt attempt;
    /** {@code RETRY_PAUSE}: cancels the pause's timer (null otherwise). */
    Runnable cancelPause;
    /** Its EB can never be fetched ahead (too large for the prefetch part, or no parent read): only at the front. */
    boolean frontOnly;
    /** Attempts counted at the front, as {@code CompleteBlockAssembler} counts them. */
    int attempts;
    String lastReason = "the budget ran out";
    long frontSinceNanos;
    /** At the front: cancels its deadline timer. */
    Runnable cancelDeadline;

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
