package com.bloxbean.cardano.yaci.helper;

import com.bloxbean.cardano.yaci.core.model.HeaderBody;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.RollForward;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Objects;

/**
 * One {@code fetch(from, to)} on a range connection (ADR 0018 D4): windows along a verified path, today's single
 * request (D4c) otherwise. A state machine driven by its connection's replies, all on the start's pinned event loop
 * (ADR 0018 D1); {@link StartConnection} owns the connections it is given ({@link RangeLink}).
 * <ol>
 *   <li><b>Classify</b> ({@code CLASSIFY_TO}, {@code CLASSIFY_FROM}): {@code FindIntersect([to])}, then
 *       {@code FindIntersect([start])}. Windowed only if both are on the peer's selected chain and
 *       {@code start.slot < to.slot}, or they are the same point. Anything else goes to D4c.</li>
 *   <li><b>Anchor</b> ({@code ANCHOR_TO}, {@code ANCHOR_FROM}): internal {@code [to, to]} gives {@code to.blockNo},
 *       so the final zone {@code F = to.blockNo − k}; internal {@code [from, from]} gives {@code from}'s number.
 *       Each body is held until its fetch ended with exactly that block; {@code NoBlocks}, a wrong or extra block or a
 *       parse error sends the whole range to D4c at once, with nothing published.</li>
 *   <li><b>Parent</b> (D4b; {@code PARENT_SEARCH}, {@code PARENT_FETCH}, {@code PARENT_REINTERSECT}): if {@code from}
 *       certifies an endorser block and its parent was never read, the parent is found on this connection with
 *       {@code FindIntersect} over slot windows below {@code from}, fetched internally (never published), and its
 *       announcement indexed; ChainSync then intersects at {@code start} again. If it cannot be found here, the block
 *       is completed over the side connection, as before.</li>
 *   <li><b>Publish {@code from}</b> at once if it is in the final zone; otherwise its body is held, heading the
 *       mutable zone, and published when the zone's headers reach {@code to}.</li>
 *   <li><b>Stream</b> ({@code STREAM}): one {@code RequestNext}, answered by the roll back to the start, then
 *       pipelined headers into {@link RangeHeaderPath}, and BlockFetch windows from it, up to
 *       {@link RangeSettings#windowsInFlight()} requested at a time (pipelined: the peer answers them in order). Each
 *       is verified point by point ({@link RangeWindow}) and published as it arrives. {@code batchDone} after
 *       {@code to}.</li>
 * </ol>
 * <b>Faults.</b> The range freezes at its last queued block ({@link RangePublisher#lastQueued()}); work beyond
 * it is abandoned, and late replies are ignored by generation.
 * <ul>
 *   <li>A connection loss ({@link #connectionLost()}): after the reconnect, classification runs again from that
 *       block, and the range continues windowed if it still classifies. Only {@code [to, to]} is fetched again.</li>
 *   <li>A verification fault (a wrong or missing block, an early {@code BatchDone}, {@code NoBlocks} for a window,
 *       a block that fails to parse, a roll back other than the first reply, a parked, diverging or unreadable
 *       header stream, a full mutable zone): the rest of the range goes to D4c.</li>
 * </ul>
 * <b>D4c</b> ({@code D4C_ENTRY}, {@code D4C}): the owner retires the connection and opens a fresh one (a private
 * replacement). Once the delivery queue has drained, {@link #connected(RangeLink)} sends today's
 * {@code RequestRange} from the last queued block, or from {@code from}, with the seam duplicate dropped, and its
 * callbacks are delivered as today's: synchronously, on the connection's thread. Its outcome is today's: blocks, then
 * {@code batchDone}, or {@code noBlockFound} with the request's own points. A later reconnect continues D4c.
 */
@Slf4j
final class WindowedRange {
    /** The requests a range sends; ChainSync's arm its stall clock (D3). */
    enum Request {
        INTERSECT, HEADERS, ANCHOR, WINDOW, D4C;

        boolean chainSync() {
            return this == INTERSECT || this == HEADERS;
        }
    }

    /**
     * An anchor's body credit (D5, "singleton fetches"): one Shelley-era block body at most, mainnet's
     * {@code maxBlockBodySize}. Held from its request until the body is published or dropped.
     */
    static final long ANCHOR_BYTES = 90_112;

    enum State {
        /** Waiting for a connection, to classify (again). */
        AWAIT_CONNECTION,
        CLASSIFY_TO,
        CLASSIFY_FROM,
        ANCHOR_TO,
        ANCHOR_FROM,
        /** D4b: a certifying {@code from}'s parent, searched, fetched, then ChainSync back at {@code start}. */
        PARENT_SEARCH,
        PARENT_FETCH,
        PARENT_REINTERSECT,
        STREAM,
        /** Waiting for the fresh connection of D4c. */
        D4C_ENTRY,
        D4C,
        DONE,
        STOPPED
    }

    /** What the range needs from its connection's owner. */
    interface Connection {
        /** D4c entry: retire the connection privately; {@link #connected(RangeLink)} follows on the fresh one. */
        void replaceForD4c();

        /** The range is about to queue its last callback ({@code batchDone} or {@code noBlockFound}). */
        void finishing(WindowedRange range);

        /**
         * Reserves credit for a window's bytes before it is requested (D5), or, in the same step, arranges a call of
         * {@link #roomAgain()} on the loop once that much credit can be had ({@code WAIT}). {@code CLOSED}: the start
         * is retired; nothing is requested. Never waits.
         */
        DeliveryQueue.Grant reserve(long bytes, WindowedRange range);

        /** Returns credit: the reserved bytes arrived, or were abandoned. */
        void release(long bytes);

        /** An anchor body's credit (D5): always granted while the start is open. */
        DeliveryQueue.Grant reserveAnchor(long bytes);

        /** The header stage's fixed reservation (D5): always granted, and never holding back a range's own window. */
        DeliveryQueue.Grant reserveFixed(long bytes);

        void releaseFixed(long bytes);

        /** Calls {@link #drainedForD4c(int)} on the loop once the delivery queue delivered everything. */
        void whenDrained(WindowedRange range, int generation);

        /**
         * If the delivery queue is open and drained, delivery becomes direct (D4c, as today's path), in the same step.
         * {@code WAIT}: not drained yet; {@code CLOSED}: the start is retired, D4c must not start.
         */
        DeliveryQueue.Grant deliverDirectlyIfDrained();

        /** A range starts: its callbacks go through the delivery queue. */
        void deliverThroughQueue();

        /** The announcements read by this start (D4b), or null without inline EB transactions. */
        default EbAnnouncementCache announcements() {
            return null;
        }

        /** True while {@code link} is the start's current connection, with its handshake accepted. */
        boolean isCurrent(RangeLink link);

        /**
         * Submits a request ({@code write}, labelled {@code what}) unless the start is retired: a lock-free check
         * ({@link StartConnection#submit}). A request already being handed to Netty when {@code stop()} runs may
         * still be written; its reply is discarded and no callback follows (I-Stop). False: retired, nothing sent.
         */
        boolean send(Request what, Runnable write);
    }

    private final Point from;
    private final Point to;
    private final RangeSettings settings;
    private final RangePublisher publisher;
    private final Connection connection;

    /** Read by {@code fetch()} from any thread: whether a range is still in progress. Changed on the loop only. */
    private volatile State state = State.AWAIT_CONNECTION;
    /** The connection the range is driving; its agents carry every request. */
    private RangeLink link;
    /** Advanced on every freeze: operations and replies of an earlier generation are ignored. */
    private int generation;
    /** The block the path starts from: {@code from}, or the resume position R on a windowed resume. */
    private Point start;
    private boolean resuming;
    private RangeHeader toHeader;
    private RangeHeaderPath path;
    /** {@code from}'s body, held while the mutable zone it heads is verified. */
    private RangeBlock heldFrom;
    /** Windows requested and not yet fully received. */
    private int windowsInFlight;
    private boolean awaitingFirstReply;
    /** Set by the first connection the range drives: the transition that sets its delivery mode. */
    private boolean begun;
    /** A window taken from the path that waits for credit. */
    private List<RangeHeader> heldWindow;
    /** Credit reserved for windows in flight and not yet returned. */
    private long reserved;
    /** The header stage's credit (D5), held while this range streams headers. */
    private long headerCredit;
    /** An anchor body's credit (D5), held from its request until published or dropped. */
    private long anchorCredit;
    private long windows;
    /** Byron blocks received by this range, and their bytes: their average sizes Byron windows. */
    private long byronBlocks;
    private long byronBytes;
    private long blocksReceived;
    private long blockBytesReceived;
    private long headerBytesReceived;

    WindowedRange(Point from, Point to, RangeSettings settings, RangePublisher publisher, Connection connection) {
        this.from = from;
        this.to = to;
        this.settings = settings;
        this.publisher = publisher;
        this.connection = connection;
    }

    State state() {
        return state;
    }

    /** True once the range ended: its last callback queued, or stopped. */
    boolean isFinished() {
        State now = state;
        return now == State.DONE || now == State.STOPPED;
    }

    /** The delivery queue has room again: request the windows that waited for it. On the loop. */
    void roomAgain() {
        if (state == State.STREAM && live())
            pumpWindows();
    }

    // ---- connection events ----

    /**
     * A connection is up (the first one, a reconnect, or D4c's fresh one). Whoever reports it (the handshake, or the
     * fetch that admitted this range), the range starts here, once: its callbacks go through the delivery queue.
     */
    void connected(RangeLink link) {
        switch (state) {
            case AWAIT_CONNECTION -> {
                if (!begun) {
                    begun = true;
                    connection.deliverThroughQueue(); //the previous range may have ended in D4c's direct mode
                }
                this.link = link;
                classify();
            }
            case D4C_ENTRY -> {
                this.link = link;
                beginD4c();
            }
            default -> {
            }
        }
    }

    /** A connection loss: freeze; classify again on the next connection. D4c stays D4c. */
    void connectionLost() {
        RangeHeader resume = publisher.lastQueued();
        if (!isFinished() && resume != null && resume.is(to)) {
            freeze(); //delivered up to `to`: only batchDone was missing, whether or not a connection comes again
            link = null;
            finish(); //queued before the loss's onDisconnect, as a reconnect would (classify)
            return;
        }
        switch (state) {
            case CLASSIFY_TO, CLASSIFY_FROM, ANCHOR_TO, ANCHOR_FROM, PARENT_SEARCH, PARENT_FETCH, PARENT_REINTERSECT,
                 STREAM -> {
                freeze();
                state = State.AWAIT_CONNECTION;
            }
            case D4C -> {
                freeze();
                link = null;
                state = State.D4C_ENTRY; //continued on the next connection
            }
            case D4C_ENTRY -> {
                generation++; //a drain awaited for the lost link no longer starts D4c on it
                link = null; //the next connection's connected() enters D4c again
            }
            default -> {
            }
        }
    }

    /** The start was retired or halted: nothing more is requested or published. On the start's loop. */
    void stop() {
        if (isFinished())
            return;
        freeze();
        state = State.STOPPED;
    }

    /** True if a reply of generation {@code gen} still counts; a stopped start stops the range here. */
    private boolean live(int gen) {
        return live() && gen == generation;
    }

    /** False once the start is retired or halted, also by the callback just made: then nothing more goes out. */
    private boolean live() {
        if (publisher.isRetired()) {
            stop();
            return false;
        }
        return true;
    }

    // ---- step 1: classify ----

    private void classify() {
        RangeHeader resume = publisher.lastQueued();
        if (resume != null && resume.is(to)) {
            finish(); //delivered up to `to` before a connection loss: only batchDone was missing
            return;
        }
        generation++;
        resuming = resume != null;
        start = resuming ? resume.point() : from;
        state = State.CLASSIFY_TO;
        send(Request.INTERSECT, () -> link.chainSync.findIntersect(to));
    }

    void intersectFound(Point point) {
        if (state == State.PARENT_SEARCH || state == State.PARENT_REINTERSECT) {
            parentIntersect(point);
        } else if (state == State.CLASSIFY_TO) {
            if (!same(point, to)) {
                d4c("to is not on the peer's selected chain");
                return;
            }
            state = State.CLASSIFY_FROM;
            send(Request.INTERSECT, () -> link.chainSync.findIntersect(start));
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
        if (state == State.PARENT_SEARCH || state == State.PARENT_REINTERSECT)
            parentIntersect(null);
        else if (state == State.CLASSIFY_TO)
            d4c("to is not on the peer's selected chain");
        else if (state == State.CLASSIFY_FROM)
            d4c("from is not on the peer's selected chain");
    }

    /** A ChainSync reply that could not be decoded: what is outstanding is unknown. */
    void unreadableReply() {
        if (state == State.CLASSIFY_TO || state == State.CLASSIFY_FROM || state == State.STREAM
                || state == State.PARENT_SEARCH || state == State.PARENT_REINTERSECT)
            d4c("an unreadable ChainSync reply");
    }

    // ---- step 2: anchor ----

    private void anchorTo() {
        Anchor anchor = new Anchor(generation, to) {
            @Override
            void anchored(RangeBlock block) {
                toHeader = block.header();
                releaseAnchor(); //published (fetch(P, P)), or dropped: `to` is fetched again in its window
                if (same(from, to)) {
                    withParent(block, () -> {
                        publisher.publish(block); //fetch(P, P): the path is the block itself
                        if (live())
                            finish();
                    });
                } else if (resuming) {
                    stream(publisher.lastQueued(), false); //R is not fetched or resolved again
                } else {
                    state = State.ANCHOR_FROM;
                    anchorFrom();
                }
            }
        };
        if (holdAnchor())
            send(Request.ANCHOR, () -> link.blockFetch.begin(BlockFetchOwnership.Purpose.ANCHOR, to, to, anchor));
    }

    private void anchorFrom() {
        Anchor anchor = new Anchor(generation, from) {
            @Override
            void anchored(RangeBlock block) {
                RangeHeader fromHeader = block.header();
                if (fromHeader.blockNo() > toHeader.blockNo()) {
                    d4c("from is above to");
                    return;
                }
                withParent(block, () -> {
                    if (fromHeader.blockNo() <= toHeader.blockNo() - settings.securityParameter()) {
                        releaseAnchor(); //its entry holds it from now on
                        publisher.publish(block); //step 3: in the final zone, published at once
                        if (live())
                            stream(fromHeader, false);
                    } else {
                        heldFrom = block; //the mutable zone: published once its headers reach `to`
                        stream(fromHeader, true);
                    }
                });
            }
        };
        if (holdAnchor()) //kept, while held in the mutable zone, until published
            send(Request.ANCHOR, () -> link.blockFetch.begin(BlockFetchOwnership.Purpose.ANCHOR, from, from, anchor));
    }

    /**
     * One internal single-block fetch: its body is held until the fetch ended with exactly {@code expected}, then
     * {@link #anchored} gets it. Any fault sends the whole range to D4c at once (I-Suppress: nothing published).
     */
    private abstract class Anchor implements BlockFetchOwnership.Operation {
        private final int gen;
        private final Point expected;
        private RangeBlock candidate;

        Anchor(int gen, Point expected) {
            this.gen = gen;
            this.expected = expected;
        }

        abstract void anchored(RangeBlock block);

        @Override
        public void block(RangeBlock block) {
            if (!live(gen))
                return;
            if (candidate != null || !block.header().is(expected)) {
                d4c("the internal fetch of " + expected + " got another block");
                return;
            }
            candidate = block;
            received(block);
        }

        @Override
        public void parsingError(BlockParseRuntimeException e) {
            if (live(gen))
                d4c("the internal fetch of " + expected + " failed to parse"); //D4c reports it in place
        }

        @Override
        public void done() {
            if (!live(gen))
                return;
            if (candidate == null)
                d4c("the internal fetch of " + expected + " ended without it");
            else
                anchored(candidate);
        }

        @Override
        public void noBlocks() {
            if (live(gen))
                d4c("the peer has no block " + expected);
        }
    }

    // ---- D4b: a certifying from's parent, on this connection ----

    /** The most slots below {@code from} searched for its parent here; beyond, the side connection searches. */
    static final long MAX_PARENT_SEARCH_SLOTS = 20L * ParentBlockLookup.WINDOW;

    /** A parent lookup in progress: the parent's hash, the highest slot of the next window, and what follows it. */
    private record ParentLookup(String hash, long lowest, Runnable then) {
    }

    private ParentLookup parentLookup;
    private long parentTop;

    /**
     * Runs {@code then} at once, unless {@code block} certifies an endorser block whose parent this start never read:
     * then the parent is looked up on this connection first (D4b, I-Suppress).
     */
    private void withParent(RangeBlock block, Runnable then) {
        EbAnnouncementCache cache = connection.announcements();
        HeaderBody header = block.block() != null ? block.block().getHeader().getHeaderBody() : null;
        if (cache == null || header == null || !Boolean.TRUE.equals(header.getLeiosCertInBody())
                || header.getPrevHash() == null || cache.get(header.getPrevHash()) != null) {
            then.run();
            return;
        }
        parentLookup = new ParentLookup(header.getPrevHash(), Math.max(0, header.getSlot() - MAX_PARENT_SEARCH_SLOTS),
                then);
        parentTop = header.getSlot() - 1;
        searchParent();
    }

    /** The next window of slots, each with the parent's hash; none left: the side connection will search. */
    private void searchParent() {
        ParentLookup lookup = parentLookup;
        if (parentTop < lookup.lowest()) {
            log.debug("The parent {} was not found within {} slots: left to the side connection", lookup.hash(),
                    MAX_PARENT_SEARCH_SLOTS);
            reintersect();
            return;
        }
        int count = (int) Math.min(ParentBlockLookup.WINDOW, parentTop - lookup.lowest() + 1);
        Point[] window = new Point[count];
        for (int i = 0; i < count; i++)
            window[i] = new Point(parentTop - i, lookup.hash());
        parentTop -= count;
        state = State.PARENT_SEARCH;
        send(Request.INTERSECT, () -> link.chainSync.findIntersect(window));
    }

    private void parentIntersect(Point point) {
        if (state == State.PARENT_REINTERSECT) {
            if (point == null || !same(point, start)) {
                d4c("from left the peer's selected chain");
                return;
            }
            Runnable then = parentLookup.then();
            parentLookup = null;
            then.run();
        } else if (point == null) {
            searchParent();
        } else {
            fetchParent(point);
        }
    }

    /** The parent's body, internal: its announcement is indexed; any fault leaves it to the side connection. */
    private void fetchParent(Point parent) {
        state = State.PARENT_FETCH;
        int gen = generation;
        BlockFetchOwnership.Operation fetch = new BlockFetchOwnership.Operation() {
            private RangeBlock candidate;

            @Override
            public void block(RangeBlock block) {
                if (live(gen) && candidate == null && block.block() != null && block.header().is(parent))
                    candidate = block;
            }

            @Override
            public void parsingError(BlockParseRuntimeException e) {
                //left to the side connection
            }

            @Override
            public void done() {
                if (!live(gen))
                    return;
                if (candidate != null) {
                    HeaderBody header = candidate.block().getHeader().getHeaderBody();
                    connection.announcements().put(header.getBlockHash(), header.getSlot(),
                            header.getEbAnnouncement());
                }
                reintersect();
            }

            @Override
            public void noBlocks() {
                if (live(gen))
                    reintersect();
            }
        };
        send(Request.ANCHOR, () -> link.blockFetch.begin(BlockFetchOwnership.Purpose.ANCHOR, parent, parent, fetch));
    }

    /** ChainSync back at {@code start}, where the range's header stream begins. */
    private void reintersect() {
        state = State.PARENT_REINTERSECT;
        send(Request.INTERSECT, () -> link.chainSync.findIntersect(start));
    }

    // ---- stream: headers and windows ----

    private void stream(RangeHeader startHeader, boolean held) {
        path = new RangeHeaderPath(startHeader, held, toHeader, settings);
        state = State.STREAM;
        if (headerCredit == 0) { //D5: every header the range holds, buffered or in windows, is reserved while it streams
            headerCredit = settings.retainedHeaders() * RangeSettings.MAX_HEADER_BYTES;
            if (connection.reserveFixed(headerCredit) != DeliveryQueue.Grant.GRANTED) {
                headerCredit = 0;
                stop();
                return;
            }
        }
        awaitingFirstReply = true;
        //answered by the roll back to the start; then pipelined
        send(Request.HEADERS, () -> link.chainSync.requestNext(1));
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
        if (forward.getOriginalHeaderBytes() != null)
            headerBytesReceived += forward.getOriginalHeaderBytes().length;
        switch (path.accept(header)) {
            case OFF_PATH -> d4c("the header stream left to's chain at " + header.point());
            case MUTABLE_ZONE_FULL -> d4c("the mutable zone needs more than " + settings.mutableZoneCapacity()
                    + " headers");
            case REACHED_TO -> {
                publishHeldFrom(); //the mutable zone is verified: from first, then its windows
                if (live() && state == State.STREAM)
                    pumpWindows();
            }
            case EXTENDED -> {
                if (requestHeaders())
                    pumpWindows();
            }
        }
    }

    private void publishHeldFrom() {
        RangeBlock held = heldFrom;
        heldFrom = null;
        releaseAnchor();
        if (held != null)
            publisher.publish(held);
    }

    /** Refills the header pipeline. False: the start was retired, and the range stopped: the caller returns. */
    private boolean requestHeaders() {
        if (awaitingFirstReply)
            return true;
        int more = path.headersWanted() - link.chainSync.getOutstanding();
        for (int i = 0; i < more; i++) { //one RequestNext per submission: each checks retirement, each is counted
            if (!send(Request.HEADERS, () -> link.chainSync.requestNext(1)))
                return false;
        }
        return true;
    }

    /**
     * Requests windows while fewer than {@link RangeSettings#windowsInFlight()} are, and the delivery queue has room
     * (a slow or gated listener stops windows; reads, keep-alive and the rest go on). With none in flight, any window
     * the headers allow goes at once; behind one in flight, only a full window, so that the peer always has a full
     * window of work queued behind the one it is sending (a small one would leave it idle for a round trip).
     *
     * @return false if the start was retired and the range stopped: the caller returns
     */
    private boolean pumpWindows() {
        while (windowsInFlight < settings.windowsInFlight()) {
            List<RangeHeader> headers = heldWindow != null ? heldWindow
                    : path.takeWindow(byronBlockBytes(), windowsInFlight > 0);
            heldWindow = null;
            if (headers.isEmpty())
                return true;
            long[] sizes = new long[headers.size()];
            long bytes = 0;
            for (int i = 0; i < sizes.length; i++) {
                RangeHeader header = headers.get(i);
                sizes[i] = header.bodySize() > 0 ? header.bodySize() : byronBlockBytes();
                bytes += sizes[i];
            }
            DeliveryQueue.Grant credit = connection.reserve(bytes, this); //credit first (D5); no thread waits
            if (credit == DeliveryQueue.Grant.CLOSED) { //retired: never requested
                stop();
                return false;
            }
            if (credit == DeliveryQueue.Grant.WAIT) {
                heldWindow = headers;
                return true;
            }
            reserved += bytes;
            RangeWindow window = new RangeWindow(headers);
            windowsInFlight++;
            windows++;
            WindowOperation operation = new WindowOperation(generation, window, sizes);
            if (!send(Request.WINDOW, () -> link.blockFetch.begin(BlockFetchOwnership.Purpose.WINDOW,
                    window.first().point(), window.last().point(), operation)))
                return false;
        }
        return true;
    }

    /** Returns reserved credit to the queue. */
    private void release(long bytes) {
        long returned = Math.min(bytes, reserved);
        reserved -= returned;
        connection.release(returned);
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
        /** The credit reserved per block, returned as each arrives (its entry is charged its own bytes). */
        private final long[] sizes;
        private int arrived;

        WindowOperation(int gen, RangeWindow window, long[] sizes) {
            this.gen = gen;
            this.window = window;
            this.sizes = sizes;
        }

        @Override
        public void block(RangeBlock block) {
            if (!live(gen))
                return;
            if (!window.accept(block.header())) {
                d4c("window block " + block.header().point() + " is not the expected one");
                return;
            }
            received(block);
            publisher.publish(block); //its entry is charged its own bytes, then the reservation goes
            release(sizes[arrived++]);
        }

        @Override
        public void parsingError(BlockParseRuntimeException e) {
            if (live(gen))
                d4c("a window block failed to parse"); //D4c reports it in place, as today
        }

        @Override
        public void done() {
            if (!live(gen))
                return;
            if (!window.isComplete()) {
                d4c("a window ended early");
                return;
            }
            windowsInFlight--;
            if (window.last().is(to)) {
                finish(); //windows are answered in order: this was the last one
            } else if (pumpWindows()) {
                requestHeaders();
            }
        }

        @Override
        public void noBlocks() {
            if (live(gen))
                d4c("NoBlocks for a window");
        }
    }

    // ---- D4c ----

    private void d4c(String reason) {
        if (state == State.D4C_ENTRY || state == State.D4C || isFinished())
            return;
        RangeHeader resume = publisher.lastQueued();
        if (resume != null && resume.is(to)) { //delivered up to `to`: nothing is left for today's path
            freeze();
            finish();
            return;
        }
        log.warn("Range {} .. {}: today's path (D4c) from {}: {}", from, to,
                publisher.lastQueued() != null ? publisher.lastQueued().point() : from, reason);
        freeze();
        state = State.D4C_ENTRY;
        connection.replaceForD4c();
    }

    /** D4c starts on the fresh connection once the delivery queue drained (ADR 0018 D4c entry, steps 4 to 6). */
    private void beginD4c() {
        connection.whenDrained(this, ++generation);
    }

    /**
     * On the loop, the queue drained: D4c starts on this range's connection, if it is still the start's current one
     * and the wait was not invalidated by a loss. Switching delivery to direct and sending the request are one step,
     * granted only while the queue is open: a start stopped after the checks above sends nothing. If the queue is no
     * longer drained, the range waits again. Otherwise it stays in {@code D4C_ENTRY}, and the next connection enters
     * D4c.
     */
    void drainedForD4c(int gen) {
        if (gen != generation || state != State.D4C_ENTRY || !live() || link == null || !connection.isCurrent(link))
            return;
        switch (connection.deliverDirectlyIfDrained()) {
            case GRANTED -> startD4c();
            case WAIT -> connection.whenDrained(this, generation);
            case CLOSED -> {
            } //retired: the start's stop() freezes this range
        }
    }

    private void startD4c() {
        generation++;
        RangeHeader resume = publisher.lastQueued();
        if (resume != null && resume.is(to)) {
            finish();
            return;
        }
        state = State.D4C;
        Point d4cFrom = resume != null ? resume.point() : from;
        publisher.armSeam();
        int gen = generation;
        BlockFetchOwnership.Operation operation = new BlockFetchOwnership.Operation() {
            @Override
            public void batchStarted() {
                if (live(gen))
                    publisher.exposeBatchStarted();
            }

            @Override
            public void block(RangeBlock block) {
                if (live(gen))
                    publisher.publish(block);
            }

            @Override
            public void parsingError(BlockParseRuntimeException e) {
                if (live(gen))
                    publisher.parsingError(e); //today's path: reported in place, and the request goes on
            }

            @Override
            public void done() {
                if (live(gen))
                    finish();
            }

            @Override
            public void noBlocks() {
                if (!live(gen))
                    return;
                state = State.DONE;
                connection.finishing(WindowedRange.this);
                publisher.noBlockFound(WindowedRange.this, d4cFrom, to);
            }
        };
        send(Request.D4C, () -> link.blockFetch.begin(BlockFetchOwnership.Purpose.D4C, d4cFrom, to, operation));
    }

    /**
     * Sends a request unless the start is retired (a lock-free check). True only if the transition that asked may
     * go on: the write was accepted, and the range is still in the same generation and state. False: retired (the
     * range stops here), or the write failed and closed the connection inline ({@link #connectionLost()} already
     * froze the range for its reconnect, which is kept). Either way the caller returns at once.
     */
    private boolean send(Request what, Runnable write) {
        int gen = generation;
        State before = state;
        if (!connection.send(what, write)) {
            stop();
            return false;
        }
        return gen == generation && state == before;
    }

    // ---- common ----

    private void finish() {
        state = State.DONE;
        releaseHeaderCredit();
        if (log.isDebugEnabled())
            log.debug("Range {} .. {} done: {} windows, {} blocks of {} bytes, {} header bytes", from, to, windows,
                    blocksReceived, blockBytesReceived, headerBytesReceived);
        connection.finishing(this);
        publisher.batchDone(this); //queued: the listener may fetch the next range from inside it
    }

    /** Abandons everything in flight: later replies of this generation are ignored. */
    private void releaseHeaderCredit() {
        if (headerCredit > 0)
            connection.releaseFixed(headerCredit);
        headerCredit = 0;
    }

    /** An anchor's body credit, before its request; false: the start is stopped (then the range stopped too). */
    private boolean holdAnchor() {
        releaseAnchor();
        if (connection.reserveAnchor(ANCHOR_BYTES) != DeliveryQueue.Grant.GRANTED) {
            stop();
            return false;
        }
        anchorCredit = ANCHOR_BYTES;
        return true;
    }

    /** The anchor's body was published (its entry now holds it) or dropped. */
    private void releaseAnchor() {
        if (anchorCredit > 0)
            connection.release(anchorCredit);
        anchorCredit = 0;
    }

    private void freeze() {
        generation++;
        releaseHeaderCredit();
        releaseAnchor();
        if (link != null)
            link.blockFetch.abandon();
        heldWindow = null;
        release(reserved); //what the abandoned windows reserved
        windowsInFlight = 0;
        path = null;
        heldFrom = null;
        awaitingFirstReply = false;
    }

    private static boolean same(Point a, Point b) {
        return a.getSlot() == b.getSlot() && Objects.equals(a.getHash(), b.getHash());
    }
}
