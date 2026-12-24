package com.bloxbean.cardano.yaci.helper;

import java.util.List;

/**
 * One BlockFetch window of a range: the points it must deliver, in order (ADR 0018 I-Range). A block that is not the
 * next expected one, and a window that ends early, are verification faults.
 */
final class RangeWindow {
    private final List<RangeHeader> expected;
    private int received;

    RangeWindow(List<RangeHeader> expected) {
        if (expected.isEmpty())
            throw new IllegalArgumentException("An empty window");
        this.expected = List.copyOf(expected);
    }

    RangeHeader first() {
        return expected.get(0);
    }

    RangeHeader last() {
        return expected.get(expected.size() - 1);
    }

    int size() {
        return expected.size();
    }

    /** @return true if {@code block} is the next expected point; then it counts as received */
    boolean accept(RangeHeader block) {
        if (received >= expected.size() || !expected.get(received).is(block.point()))
            return false;
        received++;
        return true;
    }

    boolean isComplete() {
        return received == expected.size();
    }
}
