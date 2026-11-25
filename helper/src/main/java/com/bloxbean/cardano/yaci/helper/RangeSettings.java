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
 */
record RangeSettings(int securityParameter, int windowBlocks, long windowBytes, int windowsInFlight,
                     int headersInFlight, int headerBuffer, int mutableZoneCapacity) {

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
    }

    static RangeSettings of(LeiosConfig config) {
        return of(config.getSecurityParameter(), config.getWindowBlocks(), config.getWindowBytes(),
                config.getWindowsInFlight(), config.getHeadersInFlight());
    }

    /** With the default windows and headers in flight. */
    static RangeSettings of(int k, int windowBlocks, long windowBytes) {
        LeiosConfig defaults = LeiosConfig.defaultConfig();
        return of(k, windowBlocks, windowBytes, defaults.getWindowsInFlight(), defaults.getHeadersInFlight());
    }

    static RangeSettings of(int k, int windowBlocks, long windowBytes, int windowsInFlight, int headersInFlight) {
        int mutable = k + 2;
        int buffer = Math.max(mutable, headersInFlight + windowBlocks);
        return new RangeSettings(k, windowBlocks, windowBytes, windowsInFlight, headersInFlight, buffer, mutable);
    }
}
