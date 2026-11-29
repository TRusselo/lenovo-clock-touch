// SPDX-License-Identifier: MIT
package lenovotouch;

/**
 * Decides whether an accelerometer tap was really a finger on the screen.
 *
 * <p>On the clock, a firm poke on the screen also trips the BMA253 tap interrupt. Measured on a
 * Gen 1 clock (2026-11-29): 7 of 11 screen pokes produced a Lenovo tap, 8-149 ms after the
 * touchscreen reported the touch. Ignoring taps from {@value #DEFAULT_MARGIN_MS} ms before a
 * touch-down until {@value #DEFAULT_MARGIN_MS} ms after the last finger lifts removed all 7 and
 * kept all 9 real taps on the top of the clock.
 *
 * <p>Times are monotonic milliseconds from one clock (the plugin uses {@code SystemClock.elapsedRealtime()}).
 */
public final class TouchGuard {
    public static final long DEFAULT_MARGIN_MS = 300L;
    private static final long NEVER = Long.MIN_VALUE;

    private final long marginMs;
    private boolean down;
    private long lastDownMs = NEVER;
    private long lastUpMs = NEVER;

    public TouchGuard() {
        this(DEFAULT_MARGIN_MS);
    }

    public TouchGuard(long marginMs) {
        this.marginMs = Math.max(0L, marginMs);
    }

    public synchronized void onTouch(boolean isDown, long nowMs) {
        if (isDown) {
            if (!down) lastDownMs = nowMs;
            down = true;
        } else if (down) {
            down = false;
            lastUpMs = nowMs;
        }
    }

    /** A single raw tap at {@code tapMs} should be dropped: a finger is down, or one just lifted. */
    public synchronized boolean blocksTap(long tapMs) {
        if (down) return true;
        return lastUpMs != NEVER && tapMs >= lastUpMs && tapMs - lastUpMs < marginMs;
    }

    /**
     * A tap sequence that started at {@code firstTapMs} should be dropped because a touch began
     * shortly before it or at any point since (the tap interrupt can arrive before the touch report).
     */
    public synchronized boolean touchedSince(long firstTapMs) {
        if (down) return true;
        return lastDownMs != NEVER && lastDownMs >= firstTapMs - marginMs;
    }

    public synchronized void reset() {
        down = false;
        lastDownMs = NEVER;
        lastUpMs = NEVER;
    }
}
