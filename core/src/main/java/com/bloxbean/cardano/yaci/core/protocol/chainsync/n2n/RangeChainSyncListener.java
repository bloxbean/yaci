package com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n;

import com.bloxbean.cardano.yaci.core.protocol.AgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.RollForward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;

/**
 * The replies a {@link RangeChainSyncAgent} receives, each reported as it arrives. Only the range code that owns the
 * agent listens: nothing here reaches an application listener (ADR 0018 I-Suppress).
 */
public interface RangeChainSyncListener extends AgentListener {
    default void intersectFound(Point point, Tip tip) {
    }

    default void intersectNotFound(Tip tip) {
    }

    default void rollForward(RollForward rollForward) {
    }

    default void rollBackward(Point point, Tip tip) {
    }

    /** {@code MsgAwaitReply}: the peer has no next header yet. The request stays outstanding. */
    default void awaitReply() {
    }

    /** A reply that could not be decoded: the agent no longer knows what is outstanding. */
    default void unreadableReply() {
    }
}
