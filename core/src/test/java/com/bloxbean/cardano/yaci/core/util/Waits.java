package com.bloxbean.cardano.yaci.core.util;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.concurrent.locks.LockSupport;

/**
 * Bounded waits for tests, instead of sleeping: poll a condition until it holds or a deadline passes, or wait a
 * bounded time for something that must not happen.
 */
public final class Waits {
    private static final Duration DEFAULT_INTERVAL = Duration.ofMillis(10);

    private Waits() {
    }

    /** Whether {@code condition} holds within {@code timeout}, polled every few milliseconds. */
    public static boolean within(Duration timeout, BooleanSupplier condition) {
        return within(timeout, DEFAULT_INTERVAL, condition);
    }

    /** Whether {@code condition} holds within {@code timeout}, polled every {@code interval}. */
    public static boolean within(Duration timeout, Duration interval, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return false;
            }
            LockSupport.parkNanos(Math.min(left, interval.toNanos()));
            if (Thread.currentThread().isInterrupted()) {
                throw new AssertionError("interrupted while waiting");
            }
        }
        return true;
    }

    /** Waits until {@code condition} holds; fails the test if it does not within {@code timeout}. */
    public static void await(Duration timeout, BooleanSupplier condition, String what) {
        if (!within(timeout, condition)) {
            throw new AssertionError("timed out after " + timeout + " waiting for " + what);
        }
    }

    /**
     * Waits up to {@code window} for {@code channel} to become readable, so a wrong reply has time to arrive, and
     * returns what a read then gets: 0 when nothing arrived, -1 when the peer closed, 1 when a byte was written.
     * The channel is left in blocking mode.
     */
    public static int readWithin(SocketChannel channel, Duration window) throws IOException {
        channel.configureBlocking(false);
        try {
            try (Selector selector = Selector.open()) {
                channel.register(selector, SelectionKey.OP_READ);
                selector.select(Math.max(1, window.toMillis()));
            } // closing the selector deregisters the channel
            return channel.read(ByteBuffer.allocate(1));
        } finally {
            channel.configureBlocking(true);
        }
    }
}
