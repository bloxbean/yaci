package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.RollForward;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.RangeChainSyncAgent;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One {@code fetch(from, to)} on a range connection (ADR 0018 D4): windows along a verified path, today's single
 * request (D4c) otherwise. A state machine driven by its connection's replies; {@link WindowedBlockFetcher} serializes
 * every call into it.
 * <ol>
 *   <li><b>Classify</b> ({@code CLASSIFY_TO}, {@code CLASSIFY_FROM}): {@code FindIntersect([to])}, then
 *       {@code FindIntersect([start])}. Windowed only if both are on the peer's selected chain and
 *       {@code start.slot < to.slot}, or they are the same point. Anything else goes to D4c.</li>
 *   <li><b>Anchor</b> ({@code ANCHOR_TO}, {@code ANCHOR_FROM}): internal {@code [to, to]} gives {@code to.blockNo},
 *       so the final zone {@code F = to.blockNo − k}; internal {@code [from, from]} gives {@code from}'s number.
 *       {@code NoBlocks}, a wrong block or a parse error sends the whole range to D4c.</li>
 *   <li><b>Publish {@code from}</b> at once if it is in the final zone; otherwise it heads the mutable zone and is
 *       fetched again in its window once the zone is verified.</li>
 *   <li><b>Stream</b> ({@code STREAM}): one {@code RequestNext}, answered by the roll back to the start, then
 *       pipelined headers into {@link RangeHeaderPath}, and BlockFetch windows from it, up to
 *       {@link RangeSettings#windowsInFlight()} requested at a time (pipelined: the peer answers them in order). Each
 *       is verified point by point ({@link RangeWindow}) and published as it arrives. {@code batchDone} after
 *       {@code to}.</li>
 * </ol>
 * <b>Faults.</b> The range freezes at its last delivered block ({@link RangePublisher#lastDelivered()}); work beyond
 * it is abandoned, and late replies are ignored by generation.
 * <ul>
 *   <li>A connection loss ({@link #connectionLost()}): after the reconnect, classification runs again from that
 *       block, and the range continues windowed if it still classifies. Only {@code [to, to]} is fetched again.</li>
 *   <li>A verification fault (a wrong or missing block, an early {@code BatchDone}, {@code NoBlocks} for a window,
 *       a roll back other than the first reply, a parked or diverging header stream, a full mutable zone): the
 *       rest of the range goes to D4c.</li>
 * </ul>
 * <b>D4c</b> ({@code D4C_ENTRY}, {@code D4C}): the owner retires the connection and opens a fresh one (a private
 * replacement), then {@link #connected()} sends today's {@code RequestRange} from the last delivered block, or from
 * {@code from}, with the seam duplicate dropped. Its outcome is today's: blocks, then {@code batchDone}, or
 * {@code noBlockFound} with the request's own points. A later reconnect continues D4c.
 */
@Slf4j
final class WindowedRange {
    enum State {
        /** Waiting for a connection, to classify (again). */
        AWAIT_CONNECTION,
        CLASSIFY_TO,
        CLASSIFY_FROM,
        ANCHOR_TO,
        ANCHOR_FROM,
        STREAM,
        /** Waiting for the fresh connection of D4c. */
        D4C_ENTRY,
        D4C,
        DONE,
        STOPPED
    }

    /** What the range needs from its connection's owner. */
    interface Connection {
        /** D4c entry: retire the connection and open a fresh one; {@link #connected()} follows on it. */
        void replaceForD4c();
    }

    private static final AtomicLong D4C_RANGES = new AtomicLong();

    private final Point from;
    private final Point to;
    private final RangeSettings settings;
    private final RangeChainSyncAgent chainSync;
    private final BlockFetchOwnership blockFetch;
    private final RangePublisher publisher;
    private final Connection connection;

    private State state = State.AWAIT_CONNECTION;
    /** Advanced on every freeze: operations and replies of an earlier generation are ignored. */
    private int generation;
    /** The block the path starts from: {@code from}, or the resume position R on a windowed resume. */
    private Point start;
    private boolean resuming;
    private RangeHeader toHeader;
    private RangeHeaderPath path;
    /** Windows requested and not yet fully received. */
    private int windowsInFlight;
    private boolean awaitingFirstReply;
    private long windows;
    /** Byron blocks received by this range, and their bytes: their average sizes Byron windows. */
    private long byronBlocks;
    private long byronBytes;
    private long blocksReceived;
    private long blockBytesReceived;
    private final long headerBytesAtStart;

    WindowedRange(Point from, Point to, RangeSettings settings, RangeChainSyncAgent chainSync,
                  BlockFetchOwnership blockFetch, RangePublisher publisher, Connection connection) {
        this.from = from;
        this.to = to;
        this.settings = settings;
        this.chainSync = chainSync;
        this.blockFetch = blockFetch;
        this.publisher = publisher;
        this.connection = connection;
        this.headerBytesAtStart = chainSync.getReceivedBytes();
    }

    /** The number of ranges, in this process, that went to D4c (a metric: a sync that falls back often shows). */
    static long d4cRanges() {
        return D4C_RANGES.get();
    }

    State state() {
        return state;
    }

    /** True once the range ended: delivered, answered {@code NoBlocks}, or stopped. */
    boolean isFinished() {
        return state == State.DONE || state == State.STOPPED;
    }

    // ---- connection events ----

    /** The connection is up (the first one, a reconnect, or D4c's fresh one). */
    void connected() {
        switch (state) {
            case AWAIT_CONNECTION -> classify();
            case D4C_ENTRY, D4C -> beginD4c();
            default -> {
            }
        }
    }

    /** A connection loss: freeze; classify again on the next connection. D4c stays D4c. */
    void connectionLost() {
        switch (state) {
            case CLASSIFY_TO, CLASSIFY_FROM, ANCHOR_TO, ANCHOR_FROM, STREAM -> {
                freeze();
                state = State.AWAIT_CONNECTION;
            }
            case D4C -> {
                freeze();
                state = State.D4C_ENTRY; //continued on the next connection
            }
            default -> {
            }
        }
    }

    /** Stops the range: nothing more is requested or published. Called holding the owner's monitor. */
    void stop() {
        publisher.stop();
        if (isFinished())
            return;
        freeze();
        state = State.STOPPED;
    }

    /** Stops publishing at once, from any thread; {@link #stop()} follows at the range's next event. */
    void stopPublishing() {
        publisher.stop();
    }

    // ---- step 1: classify ----

    private void classify() {
        RangeHeader resume = publisher.lastDelivered();
        if (resume != null && resume.is(to)) {
            finish(); //delivered up to `to` before a connection loss: only batchDone was missing
            return;
        }
        generation++;
        resuming = resume != null;
        start = resuming ? resume.point() : from;
        state = State.CLASSIFY_TO;
        chainSync.findIntersect(to);
    }

    void intersectFound(Point point) {
        if (state == State.CLASSIFY_TO) {
            if (!same(point, to)) {
                d4c("to is not on the peer's selected chain");
                return;
            }
            state = State.CLASSIFY_FROM;
            chainSync.findIntersect(start);
        } else if (state == State.CLASSIFY_FROM) {
            if (!same(point, start)) {
                d4c("from is not on the peer's selected chain");
            } else if (!(start.getSlot() < to.getSlot() || same(start, to))) {
                d4c("bounds are reversed or share a slot");
            } else {
                state = State.ANCHOR_TO;
                anchorTo();
            }
        }
    }

    void intersectNotFound() {
        if (state == State.CLASSIFY_TO)
            d4c("to is not on the peer's selected chain");
        else if (state == State.CLASSIFY_FROM)
            d4c("from is not on the peer's selected chain");
    }

    // ---- step 2: anchor ----

    private void anchorTo() {
        blockFetch.begin(BlockFetchOwnership.Purpose.ANCHOR, to, to, new Anchor(generation, to) {
            @Override
            void anchored(RangeBlock block) {
                toHeader = block.header();
                if (same(from, to))
                    publisher.publish(block); //fetch(P, P): the path is the block itself
            }

            @Override
            void complete() {
                if (same(from, to)) {
                    finish();
                } else if (resuming) {
                    stream(publisher.lastDelivered(), false); //R is not fetched or resolved again
                } else {
                    state = State.ANCHOR_FROM;
                    anchorFrom();
                }
            }
        });
    }

    private void anchorFrom() {
        blockFetch.begin(BlockFetchOwnership.Purpose.ANCHOR, from, from, new Anchor(generation, from) {
            private RangeHeader fromHeader;
            private boolean published;

            @Override
            void anchored(RangeBlock block) {
                fromHeader = block.header();
                if (fromHeader.blockNo() <= toHeader.blockNo() - settings.securityParameter()) {
                    published = true; //even if the listener throws: its onParsingError follows, as today
                    publisher.publish(block); //step 3: in the final zone, published at once
                }
            }

            @Override
            void complete() {
                if (fromHeader.blockNo() > toHeader.blockNo())
                    d4c("from is above to");
                else
                    stream(fromHeader, !published); //in the mutable zone, from heads the zone's first window
            }
        });
    }

    /** One internal single-block fetch: the block must be exactly {@code expected}. */
    private abstract class Anchor implements BlockFetchOwnership.Operation {
        private final int gen;
        private final Point expected;
        private boolean received;
        private boolean wrong;

        Anchor(int gen, Point expected) {
            this.gen = gen;
            this.expected = expected;
        }

        abstract void anchored(RangeBlock block);

        abstract void complete();

        @Override
        public void block(RangeBlock block) {
            if (gen != generation)
                return;
            if (received || !block.header().is(expected)) {
                wrong = true;
                return;
            }
            received = true;
            received(block);
            anchored(block);
        }

        @Override
        public void parsingError(BlockParseRuntimeException e) {
            if (gen != generation)
                return;
            if (publisher.takeListenerFailure())
                publisher.parsingError(e); //the listener threw on `from`: as today
            else
                wrong = true; //the whole range goes to D4c, where today's onParsingError happens
        }

        @Override
        public void done() {
            if (gen != generation)
                return;
            if (wrong || !received)
                d4c("the internal fetch of " + expected + " failed");
            else
                complete();
        }

        @Override
        public void noBlocks() {
            if (gen == generation)
                d4c("the peer has no block " + expected);
        }
    }

    // ---- stream: headers and windows ----

    private void stream(RangeHeader startHeader, boolean includeStart) {
        path = new RangeHeaderPath(startHeader, includeStart, toHeader, settings);
        state = State.STREAM;
        awaitingFirstReply = true;
        chainSync.requestNext(1); //answered by the roll back to the start; then pipelined
    }

    void rollBackward(Point point) {
        if (state != State.STREAM)
            return;
        if (awaitingFirstReply && same(point, start)) {
            awaitingFirstReply = false;
            requestHeaders();
        } else {
            d4c("the peer rolled back to " + point + " during the range");
        }
    }

    void awaitReply() {
        if (state == State.STREAM && !path.reachedTo())
            d4c("the header stream parked before to");
    }

    void rollForward(RollForward forward) {
        if (state != State.STREAM)
            return;
        awaitingFirstReply = false;
        RangeHeader header;
        try {
            header = RangeHeader.of(forward);
        } catch (RuntimeException e) {
            d4c("an unreadable header: " + e);
            return;
        }
        RangeHeaderPath.Verdict verdict = path.accept(header);
        switch (verdict) {
            case OFF_PATH -> d4c("the header stream left to's chain at " + header.point());
            case MUTABLE_ZONE_FULL -> d4c("the mutable zone needs more than " + settings.mutableZoneCapacity()
                    + " headers");
            default -> {
                requestHeaders();
                pumpWindows();
            }
        }
    }

    private void requestHeaders() {
        if (awaitingFirstReply)
            return;
        int more = path.headersWanted() - chainSync.getOutstanding();
        if (more > 0)
            chainSync.requestNext(more);
    }

    /**
     * Requests windows while fewer than {@link RangeSettings#windowsInFlight()} are. With none in flight, any window
     * the headers allow goes at once; behind one in flight, only a full window, so that the peer always has a full
     * window of work queued behind the one it is sending (a small one would leave it idle for a round trip).
     */
    private void pumpWindows() {
        while (windowsInFlight < settings.windowsInFlight()) {
            List<RangeHeader> headers = path.takeWindow(byronBlockBytes(), windowsInFlight > 0);
            if (headers.isEmpty())
                return;
            RangeWindow window = new RangeWindow(headers);
            windowsInFlight++;
            windows++;
            blockFetch.begin(BlockFetchOwnership.Purpose.WINDOW, window.first().point(), window.last().point(),
                    new WindowOperation(generation, window));
        }
    }

    /**
     * The size to count for a Byron block in a window: the average of the Byron blocks received so far (the anchors
     * are the first), else a 100th of a window.
     */
    private long byronBlockBytes() {
        return byronBlocks > 0 ? Math.max(1, byronBytes / byronBlocks) : Math.max(1, settings.windowBytes() / 100);
    }

    private void received(RangeBlock block) {
        blocksReceived++;
        blockBytesReceived += block.size();
        if (block.header().bodySize() == 0) { //Byron: its header gives no size
            byronBlocks++;
            byronBytes += block.size();
        }
    }

    private final class WindowOperation implements BlockFetchOwnership.Operation {
        private final int gen;
        private final RangeWindow window;

        WindowOperation(int gen, RangeWindow window) {
            this.gen = gen;
            this.window = window;
        }

        @Override
        public void block(RangeBlock block) {
            if (gen != generation)
                return;
            if (!window.accept(block.header())) {
                d4c("window block " + block.header().point() + " is not the expected one");
                return;
            }
            received(block);
            publisher.publish(block);
        }

        @Override
        public void parsingError(BlockParseRuntimeException e) {
            if (gen != generation)
                return;
            if (publisher.takeListenerFailure())
                publisher.parsingError(e); //the listener threw: as today, and the window goes on
            else
                d4c("a window block failed to parse"); //D4c reports it in place, as today
        }

        @Override
        public void done() {
            if (gen != generation)
                return;
            if (!window.isComplete()) {
                d4c("a window ended early");
                return;
            }
            windowsInFlight--;
            if (window.last().is(to)) {
                finish(); //windows are answered in order: this was the last one
            } else {
                pumpWindows();
                requestHeaders();
            }
        }

        @Override
        public void noBlocks() {
            if (gen == generation)
                d4c("NoBlocks for a window");
        }
    }

    // ---- D4c ----

    private void d4c(String reason) {
        if (state == State.D4C_ENTRY || state == State.D4C || isFinished())
            return;
        D4C_RANGES.incrementAndGet();
        log.warn("Range {} .. {}: today's path (D4c) from {}: {}", from, to,
                publisher.lastDelivered() != null ? publisher.lastDelivered().point() : from, reason);
        freeze();
        state = State.D4C_ENTRY;
        connection.replaceForD4c();
    }

    private void beginD4c() {
        generation++;
        RangeHeader resume = publisher.lastDelivered();
        if (resume != null && resume.is(to)) {
            finish();
            return;
        }
        state = State.D4C;
        Point d4cFrom = resume != null ? resume.point() : from;
        publisher.armSeam();
        int gen = generation;
        blockFetch.begin(BlockFetchOwnership.Purpose.D4C, d4cFrom, to, new BlockFetchOwnership.Operation() {
            @Override
            public void batchStarted() {
                if (gen == generation)
                    publisher.exposeBatchStarted();
            }

            @Override
            public void block(RangeBlock block) {
                if (gen == generation)
                    publisher.publish(block);
            }

            @Override
            public void parsingError(BlockParseRuntimeException e) {
                if (gen != generation)
                    return;
                publisher.takeListenerFailure();
                publisher.parsingError(e);
            }

            @Override
            public void done() {
                if (gen == generation)
                    finish();
            }

            @Override
            public void noBlocks() {
                if (gen != generation)
                    return;
                state = State.DONE;
                publisher.noBlockFound(d4cFrom, to);
            }
        });
    }

    // ---- common ----

    private void finish() {
        state = State.DONE;
        if (log.isDebugEnabled())
            log.debug("Range {} .. {} done: {} windows, {} blocks of {} bytes, {} header bytes", from, to, windows,
                    blocksReceived, blockBytesReceived, chainSync.getReceivedBytes() - headerBytesAtStart);
        publisher.batchDone(); //last: the listener may fetch the next range from inside it
    }

    /** Abandons everything in flight: later replies of this generation are ignored. */
    private void freeze() {
        generation++;
        blockFetch.abandon();
        windowsInFlight = 0;
        path = null;
        awaitingFirstReply = false;
    }

    private static boolean same(Point a, Point b) {
        return a.getSlot() == b.getSlot() && java.util.Objects.equals(a.getHash(), b.getHash());
    }
}
