// SPDX-License-Identifier: MIT
package lenovotouch;

/**
 * Turns the clock's proximity readings into a "Cover top" gesture.
 *
 * <p>The LTR-578 sits in the clock's top edge. Lenovo's driver reports raw IR counts (not cm) at
 * most every 600 ms, and only on change. Measured 2026-12-01: nothing near 39-55, hand at 1-2 cm
 * 96-182, 3 cm about 75, 5 cm 55-67, touching 600-1000. Waves at any speed gave at most one weak
 * reading, so only covering works.
 *
 * <p>The gesture fires when {@value #NEAR_READINGS} readings in a row are at least
 * {@value #NEAR_COUNTS}, so a quick tap on the top edge (one reading at most) doesn't count. It
 * re-arms once a reading drops below {@value #CLEAR_COUNTS}.
 */
public final class CoverRecognizer {
    public static final int NEAR_COUNTS = 90;
    public static final int CLEAR_COUNTS = 70;
    public static final int NEAR_READINGS = 2;
    /**
     * The driver reports only changes, so a hand held perfectly still may send one reading and then
     * nothing. {@link #onIdle} counts a "near" reading that stood this long as the next one.
     */
    public static final long STILL_NEAR_MS = 900;

    public interface Listener {
        void onCover(long tMs);
    }

    private final Listener listener;
    private int nearRun;
    private boolean fired;
    private long lastMs = Long.MIN_VALUE;
    private float last = Float.NaN;

    public CoverRecognizer(Listener listener) {
        this.listener = listener;
    }

    /** Feeds one proximity reading (raw counts) taken at monotonic time {@code tMs}. */
    public void onReading(long tMs, float counts) {
        boolean fire = false;
        synchronized (this) {
            lastMs = tMs;
            last = counts;
            if (counts >= NEAR_COUNTS) {
                nearRun++;
                if (!fired && nearRun >= NEAR_READINGS) {
                    fired = true;
                    fire = true;
                }
            } else {
                nearRun = 0;
                if (counts < CLEAR_COUNTS) fired = false;
            }
        }
        if (fire) listener.onCover(tMs);
    }

    /** Call about {@link #STILL_NEAR_MS} after a reading: an unchanged "near" counts again. */
    public void onIdle(long nowMs) {
        float v;
        synchronized (this) {
            if (Float.isNaN(last) || last < NEAR_COUNTS || nowMs - lastMs < STILL_NEAR_MS) return;
            v = last;
        }
        onReading(nowMs, v);
    }

    /** True if the last reading was "near": something is over the top edge now. */
    public synchronized boolean isCovered() {
        return !Float.isNaN(last) && last >= NEAR_COUNTS;
    }

    public synchronized float lastReading() {
        return last;
    }

    public synchronized void reset() {
        nearRun = 0;
        fired = false;
        lastMs = Long.MIN_VALUE;
        last = Float.NaN;
    }
}
