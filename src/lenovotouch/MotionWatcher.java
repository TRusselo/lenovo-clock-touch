// SPDX-License-Identifier: MIT
package lenovotouch;

import android.os.SystemClock;

/**
 * Root-helper side of the motion gestures: polls the BMA253 and runs {@link MotionRecognizer}.
 *
 * <p>Reads the three axes in one I2C transfer every {@code periodMs} on its own thread, using its own
 * fd on {@code /dev/i2c-0}. Reads never write the chip. The range register is re-read every
 * {@value #RANGE_CHECK_MS} ms because sensitivity level 9 switches the chip to +/-2g, and Lenovo's
 * Things app can reset it. Lines it prints (times are {@code SystemClock.elapsedRealtime()}):
 * <pre>
 *   motion-ready &lt;countsPerG&gt; &lt;periodMs&gt;    motion-unavailable &lt;errno&gt;
 *   motion strong &lt;t&gt;    motion slam &lt;t&gt; &lt;peakMg&gt;    motion shake &lt;t&gt;
 *   pose &lt;upright|face_down|left|right&gt; &lt;t&gt; [initial]
 *   accel &lt;xMg&gt; &lt;yMg&gt; &lt;zMg&gt;   (only while streaming, about 5 per second)
 *   capture &lt;xMg&gt; &lt;yMg&gt; &lt;zMg&gt;    capture-failed
 * </pre>
 */
final class MotionWatcher implements MotionRecognizer.Listener {
    interface Out {
        void emit(String line);
    }

    static final int DEFAULT_PERIOD_MS = 20;
    static final long RANGE_CHECK_MS = 10_000L;
    static final long RETRY_MS = 10_000L;
    static final long STREAM_EVERY_MS = 200L;

    private final Out out;
    private final MotionRecognizer recognizer = new MotionRecognizer(this);
    private final int periodMs;
    private volatile boolean streaming;
    private volatile long streamEveryMs = STREAM_EVERY_MS;
    private volatile boolean running;
    private volatile Thread thread;

    MotionWatcher(Out out, int periodMs) {
        this.out = out;
        this.periodMs = Math.max(5, periodMs);
    }

    synchronized void start() {
        if (running) return;
        running = true;
        recognizer.reset();
        thread = new Thread(this::loop, "bma253-motion");
        thread.setDaemon(true);
        thread.start();
    }

    synchronized void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    boolean isRunning() {
        return running;
    }

    void setStreaming(boolean on) {
        streaming = on;
    }

    /** For the test mode: stream every sample instead of about 5 a second. */
    void setStreamEveryMs(long ms) {
        streamEveryMs = Math.max(0L, ms);
    }

    void setSlamMg(int mg) {
        recognizer.setSlamG(mg / 1000.0);
    }

    void setUpright(int xMg, int yMg, int zMg) {
        recognizer.setUpright(xMg / 1000.0, yMg / 1000.0, zMg / 1000.0);
    }

    /** Prints the gravity vector of the last still period, for "Set current position as upright". */
    void capture() {
        double[] g = recognizer.stillGravity();
        if (g == null || !running) {
            out.emit("capture-failed");
        } else {
            out.emit("capture " + mg(g[0]) + " " + mg(g[1]) + " " + mg(g[2]));
        }
    }

    private void loop() {
        int[] raw = new int[3];
        int fd = -1;
        int countsPerG = 0;
        long nextRange = 0;
        long nextStream = 0;
        long next = SystemClock.elapsedRealtime();
        int lastError = 0;
        double maxMag = 0;
        try {
            while (running && thread == Thread.currentThread()) {
                long now = SystemClock.elapsedRealtime();
                if (fd < 0) {
                    fd = Bma253Native.openAccel();
                    if (fd < 0) {
                        if (fd != lastError) out.emit("motion-unavailable " + fd);
                        lastError = fd;
                        Thread.sleep(RETRY_MS);
                        next = SystemClock.elapsedRealtime();
                        continue;
                    }
                    nextRange = 0;
                }
                if (now >= nextRange) {
                    int range = Bma253Native.readRange(fd);
                    int cpg = range < 0 ? 0 : Bma253Native.countsPerG(range);
                    if (cpg == 0) {
                        Bma253Native.close(fd);
                        fd = -1;
                        int err = range < 0 ? range : -22;
                        if (err != lastError) out.emit("motion-unavailable " + err);
                        lastError = err;
                        Thread.sleep(RETRY_MS);
                        next = SystemClock.elapsedRealtime();
                        continue;
                    }
                    if (cpg != countsPerG || lastError != 0) {
                        countsPerG = cpg;
                        lastError = 0;
                        out.emit("motion-ready " + countsPerG + " " + periodMs);
                    }
                    nextRange = now + RANGE_CHECK_MS;
                }
                int rc = Bma253Native.readAccel(fd, raw);
                if (rc < 0) {
                    Bma253Native.close(fd);
                    fd = -1;
                    if (rc != lastError) out.emit("motion-unavailable " + rc);
                    lastError = rc;
                    continue;
                }
                double x = raw[0] / (double) countsPerG;
                double y = raw[1] / (double) countsPerG;
                double z = raw[2] / (double) countsPerG;
                recognizer.onSample(now, x, y, z);
                maxMag = Math.max(maxMag, Math.sqrt(x * x + y * y + z * z));
                if (streaming && now >= nextStream) {
                    nextStream = now + streamEveryMs;
                    // The 4th number is the largest |a| since the previous line, so short peaks show.
                    out.emit("accel " + mg(x) + " " + mg(y) + " " + mg(z) + " " + mg(maxMag));
                    maxMag = 0;
                }

                next += periodMs;
                long sleep = next - SystemClock.elapsedRealtime();
                if (sleep > 0) {
                    Thread.sleep(sleep);
                } else if (sleep < -10L * periodMs) {
                    next = SystemClock.elapsedRealtime(); // fell far behind: don't burst to catch up
                }
            }
        } catch (InterruptedException ignored) {
            // stop()
        } finally {
            if (fd >= 0) Bma253Native.close(fd);
        }
    }

    private static int mg(double g) {
        return (int) Math.round(g * 1000.0);
    }

    @Override
    public void onSlam(long tMs, double peakG) {
        out.emit("motion slam " + tMs + " " + mg(peakG));
    }

    @Override
    public void onShake(long tMs) {
        out.emit("motion shake " + tMs);
    }

    @Override
    public void onPose(long tMs, MotionRecognizer.Pose pose, boolean initial) {
        out.emit("pose " + pose.wire + " " + tMs + (initial ? " initial" : ""));
    }

    @Override
    public void onBurst(long tMs, double peakG, double minG, long durationMs, int excursions, boolean turned) {
        out.emit("burst " + tMs + " peak " + mg(peakG) + " min " + mg(minG) + " dur " + durationMs
            + " exc " + excursions + (turned ? " turned" : ""));
    }

    @Override
    public void onStrongMotion(long tMs) {
        out.emit("motion strong " + tMs);
    }
}
