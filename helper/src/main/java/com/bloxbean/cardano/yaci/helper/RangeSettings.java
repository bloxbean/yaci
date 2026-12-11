package com.bloxbean.cardano.yaci.helper;

/**
 * The limits of a windowed range (ADR 0018 D4, D5), from {@link LeiosConfig}.
 *
 * @param securityParameter   k: blocks above {@code to.blockNo − k} form the mutable zone
 * @param windowBlocks        W, the most blocks per BlockFetch window
 * @param windowBytes         B, the most block-body bytes per window. Byron headers give no size: a Byron block
 *                            counts as the average size of the Byron blocks the range has received
 * @param windowsInFlight     the most windows requested and not yet fully received (BlockFetch pipelining)
 * @param headersInFlight     the most {@code RequestNext} outstanding
 * @param headerBuffer        the most headers held, in flight and buffered: headersInFlight + W, and at least k + 2
 * @param mutableZoneCapacity the most headers the mutable zone may hold before verification: k + 2 (k blocks and
 *                            up to two Byron epoch-boundary blocks); a zone that needs more goes to D4c
 * <p>
 * {@link #of(LeiosConfig)} also checks the delivery budget against them (D5): it must hold the header buffer
 * ({@link #MAX_HEADER_BYTES} each), which a streaming range reserves, and one window.
 */
record RangeSettings(int securityParameter, int windowBlocks, long windowBytes, int windowsInFlight,
                     int headersInFlight, int headerBuffer, int mutableZoneCapacity, int leiosFetchMaxInFlight,
                     long leiosFetchMaxInFlightBytes, int prefetchBudgetPercent) {
    /** The largest header the budget check counts: mainnet's {@code maxBlockHeaderSize}. */
    static final long MAX_HEADER_BYTES = 1_100;

    RangeSettings {
        if (securityParameter < 1)
            throw new IllegalArgumentException("securityParameter must be at least 1: " + securityParameter);
        if (windowBlocks < 1)
            throw new IllegalArgumentException("windowBlocks must be at least 1: " + windowBlocks);
        if (windowBytes < 1)
            throw new IllegalArgumentException("windowBytes must be at least 1: " + windowBytes);
        if (windowsInFlight < 1)
            throw new IllegalArgumentException("windowsInFlight must be at least 1: " + windowsInFlight);
        if (headersInFlight < 1)
            throw new IllegalArgumentException("headersInFlight must be at least 1: " + headersInFlight);
        if (headerBuffer < mutableZoneCapacity)
            throw new IllegalArgumentException("The header buffer must hold the mutable zone");
        if (leiosFetchMaxInFlight < 1 || leiosFetchMaxInFlightBytes < 1)
            throw new IllegalArgumentException("The LeiosFetch caps must be at least 1");
        if (prefetchBudgetPercent < 0 || prefetchBudgetPercent > 100)
            throw new IllegalArgumentException("prefetchBudgetPercent must be 0 to 100: " + prefetchBudgetPercent);
    }

    /**
     * The most headers a range holds at once, which its header stage reserves (D5). The buffer and the requests in
     * flight together stay within {@link #headerBuffer()} ({@code RangeHeaderPath.headersWanted}); headers taken
     * into windows leave the buffer, and at most {@link #windowsInFlight()} windows hold them: those in flight, and
     * one refused while fewer are (it is only taken then), of at most {@link #windowBlocks()} headers each.
     */
    long retainedHeaders() {
        return headerBuffer + (long) windowsInFlight * windowBlocks;
    }

    static RangeSettings of(LeiosConfig config) {
        RangeSettings settings = of(config.getSecurityParameter(), config.getWindowBlocks(), config.getWindowBytes(),
                config.getWindowsInFlight(), config.getHeadersInFlight()).withLeiosFetch(
                config.getLeiosFetchMaxInFlight(), config.getLeiosFetchMaxInFlightBytes(),
                config.getPrefetchBudgetPercent());
        settings.checkBudget(config.getDeliveryBudgetBytes());
        return settings;
    }

    /**
     * The window part of {@code budget} (D5: what the prefetch part leaves) must hold the header buffer and one window,
     * so the header stage's fixed reservation always fits there.
     *
     * @throws IllegalArgumentException if it cannot
     */
    void checkBudget(long budget) {
        long needed;
        try {
            needed = Math.addExact(Math.multiplyExact(MAX_HEADER_BYTES, retainedHeaders()), windowBytes);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("securityParameter and windowBytes are too large", e);
        }
        long windowPart = budget - DeliveryQueue.prefetchPart(budget, prefetchBudgetPercent);
        if (budget <= 0 || windowPart < needed)
            throw new IllegalArgumentException("The window part of deliveryBudgetBytes (" + windowPart + " of "
                    + budget + ", with prefetchBudgetPercent " + prefetchBudgetPercent + ") must be at least "
                    + needed + " (the headers a range holds: the header buffer, headersInFlight + windowBlocks and at "
                    + "least k + 2, and windowsInFlight windows of windowBlocks; " + MAX_HEADER_BYTES
                    + " bytes each, and one window of windowBytes)");
    }

    /** With the default windows and headers in flight. */
    static RangeSettings of(int k, int windowBlocks, long windowBytes) {
        LeiosConfig defaults = LeiosConfig.defaultConfig();
        return of(k, windowBlocks, windowBytes, defaults.getWindowsInFlight(), defaults.getHeadersInFlight());
    }

    static RangeSettings of(int k, int windowBlocks, long windowBytes, int windowsInFlight, int headersInFlight) {
        int mutable;
        int buffer;
        try {
            mutable = Math.addExact(k, 2);
            buffer = Math.max(mutable, Math.addExact(headersInFlight, windowBlocks));
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("securityParameter, headersInFlight or windowBlocks are too large", e);
        }
        LeiosConfig defaults = LeiosConfig.defaultConfig();
        return new RangeSettings(k, windowBlocks, windowBytes, windowsInFlight, headersInFlight, buffer, mutable,
                defaults.getLeiosFetchMaxInFlight(), defaults.getLeiosFetchMaxInFlightBytes(),
                defaults.getPrefetchBudgetPercent());
    }

    /** These settings with other LeiosFetch caps and prefetch share (D3, D5). */
    RangeSettings withLeiosFetch(int maxInFlight, long maxInFlightBytes, int prefetchPercent) {
        return new RangeSettings(securityParameter, windowBlocks, windowBytes, windowsInFlight, headersInFlight,
                headerBuffer, mutableZoneCapacity, maxInFlight, maxInFlightBytes, prefetchPercent);
    }
}
