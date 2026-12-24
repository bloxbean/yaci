package com.bloxbean.cardano.yaci.core.protocol.localstate.server;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;

import java.util.Objects;

/** What a local state query client asks to acquire: {@code MsgAcquire}/{@code MsgReAcquire}'s target. */
public sealed interface AcquireTarget permits AcquireTarget.VolatileTip, AcquireTarget.ImmutableTip,
        AcquireTarget.SpecificPoint {

    /** The current tip of the chain ({@code [8]}, re-acquire {@code [9]}). */
    record VolatileTip() implements AcquireTarget {
    }

    /** The tip of the immutable chain, k blocks back ({@code [10]}, re-acquire {@code [11]}). */
    record ImmutableTip() implements AcquireTarget {
    }

    /** A point the client names ({@code [0, point]}, re-acquire {@code [6, point]}). */
    record SpecificPoint(Point point) implements AcquireTarget {
        public SpecificPoint {
            Objects.requireNonNull(point, "point");
        }
    }
}
