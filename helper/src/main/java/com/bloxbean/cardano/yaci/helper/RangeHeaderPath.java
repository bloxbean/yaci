package com.bloxbean.cardano.yaci.helper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The verified header path of a windowed range, from its start block to {@code to} (ADR 0018 D4, I-Range). Plain
 * data, no I/O: the range feeds it headers in ChainSync order and takes windows from it.
 * <ul>
 *   <li>Each header must extend the path (its parent is the path's last block), and must not pass {@code to}: no
 *       higher block number, no later slot, and at {@code to}'s slot only {@code to} itself or the Byron
 *       epoch-boundary block that shares it. Anything else means the peer has left {@code to}'s chain.</li>
 *   <li><b>Final zone</b>, block number at or below {@code F = to.blockNo − k}: windowed at once.</li>
 *   <li><b>Mutable zone</b>, above {@code F}: held until the path reaches {@code to}'s hash. At most k + 2 such
 *       headers, {@code to} included; a zone that needs more goes to D4c as soon as that shows.</li>
 *   <li>{@link #headersWanted()} keeps requests from passing {@code to}: never more than the blocks left before it,
 *       and one more at equal block number, for a Byron epoch-boundary block. Headers in flight and buffered
 *       together stay within the header buffer.</li>
 * </ul>
 */
final class RangeHeaderPath {
    enum Verdict {
        /** On the path, before {@code to}. */
        EXTENDED,
        /** The header is {@code to}: the whole path is verified. */
        REACHED_TO,
        /** The peer left {@code to}'s chain, or the header comes after {@code to}. */
        OFF_PATH,
        /** The mutable zone needs more than its capacity. */
        MUTABLE_ZONE_FULL
    }

    private final RangeHeader to;
    private final long finalZoneTop;
    private final RangeSettings settings;
    private final ArrayDeque<RangeHeader> buffered = new ArrayDeque<>();
    private RangeHeader last;
    private int mutableZoneHeaders;
    private boolean reachedTo;
    /** The buffered headers that may be windowed now, from the front, with their known body bytes and Byron count. */
    private int ready;
    private long readyBytes;
    private int readyByron;

    /**
     * @param start     the block the path starts from: already delivered, or {@code from} when {@code heldStart}
     * @param heldStart true if {@code start} is not yet delivered: a {@code from} in the mutable zone, whose body the
     *                  range holds until the path reaches {@code to}. It counts in the mutable zone and is never
     *                  windowed.
     * @param to        {@code to}'s header, from the {@code [to, to]} anchor
     */
    RangeHeaderPath(RangeHeader start, boolean heldStart, RangeHeader to, RangeSettings settings) {
        this.to = to;
        this.settings = settings;
        this.finalZoneTop = to.blockNo() - settings.securityParameter();
        this.last = start;
        if (heldStart && isMutable(start))
            mutableZoneHeaders++;
        this.reachedTo = start.is(to.point());
    }

    /** F: blocks at or below it are final, those above it in the mutable zone. */
    long finalZoneTop() {
        return finalZoneTop;
    }

    boolean reachedTo() {
        return reachedTo;
    }

    int bufferedCount() {
        return buffered.size();
    }

    /**
     * Adds the next header of the stream. The mutable zone is full when its last place is taken by a header that is
     * not {@code to}: at that point no further header could be held, so the range goes to D4c instead of waiting.
     */
    Verdict accept(RangeHeader header) {
        if (reachedTo || !Objects.equals(header.prevHash(), last.hash()) || passesTo(header))
            return Verdict.OFF_PATH;
        boolean isTo = header.is(to.point());
        if (isMutable(header) && ++mutableZoneHeaders >= settings.mutableZoneCapacity() && !isTo)
            return Verdict.MUTABLE_ZONE_FULL;
        buffered.add(header);
        last = header;
        if (isTo) {
            reachedTo = true;
            ready = 0;
            readyBytes = 0;
            readyByron = 0;
            buffered.forEach(this::addReady); //the whole path is verified: every buffered header may go
            return Verdict.REACHED_TO;
        }
        if (ready == buffered.size() - 1 && !isMutable(header))
            addReady(header); //final zone, with nothing waiting before it
        return Verdict.EXTENDED;
    }

    private boolean passesTo(RangeHeader header) {
        if (header.blockNo() > to.blockNo() || header.slot() > to.slot())
            return true;
        //on one chain only a Byron epoch-boundary block shares a slot with another block: its successor
        return header.slot() == to.slot() && !header.is(to.point()) && !header.epochBoundary();
    }

    private boolean isMutable(RangeHeader header) {
        return header.blockNo() > finalZoneTop;
    }

    /**
     * How many headers may be outstanding now: the blocks left before {@code to} (one more at equal block number,
     * for a Byron epoch-boundary block), within the in-flight cap and the buffer's room.
     */
    int headersWanted() {
        if (reachedTo)
            return 0;
        long left = Math.max(1, to.blockNo() - last.blockNo());
        int room = settings.headerBuffer() - buffered.size();
        return (int) Math.max(0, Math.min(left, Math.min(settings.headersInFlight(), room)));
    }

    /**
     * Takes the next window: buffered headers from the front, final-zone ones only until the path reached
     * {@code to}, at most W blocks and B bytes (always at least one block).
     *
     * @param byronBlockBytes the size to count for a Byron block, whose header gives none
     * @param fullOnly        take it only if it is full: it reached W or B, or it ends where no later header could
     *                        join it (the mutable zone before {@code to} is reached, or {@code to})
     * @return the window's headers in chain order; empty if none may be fetched yet
     */
    List<RangeHeader> takeWindow(long byronBlockBytes, boolean fullOnly) {
        if (ready == 0 || (fullOnly && !readyIsFull(byronBlockBytes)))
            return List.of();
        List<RangeHeader> window = new ArrayList<>();
        long bytes = 0;
        while (ready > 0 && window.size() < settings.windowBlocks()) {
            long size = size(buffered.peek(), byronBlockBytes);
            if (!window.isEmpty() && bytes + size > settings.windowBytes())
                break;
            bytes += size;
            RangeHeader taken = buffered.poll();
            window.add(taken);
            ready--;
            if (taken.bodySize() > 0)
                readyBytes -= taken.bodySize();
            else
                readyByron--;
        }
        return window;
    }

    /** A full window is ready: W blocks or B bytes, or it ends where no later header can join it. */
    private boolean readyIsFull(long byronBlockBytes) {
        return reachedTo || ready < buffered.size() || ready >= settings.windowBlocks()
                || readyBytes + readyByron * byronBlockBytes >= settings.windowBytes();
    }

    private void addReady(RangeHeader header) {
        ready++;
        if (header.bodySize() > 0)
            readyBytes += header.bodySize();
        else
            readyByron++;
    }

    private static long size(RangeHeader header, long byronBlockBytes) {
        return header.bodySize() > 0 ? header.bodySize() : byronBlockBytes;
    }
}
