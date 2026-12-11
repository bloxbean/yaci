package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.bloxbean.cardano.yaci.helper.RangeHeaderPath.Verdict.EXTENDED;
import static com.bloxbean.cardano.yaci.helper.RangeHeaderPath.Verdict.MUTABLE_ZONE_FULL;
import static com.bloxbean.cardano.yaci.helper.RangeHeaderPath.Verdict.OFF_PATH;
import static com.bloxbean.cardano.yaci.helper.RangeHeaderPath.Verdict.REACHED_TO;
import static org.assertj.core.api.Assertions.assertThat;

/** {@link RangeHeaderPath}: path verification, the two zones, request limits and windows (ADR 0018 D4). Plain data. */
class RangeHeaderPathTest {

    /** Headers 1..n, slot = 10 × number, linked by hash, each body {@code size} bytes. */
    private static List<RangeHeader> chain(int n, long size) {
        List<RangeHeader> chain = new ArrayList<>();
        String prev = "00";
        for (int i = 1; i <= n; i++) {
            String hash = String.format("%064x", i);
            chain.add(new RangeHeader(new Point(10L * i, hash), i, prev, size, false));
            prev = hash;
        }
        return chain;
    }

    private static List<Long> numbers(List<RangeHeader> headers) {
        return headers.stream().map(RangeHeader::blockNo).toList();
    }

    @Test
    void finalZoneHeadersAreWindowedAtOnceTheMutableZoneOnlyAfterTo() {
        List<RangeHeader> c = chain(20, 100);
        RangeSettings settings = RangeSettings.of(5, 4, 1_000_000); //F = 20 - 5 = 15
        RangeHeaderPath path = new RangeHeaderPath(c.get(0), false, c.get(19), settings);
        assertThat(path.finalZoneTop()).isEqualTo(15);

        for (int i = 1; i < 19; i++)
            assertThat(path.accept(c.get(i))).isEqualTo(EXTENDED);
        List<Long> taken = new ArrayList<>();
        List<RangeHeader> window;
        while (!(window = path.takeWindow(1, false)).isEmpty()) {
            assertThat(window.size()).isLessThanOrEqualTo(4);
            taken.addAll(numbers(window));
        }
        assertThat(taken).containsExactly(2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L, 13L, 14L, 15L);

        assertThat(path.accept(c.get(19))).isEqualTo(REACHED_TO);
        assertThat(path.reachedTo()).isTrue();
        assertThat(numbers(path.takeWindow(1, false))).containsExactly(16L, 17L, 18L, 19L);
        assertThat(numbers(path.takeWindow(1, false))).containsExactly(20L);
        assertThat(path.takeWindow(1, false)).isEmpty();
        assertThat(path.headersWanted()).isZero();
    }

    @Test
    void aHeldFromCountsInTheMutableZoneButIsNeverWindowed() {
        List<RangeHeader> c = chain(10, 100);
        RangeHeaderPath path = new RangeHeaderPath(c.get(7), true, c.get(9), RangeSettings.of(5, 10, 1_000_000));
        assertThat(path.takeWindow(1, false)).isEmpty(); //8 is above F = 5, and its body is held by the range
        path.accept(c.get(8));
        assertThat(path.accept(c.get(9))).isEqualTo(REACHED_TO);
        assertThat(numbers(path.takeWindow(1, false))).containsExactly(9L, 10L);

        //k = 1: capacity 3, the held from (9) takes one place; 9's successor (10) is to: it fits
        RangeHeaderPath tight = new RangeHeaderPath(c.get(8), true, c.get(9), RangeSettings.of(1, 10, 1_000_000));
        assertThat(tight.accept(c.get(9))).isEqualTo(REACHED_TO);
    }

    @Test
    void windowsAreBoundedByBytesButNeverEmpty() {
        List<RangeHeader> c = chain(6, 900);
        RangeHeaderPath path = new RangeHeaderPath(c.get(0), false, c.get(5), RangeSettings.of(1, 100, 2_000));
        for (int i = 1; i < 6; i++)
            path.accept(c.get(i));
        assertThat(numbers(path.takeWindow(1, false))).containsExactly(2L, 3L);
        assertThat(numbers(path.takeWindow(1, false))).containsExactly(4L, 5L);
        assertThat(numbers(path.takeWindow(1, false))).containsExactly(6L);

        RangeHeaderPath big = new RangeHeaderPath(c.get(0), false, c.get(1), RangeSettings.of(1, 100, 10));
        big.accept(c.get(1));
        assertThat(numbers(big.takeWindow(1, false))).containsExactly(2L); //one block larger than B still goes
    }

    @Test
    void behindAWindowInFlightOnlyAFullWindowIsTaken() {
        List<RangeHeader> c = chain(20, 100);
        RangeHeaderPath path = new RangeHeaderPath(c.get(0), false, c.get(19), RangeSettings.of(5, 4, 1_000_000));
        for (int i = 1; i <= 3; i++)
            path.accept(c.get(i));
        assertThat(path.takeWindow(1, true)).as("3 of W = 4, more may come").isEmpty();
        path.accept(c.get(4));
        assertThat(numbers(path.takeWindow(1, true))).containsExactly(2L, 3L, 4L, 5L); //W reached
        for (int i = 5; i <= 15; i++)
            path.accept(c.get(i)); //up to block 16; F = 20 - 5 = 15
        assertThat(numbers(path.takeWindow(1, true))).containsExactly(6L, 7L, 8L, 9L);
        assertThat(numbers(path.takeWindow(1, true))).containsExactly(10L, 11L, 12L, 13L);
        assertThat(numbers(path.takeWindow(1, true))).as("ends at the mutable zone").containsExactly(14L, 15L);
        for (int i = 16; i <= 19; i++)
            path.accept(c.get(i));
        assertThat(numbers(path.takeWindow(1, true))).containsExactly(16L, 17L, 18L, 19L);
        assertThat(numbers(path.takeWindow(1, true))).as("the tail at to").containsExactly(20L);
    }

    @Test
    void requestsNeverPassTo() {
        List<RangeHeader> c = chain(300, 1);
        RangeHeaderPath path = new RangeHeaderPath(c.get(0), false, c.get(4), RangeSettings.of(2160, 100, 1));
        assertThat(path.headersWanted()).isEqualTo(4); //blocks 2..5
        RangeHeaderPath far = new RangeHeaderPath(c.get(0), false, c.get(299),
                RangeSettings.of(2160, 100, 1, 2, 100));
        assertThat(far.headersWanted()).isEqualTo(100); //the in-flight cap
    }

    @Test
    void headersInFlightAndBufferedStayWithinTheBuffer() {
        List<RangeHeader> c = chain(30, 1);
        RangeSettings settings = RangeSettings.of(2, 3, 1_000, 2, 4); //buffer: 4 in flight + a window of 3
        assertThat(settings.headerBuffer()).isEqualTo(7);
        RangeHeaderPath path = new RangeHeaderPath(c.get(0), false, c.get(29), settings);
        assertThat(path.headersWanted()).isEqualTo(4);
        for (int i = 1; i <= 5; i++)
            path.accept(c.get(i));
        assertThat(path.headersWanted()).isEqualTo(2); //7 - 5 buffered
        assertThat(numbers(path.takeWindow(1, false))).containsExactly(2L, 3L, 4L);
        assertThat(path.headersWanted()).isEqualTo(4);
    }

    @Test
    void aHeaderOffToIsChainIsRejected() {
        List<RangeHeader> c = chain(5, 1);
        RangeSettings settings = RangeSettings.of(2, 10, 1000);

        RangeHeaderPath wrongParent = new RangeHeaderPath(c.get(0), false, c.get(4), settings);
        assertThat(wrongParent.accept(c.get(2))).isEqualTo(OFF_PATH);

        RangeHeaderPath pastSlot = new RangeHeaderPath(c.get(0), false, c.get(2), settings);
        RangeHeader late = new RangeHeader(new Point(31, "aa".repeat(32)), 2, c.get(0).hash(), 1, false);
        assertThat(pastSlot.accept(late)).isEqualTo(OFF_PATH);

        RangeHeader sibling = new RangeHeader(new Point(30, "bb".repeat(32)), 2, c.get(0).hash(), 1, false);
        assertThat(new RangeHeaderPath(c.get(0), false, c.get(2), settings).accept(sibling))
                .as("another block at to's slot").isEqualTo(OFF_PATH);

        RangeHeader higher = new RangeHeader(new Point(25, "cc".repeat(32)), 4, c.get(0).hash(), 1, false);
        assertThat(new RangeHeaderPath(c.get(0), false, c.get(2), settings).accept(higher)).isEqualTo(OFF_PATH);
    }

    @Test
    void aMutableZoneIsFullAsSoonAsItsLastPlaceIsTakenByAHeaderThatIsNotTo() {
        //k = 2: capacity 4 (to included); a run of epoch-boundary headers at the height of to's parent
        RangeHeader start = new RangeHeader(new Point(1, "01".repeat(32)), 9, "00", 0, false);
        RangeHeader to = new RangeHeader(new Point(100, "ff".repeat(32)), 10, "x", 0, false);
        RangeHeaderPath path = new RangeHeaderPath(start, false, to, RangeSettings.of(2, 10, 1));
        String prev = start.hash();
        List<RangeHeaderPath.Verdict> verdicts = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String hash = String.format("%064x", 1000 + i);
            verdicts.add(path.accept(new RangeHeader(new Point(2 + i, hash), 9, prev, 0, true)));
            prev = hash;
        }
        //three fit; the fourth would take the place to needs, so the zone is full then, not one header later
        assertThat(verdicts).containsExactly(EXTENDED, EXTENDED, EXTENDED, MUTABLE_ZONE_FULL);
    }

    @Test
    void byronEqualHeightsAskForOneMoreHeaderUntilTo() {
        //a regular block at difficulty 7 (end of epoch 0), then the epoch-1 boundary block at difficulty 7
        RangeHeader regular = new RangeHeader(new Point(21599, "01".repeat(32)), 7, "00", 0, false);
        RangeHeader boundary = new RangeHeader(new Point(21600, "02".repeat(32)), 7, regular.hash(), 0, true);
        RangeHeader next = new RangeHeader(new Point(21600, "03".repeat(32)), 8, boundary.hash(), 0, false);

        RangeHeaderPath toBoundary = new RangeHeaderPath(regular, false, boundary, RangeSettings.of(2160, 10, 1));
        assertThat(toBoundary.headersWanted()).isEqualTo(1);
        assertThat(toBoundary.accept(boundary)).isEqualTo(REACHED_TO);

        //to = the regular block after the boundary block, which shares its slot
        RangeHeaderPath toNext = new RangeHeaderPath(regular, false, next, RangeSettings.of(2160, 10, 1_000));
        assertThat(toNext.headersWanted()).isEqualTo(1);
        assertThat(toNext.accept(boundary)).isEqualTo(EXTENDED);
        assertThat(toNext.headersWanted()).isEqualTo(1);
        assertThat(toNext.accept(next)).isEqualTo(REACHED_TO);
        assertThat(numbers(toNext.takeWindow(500, false))).containsExactly(7L, 8L); //Byron: by the estimate given
    }

    @Test
    void byronBlocksCountAsTheEstimateGiven() {
        List<RangeHeader> c = chain(10, 0); //Byron: no body size in the header
        RangeHeaderPath path = new RangeHeaderPath(c.get(0), false, c.get(9), RangeSettings.of(1, 100, 2_000));
        for (int i = 1; i < 10; i++)
            path.accept(c.get(i));
        assertThat(numbers(path.takeWindow(600, false))).containsExactly(2L, 3L, 4L); //3 × 600 <= 2,000 < 4 × 600
        assertThat(numbers(path.takeWindow(5_000, false))).containsExactly(5L); //never empty
        assertThat(numbers(path.takeWindow(1, false))).containsExactly(6L, 7L, 8L, 9L, 10L);
    }

    @Test
    void settingsAreValidated() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> RangeSettings.of(0, 100, 1))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> RangeSettings.of(2160, 0, 1))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> RangeSettings.of(2160, 100, 0))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> RangeSettings.of(2160, 100, 1, 0, 100))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> RangeSettings.of(2160, 100, 1, 2, 0))
                .isInstanceOf(IllegalArgumentException.class);
        //headers in flight plus a window, and at least k + 2 for the mutable zone
        assertThat(RangeSettings.of(2160, 100, 1, 2, 100).headerBuffer()).isEqualTo(2162);
        assertThat(RangeSettings.of(108, 100, 1, 2, 2_000).headerBuffer()).isEqualTo(2100);
        RangeSettings defaults = RangeSettings.of(LeiosConfig.defaultConfig());
        assertThat(defaults.windowBlocks()).isEqualTo(2_000);
        assertThat(defaults.windowBytes()).isEqualTo(2L * 1024 * 1024);
        assertThat(defaults.windowsInFlight()).isEqualTo(2);
        assertThat(defaults.headersInFlight()).isEqualTo(2_000);
        assertThat(defaults.headerBuffer()).isEqualTo(4_000);
    }

    @Test
    void aWindowOfExactlyBBytesIsFullAtOnce() {
        List<RangeHeader> c = chain(10, 1_000);
        RangeHeaderPath path = new RangeHeaderPath(c.get(0), false, c.get(9), RangeSettings.of(1, 100, 2_000));
        path.accept(c.get(1));
        assertThat(path.takeWindow(1, true)).as("1,000 of 2,000 bytes: not full").isEmpty();
        path.accept(c.get(2));
        assertThat(numbers(path.takeWindow(1, true))).as("exactly B").containsExactly(2L, 3L);
        path.accept(c.get(3));
        assertThat(numbers(path.takeWindow(1, false))).as("any window when none is in flight").containsExactly(4L);
    }
}
