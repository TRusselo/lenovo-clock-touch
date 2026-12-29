// SPDX-License-Identifier: MIT
package lenovotouch;

/**
 * Motion gestures from Android's accelerometer, for LineageOS on the clock. It reports the same as the
 * root helper's {@link MotionWatcher} does on Lenovo's system, with the same {@link MotionRecognizer}.
 * Its readings are on the chip's axes ({@link ClockSystem.MotionSource#toChip}).
 */
final class MotionFeed implements ClockSystem.MotionSource.Listener, MotionRecognizer.Listener {
    private static final double GRAVITY = 9.80665;

    private final Bma253Tuner.Listener out;
    private final MotionRecognizer recognizer = new MotionRecognizer(this);
    private volatile boolean streaming;
    private long nextStreamMs = Long.MIN_VALUE;
    private double maxMag;

    MotionFeed(Bma253Tuner.Listener out) {
        this.out = out;
    }

    void configure(Bma253Tuner.MotionConfig m) {
        recognizer.setSlamG(m.slamMg / 1000.0);
        recognizer.setUpright(m.uprightMg[0] / 1000.0, m.uprightMg[1] / 1000.0, m.uprightMg[2] / 1000.0);
    }

    void setStreaming(boolean on) {
        streaming = on;
    }

    void reset() {
        recognizer.reset();
    }

    /** Tells the gravity vector of the last still moment, or {@code null}. */
    void capture() {
        double[] g = recognizer.stillGravity();
        out.onCapture(g == null ? null : new int[] { mg(g[0]), mg(g[1]), mg(g[2]) });
    }

    @Override
    public void onMotion(long tMs, float x, float y, float z) {
        onSample(tMs, x, y, z);
    }

    void onSample(long tMs, float ax, float ay, float az) {
        double x = ax / GRAVITY;
        double y = ay / GRAVITY;
        double z = az / GRAVITY;
        recognizer.onSample(tMs, x, y, z);
        if (!streaming) {
            maxMag = 0;
            return;
        }
        // The last number is the largest |a| since the previous reading, so short peaks show.
        maxMag = Math.max(maxMag, Math.sqrt(x * x + y * y + z * z));
        if (tMs >= nextStreamMs) {
            nextStreamMs = tMs + MotionWatcher.STREAM_EVERY_MS;
            out.onAccel(mg(x), mg(y), mg(z), mg(maxMag));
            maxMag = 0;
        }
    }

    private static int mg(double g) {
        return (int) Math.round(g * 1000.0);
    }

    @Override
    public void onSlam(long tMs, double peakG) {
        out.onSlam(tMs, mg(peakG));
    }

    @Override
    public void onShake(long tMs) {
        out.onShake(tMs);
    }

    @Override
    public void onPose(long tMs, MotionRecognizer.Pose pose, boolean initial) {
        out.onPose(pose, tMs, initial);
    }

    @Override
    public void onStrongMotion(long tMs) {
        out.onStrongMotion(tMs);
    }
}
