package com.bloxbean.cardano.yaci.helper;

/**
 * The limits of a windowed range (ADR 0018 D4, D5), from {@link LeiosConfig}.
 *
 * @param securityParameter   k: blocks above {@code to.blockNo − k} form the mutable zone
 * @param windowBlocks        W, the most blocks per BlockFetch window
 * @param windowBytes         B, the most body bytes per window (not applied to Byron, whose headers give no size)
 * @param headersInFlight     the most {@code RequestNext} outstanding
 * @param headerBuffer        the most headers buffered: max(2,000, k + 2)
 * @param mutableZoneCapacity the most headers the mutable zone may hold before verification: k + 2 (k blocks and
 *                            up to two Byron epoch-boundary blocks); a zone that needs more goes to D4c
 */
record RangeSettings(int securityParameter, int windowBlocks, long windowBytes, int headersInFlight, int headerBuffer,
                     int mutableZoneCapacity) {
    static final int HEADERS_IN_FLIGHT = 100;
    static final int MIN_HEADER_BUFFER = 2_000;

    RangeSettings {
        if (securityParameter < 1)
            throw new IllegalArgumentException("securityParameter must be at least 1: " + securityParameter);
        if (windowBlocks < 1)
            throw new IllegalArgumentException("windowBlocks must be at least 1: " + windowBlocks);
        if (windowBytes < 1)
            throw new IllegalArgumentException("windowBytes must be at least 1: " + windowBytes);
        if (headerBuffer < mutableZoneCapacity)
            throw new IllegalArgumentException("The header buffer must hold the mutable zone");
    }

    static RangeSettings of(LeiosConfig config) {
        return of(config.getSecurityParameter(), config.getWindowBlocks(), config.getWindowBytes());
    }

    static RangeSettings of(int k, int windowBlocks, long windowBytes) {
        int mutable = k + 2;
        return new RangeSettings(k, windowBlocks, windowBytes, HEADERS_IN_FLIGHT, Math.max(MIN_HEADER_BUFFER, mutable),
                mutable);
    }
}
