// SPDX-License-Identifier: MIT
package lenovotouch;

/**
 * Drops tap-interrupt taps that a slam or shake caused.
 *
 * <p>The BMA253 tap interrupt also fires for slams, shakes and setting the clock down hard (it fired
 * 3 times per slam and 9 times for two shakes in the 2026-11-29 recording). The root helper reports
 * "strong motion" the moment |a| reaches the slam strength or a burst starts, and the plugin feeds
 * it here. A tap is dropped from {@value #BEFORE_MS} ms before strong motion until
 * {@value #AFTER_MS} ms after the last one, and a tap sequence is dropped if strong motion came at
 * any point from {@value #BEFORE_MS} ms before its first tap.
 *
 * <p>Times are monotonic milliseconds from {@code SystemClock.elapsedRealtime()}, which both the
 * helper's report and SparrowService's tap time use.
 */
public final class MotionGuard {
    public static final long BEFORE_MS = 100L;
    public static final long AFTER_MS = 1000L;
    private static final long NEVER = Long.MIN_VALUE;

    private long lastStrongMs = NEVER;

    public synchronized void onStrongMotion(long tMs) {
        if (lastStrongMs == NEVER || tMs > lastStrongMs) lastStrongMs = tMs;
    }

    /** A single raw tap at {@code tapMs} came with or just after strong motion. */
    public synchronized boolean blocksTap(long tapMs) {
        if (lastStrongMs == NEVER) return false;
        long d = tapMs - lastStrongMs;
        return d >= -BEFORE_MS && d <= AFTER_MS;
    }

    /** Strong motion happened since shortly before the sequence's first tap. */
    public synchronized boolean motionSince(long firstTapMs) {
        return lastStrongMs != NEVER && lastStrongMs >= firstTapMs - BEFORE_MS;
    }

    public synchronized void reset() {
        lastStrongMs = NEVER;
    }
}
