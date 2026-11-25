package com.bloxbean.cardano.yaci.core.protocol;

/**
 * The stall clock of one mini-protocol on one connection (ADR 0018 D3, "Stalls").
 * <ul>
 *   <li>It is armed while requests that expect a finite reply are outstanding. It starts when the first of them is
 *       written.</li>
 *   <li>Only bytes received for that protocol count as progress, so keep-alive replies cannot hide a stalled
 *       request.</li>
 * </ul>
 * A watchdog reads {@link #lastProgressNanos()} while the clock {@link #isArmed()}. The peer has made no progress
 * since then, apart from time the watchdog spends in listener callbacks, which it excludes itself.
 * <p>
 * The owner updates the clock on the connection's event loop; any thread may read it.
 */
public final class StallClock {
    private volatile boolean armed;
    private volatile long lastProgressNanos;

    /** A request that expects a reply was written: starts the clock if nothing was outstanding. */
    public void requestWritten(long nowNanos) {
        if (!armed) {
            lastProgressNanos = nowNanos;
            armed = true;
        }
    }

    /** Bytes for this protocol arrived. */
    public void bytesReceived(long nowNanos) {
        lastProgressNanos = nowNanos;
    }

    /** No request is outstanding any more. */
    public void disarm() {
        armed = false;
    }

    /** True while a request that expects a reply is outstanding. */
    public boolean isArmed() {
        return armed;
    }

    /**
     * The {@link System#nanoTime()} of the last progress: the write that armed the clock, or the last bytes received
     * since. Compare it with another {@code nanoTime} by subtraction.
     */
    public long lastProgressNanos() {
        return lastProgressNanos;
    }
}
