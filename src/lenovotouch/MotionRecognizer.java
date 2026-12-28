// SPDX-License-Identifier: MIT
package lenovotouch;

/**
 * Turns BMA253 samples into Slam, Shake and pose (Face down, Left side, Right side, Upright) events.
 *
 * <p>Plain Java with no Android dependencies, so it runs inside the root helper and in unit tests.
 * Samples are in g, in the chip's own axes (Lenovo's Things app logs X and Y negated). Standing
 * normally on its stand the clock reads about (+0.92, -0.01, +0.385) g: +X is "down" and the clock
 * leans back about 23 degrees.
 *
 * <p>Detection, tuned on a recording of taps, knocks, slams, shakes and poses (2026-11-29):
 * <ul>
 *   <li><b>Burst</b>: a run of samples deviating more than {@value #EXCURSION_G} g from 1 g, closed
 *       after {@value #BURST_END_MS} ms without one. Taps on the top (1.4 to 1.7 g, dipping to about
 *       0.5 g) and knocks on the table never get that far.</li>
 *   <li><b>Shake</b>: a burst with at least {@value #SHAKE_EXCURSIONS} excursions, at least two of
 *       them reversing direction, within {@value #SHAKE_WINDOW_MS} ms. Fires as soon as that is
 *       true, not when the shaking stops.</li>
 *   <li><b>Slam</b>: the clock is picked up and brought down hard. A burst that ends without being a
 *       shake, peaked at or above the slam strength (default {@value #DEFAULT_SLAM_G} g), was preceded
 *       by a pick-up (|a| under {@value #PRE_LOW_G} g or a tilt over {@value #PRE_TILT_DEGREES} degrees
 *       in the {@value #PRE_WINDOW_MS} ms before), and left the clock in the same position. Firm taps
 *       reach 2.9 g on a resting clock, so the pick-up is what tells them apart.</li>
 *   <li><b>Strong motion</b>: reported at once when, after a pick-up, |a| reaches the slam strength or
 *       a burst starts, and whenever the clock points more than {@value #PRE_TILT_DEGREES} degrees away
 *       from where it last rested (being turned, or set back down in another position), so the plugin
 *       can drop the tap-interrupt taps that a slam, shake or set-down causes. A clock resting in any
 *       position, upright or on a side, still takes taps.</li>
 *   <li><b>Pose</b>: once the clock has been still for {@value #STILL_MS} ms (|a| within 0.85 to
 *       1.15 g, each axis within {@value #STILL_SPREAD_G} g), its gravity vector is compared with the
 *       reference vectors. Within {@value #POSE_MAX_DEGREES} degrees counts as that pose. A pose fires
 *       only when it differs from the last one, never for the first pose after start, and not within
 *       {@value #POSE_HOLDOFF_MS} ms of a slam or shake.</li>
 * </ul>
 */
public final class MotionRecognizer {
    public static final double DEFAULT_SLAM_G = 1.9;
    public static final double MIN_SLAM_G = 1.5;
    public static final double MAX_SLAM_G = 3.5;

    static final double EXCURSION_G = 0.8;
    static final double EXCURSION_END_G = 0.4;
    static final long BURST_END_MS = 400;
    static final int SHAKE_EXCURSIONS = 4;
    static final long SHAKE_WINDOW_MS = 1500;
    static final long SLAM_REFRACTORY_MS = 1500;
    static final long SHAKE_REFRACTORY_MS = 2000;
    static final long STRONG_REPEAT_MS = 250;
    static final long STILL_MS = 1000;
    static final double STILL_MIN_G = 0.85;
    static final double STILL_MAX_G = 1.15;
    static final double STILL_SPREAD_G = 0.1;
    static final double POSE_MAX_DEGREES = 30.0;
    static final long POSE_HOLDOFF_MS = 2000;
    /** A gap this long between samples (e.g. the helper was paused) restarts stillness tracking. */
    static final long MAX_SAMPLE_GAP_MS = 250;
    /**
     * Slams and shakes start with the clock lifted or tilted: in the 500 ms before the hit |a| drops
     * under 0.75 g or gravity swings more than 25 degrees, for {@link #LIFTED_SAMPLES} samples in a
     * row. Taps (even 2.2 g ones) hit a clock at rest. It rings after a firm one, which looks the same
     * for up to 3 samples, or 6 where the next tap comes on top, and must not make a double or triple tap
     * a slam. The recorded pick-ups before a slam last 12 samples or more.
     * The last 40 ms are left out because a tap's own leading edge can dip there.
     */
    static final long PRE_WINDOW_MS = 500;
    static final long PRE_SKIP_MS = 40;
    static final double PRE_LOW_G = 0.75;
    static final double PRE_TILT_DEGREES = 25.0;
    static final int LIFTED_SAMPLES = 7;
    /** After a pick-up within a burst, this much is the landing, even where the first jerk was harder. */
    static final double LANDING_G = 1.5;
    /** Samples in a row pointing away from the last rest position before it counts as being moved. */
    static final int TURNED_SAMPLES = 7;
    private int turnedRun;

    public enum Pose {
        UPRIGHT("upright", "Upright"),
        FACE_DOWN("face_down", "Face down"),
        LEFT_SIDE("left", "Left side"),
        RIGHT_SIDE("right", "Right side");

        public final String wire;
        public final String label;

        Pose(String wire, String label) {
            this.wire = wire;
            this.label = label;
        }

        public static Pose fromWire(String s) {
            for (Pose p : values()) {
                if (p.wire.equals(s)) return p;
            }
            return null;
        }
    }

    public interface Listener {
        void onSlam(long tMs, double peakG);
        void onShake(long tMs);
        /** {@code initial} is true for the first pose after start, which is not a gesture. */
        void onPose(long tMs, Pose pose, boolean initial);
        /** |a| reached the slam strength or a burst started: taps around now are probably not taps. */
        void onStrongMotion(long tMs);

        /** Diagnostics: a burst ended. {@code turned} means the clock ended up in another position. */
        default void onBurst(long tMs, double peakG, double minG, long durationMs, int excursions, boolean turned) {}
    }

    /** Default upright gravity vector in chip axes, measured on the clock's stand. */
    public static final double[] DEFAULT_UPRIGHT = { 0.92, -0.01, 0.385 };
    private static final double[] FACE_DOWN_REF = { 0.01, -0.04, -0.93 };
    private static final double[] LEFT_SIDE_REF = { 0.02, -0.98, 0.30 };
    private static final double[] RIGHT_SIDE_REF = { -0.02, 0.90, 0.29 };

    private final Listener listener;
    private double slamG = DEFAULT_SLAM_G;
    private double[] upright = normalize(DEFAULT_UPRIGHT.clone());

    // Burst state.
    private boolean inBurst;
    private boolean inExcursion;
    private long burstStartMs;
    private long lastExcursionMs;
    private double burstPeakG;
    private double burstMinG;
    private final double[] burstStartGravity = new double[3];
    private int burstExcursions;
    private boolean burstWasShake;
    private boolean burstUnsettled;
    // Recent samples: time, |a| and cosine to the resting gravity, for the "was it lifted" check.
    private static final int HISTORY = 64;
    private final long[] histT = new long[HISTORY];
    private final double[] histMag = new double[HISTORY];
    private final double[] histCos = new double[HISTORY];
    private int histHead;
    private int histSize;
    private final long[] excursionTimes = new long[16];
    private final double[][] excursionDirs = new double[16][];
    private int excursionCount;
    private double[] excursionPeakDir;
    private double excursionPeakDev;
    private long lastStrongMs = Long.MIN_VALUE;
    private long lastSlamMs = Long.MIN_VALUE;
    private long lastShakeMs = Long.MIN_VALUE;

    // Stillness and pose state.
    private final double[] gravity = { 0.92, -0.01, 0.385 };
    private long stillSinceMs = Long.MIN_VALUE;
    private final double[] stillMin = new double[3];
    private final double[] stillMax = new double[3];
    private final double[] stillSum = new double[3];
    private int stillCount;
    private boolean stillReported;
    private long lastSampleMs = Long.MIN_VALUE;
    private Pose lastPose;
    private boolean havePose;
    private final double[] stillGravity = new double[3];
    private boolean haveStillGravity;

    public MotionRecognizer(Listener listener) {
        this.listener = listener;
    }

    public synchronized void setSlamG(double g) {
        slamG = Math.max(MIN_SLAM_G, Math.min(MAX_SLAM_G, g));
    }

    public synchronized double slamG() {
        return slamG;
    }

    /** Sets the upright reference (any length; only the direction is used). Ignored if near zero. */
    public synchronized void setUpright(double x, double y, double z) {
        double[] v = { x, y, z };
        if (length(v) < 0.2) return;
        upright = normalize(v);
    }

    public synchronized double[] upright() {
        return upright.clone();
    }

    /** The last still gravity vector (g), or {@code null} if the clock has not been still yet. */
    public synchronized double[] stillGravity() {
        return haveStillGravity ? stillGravity.clone() : null;
    }

    public synchronized Pose currentPose() {
        return lastPose;
    }

    /** Forgets everything except settings; the next still pose is reported as initial again. */
    public synchronized void reset() {
        inBurst = false;
        inExcursion = false;
        excursionCount = 0;
        stillSinceMs = Long.MIN_VALUE;
        stillReported = false;
        lastSampleMs = Long.MIN_VALUE;
        lastPose = null;
        havePose = false;
        haveStillGravity = false;
        lastStrongMs = Long.MIN_VALUE;
        lastSlamMs = Long.MIN_VALUE;
        lastShakeMs = Long.MIN_VALUE;
        histSize = 0;
    }

    /** Feeds one sample taken at monotonic time {@code tMs}, in g, chip axes. */
    public void onSample(long tMs, double x, double y, double z) {
        Runnable[] out = new Runnable[8];
        int n;
        synchronized (this) {
            n = process(tMs, x, y, z, out);
        }
        for (int i = 0; i < n; i++) out[i].run();
    }

    private int process(long t, double x, double y, double z, Runnable[] out) {
        int n = 0;
        if (lastSampleMs != Long.MIN_VALUE && t - lastSampleMs > MAX_SAMPLE_GAP_MS) {
            stillSinceMs = Long.MIN_VALUE;
        }
        lastSampleMs = t;

        double mag = Math.sqrt(x * x + y * y + z * z);
        double dev = Math.abs(mag - 1.0);

        // Strong motion: report at once (rate limited) so taps it caused can be dropped.
        // A burst can start with the hand's jerk on a resting clock and only then lift it, so a later
        // landing in the same burst gets its own look back.
        boolean unsettled = inBurst ? (burstUnsettled || (mag >= LANDING_G && liftedBefore(t))) : liftedBefore(t);
        if (inBurst) burstUnsettled = unsettled;
        double[] restDir = normalize(gravity.clone());
        double cosRest = mag < 1e-6 ? 1.0 : (x * restDir[0] + y * restDir[1] + z * restDir[2]) / mag;
        histT[histHead] = t;
        histMag[histHead] = mag;
        histCos[histHead] = cosRest;
        histHead = (histHead + 1) % HISTORY;
        if (histSize < HISTORY) histSize++;

        // Turned away from where it last rested: on its way to, or just set down in, another
        // position. Setting the clock back down trips the tap interrupt, often gently.
        // A tap knocks the direction about for up to ~3 samples, two of them for 6, so it takes
        // TURNED_SAMPLES in a row.
        if (mag > 0.3 && cosRest < Math.cos(Math.toRadians(PRE_TILT_DEGREES))) turnedRun++; else turnedRun = 0;
        boolean turnedAway = turnedRun >= TURNED_SAMPLES;
        boolean strong = turnedAway || (unsettled && (mag >= slamG || (!inBurst && dev > EXCURSION_G)));
        if (strong && (lastStrongMs == Long.MIN_VALUE || t - lastStrongMs >= STRONG_REPEAT_MS)) {
            lastStrongMs = t;
            final long ts = t;
            out[n++] = () -> listener.onStrongMotion(ts);
        }

        // Bursts, excursions, slam and shake.
        if (dev > EXCURSION_G) {
            if (!inBurst) {
                inBurst = true;
                burstStartMs = t;
                burstUnsettled = unsettled;
                burstPeakG = 0;
                burstMinG = Double.MAX_VALUE;
                burstExcursions = 0;
                burstWasShake = false;
                excursionCount = 0;
                System.arraycopy(gravity, 0, burstStartGravity, 0, 3);
            }
            double[] dyn = { x - gravity[0], y - gravity[1], z - gravity[2] };
            if (!inExcursion) {
                inExcursion = true;
                excursionPeakDev = -1;
            }
            if (dev > excursionPeakDev) {
                excursionPeakDev = dev;
                excursionPeakDir = dyn;
            }
            lastExcursionMs = t;
        } else if (inExcursion && dev < EXCURSION_END_G) {
            inExcursion = false;
            addExcursion(lastExcursionMs, excursionPeakDir);
            burstExcursions++;
            if (!burstWasShake && isShake(t)) {
                burstWasShake = true;
                if (lastShakeMs == Long.MIN_VALUE || t - lastShakeMs >= SHAKE_REFRACTORY_MS) {
                    lastShakeMs = t;
                    final long ts = t;
                    out[n++] = () -> listener.onShake(ts);
                }
            }
        }
        if (inBurst) {
            burstPeakG = Math.max(burstPeakG, mag);
            burstMinG = Math.min(burstMinG, mag);
            if (!inExcursion && t - lastExcursionMs >= BURST_END_MS) {
                inBurst = false;
                // Set down in another position (face down, on a side): a move, not a slam.
                double[] now = normalize(new double[] { x, y, z });
                double[] before = normalize(burstStartGravity.clone());
                boolean turned = dot(now, before) < Math.cos(Math.toRadians(POSE_MAX_DEGREES));
                final long bt = t;
                final double bp = burstPeakG, bm = burstMinG;
                final long bd = lastExcursionMs - burstStartMs;
                final int be = burstExcursions;
                out[n++] = () -> listener.onBurst(bt, bp, bm, bd, be, turned);
                boolean recentShake = lastShakeMs != Long.MIN_VALUE && t - lastShakeMs < SHAKE_REFRACTORY_MS;
                if (!burstWasShake && !recentShake && !turned && burstUnsettled && burstPeakG >= slamG
                        && (lastSlamMs == Long.MIN_VALUE || t - lastSlamMs >= SLAM_REFRACTORY_MS)) {
                    lastSlamMs = t;
                    final long ts = t;
                    final double peak = burstPeakG;
                    out[n++] = () -> listener.onSlam(ts, peak);
                }
            }
        }

        // Stillness and pose.
        boolean calm = mag >= STILL_MIN_G && mag <= STILL_MAX_G && !inBurst;
        if (!calm) {
            stillSinceMs = Long.MIN_VALUE;
            return n;
        }
        if (stillSinceMs == Long.MIN_VALUE) {
            startStill(t, x, y, z);
            return n;
        }
        double[] v = { x, y, z };
        for (int i = 0; i < 3; i++) {
            double lo = Math.min(stillMin[i], v[i]);
            double hi = Math.max(stillMax[i], v[i]);
            if (hi - lo > STILL_SPREAD_G) {
                startStill(t, x, y, z);
                return n;
            }
            stillMin[i] = lo;
            stillMax[i] = hi;
            stillSum[i] += v[i];
        }
        stillCount++;
        if (!stillReported && t - stillSinceMs >= STILL_MS) {
            for (int i = 0; i < 3; i++) {
                gravity[i] = stillSum[i] / stillCount;
                stillGravity[i] = gravity[i];
            }
            haveStillGravity = true;
            boolean heldOff = (lastSlamMs != Long.MIN_VALUE && t - lastSlamMs < POSE_HOLDOFF_MS)
                || (lastShakeMs != Long.MIN_VALUE && t - lastShakeMs < POSE_HOLDOFF_MS);
            if (heldOff) {
                return n; // decide once the hold-off is over, if the clock is still still
            }
            stillReported = true;
            Pose pose = classify(gravity);
            if (pose != null && !heldOff && pose != lastPose) {
                final boolean initial = !havePose;
                havePose = true;
                lastPose = pose;
                final long ts = t;
                out[n++] = () -> listener.onPose(ts, pose, initial);
            }
        }
        return n;
    }

    /** True if the clock was lifted or tilted in the {@link #PRE_WINDOW_MS} before {@code t}. */
    private boolean liftedBefore(long t) {
        double cosTilt = Math.cos(Math.toRadians(PRE_TILT_DEGREES));
        int run = 0;
        for (int i = 0; i < histSize; i++) {
            int k = (histHead - 1 - i + HISTORY) % HISTORY;
            long age = t - histT[k];
            if (age > PRE_WINDOW_MS) break;
            if (age < PRE_SKIP_MS) continue;
            if (histMag[k] < PRE_LOW_G || histCos[k] < cosTilt) run++; else run = 0;
            if (run >= LIFTED_SAMPLES) return true;
        }
        return false;
    }

    private void startStill(long t, double x, double y, double z) {
        stillSinceMs = t;
        stillReported = false;
        stillCount = 1;
        double[] v = { x, y, z };
        for (int i = 0; i < 3; i++) {
            stillMin[i] = v[i];
            stillMax[i] = v[i];
            stillSum[i] = v[i];
        }
    }

    private void addExcursion(long t, double[] dir) {
        if (excursionCount == excursionTimes.length) {
            System.arraycopy(excursionTimes, 1, excursionTimes, 0, excursionTimes.length - 1);
            System.arraycopy(excursionDirs, 1, excursionDirs, 0, excursionDirs.length - 1);
            excursionCount--;
        }
        excursionTimes[excursionCount] = t;
        excursionDirs[excursionCount] = dir;
        excursionCount++;
    }

    private boolean isShake(long now) {
        int first = excursionCount;
        while (first > 0 && now - excursionTimes[first - 1] <= SHAKE_WINDOW_MS) first--;
        int count = excursionCount - first;
        if (count < SHAKE_EXCURSIONS) return false;
        int reversals = 0;
        for (int i = first + 1; i < excursionCount; i++) {
            if (dot(excursionDirs[i], excursionDirs[i - 1]) < 0) reversals++;
        }
        return reversals >= 2;
    }

    /** The pose within {@link #POSE_MAX_DEGREES} of {@code g}, or {@code null}. */
    synchronized Pose classify(double[] g) {
        double[] n = normalize(g.clone());
        Pose best = null;
        double bestCos = Math.cos(Math.toRadians(POSE_MAX_DEGREES));
        Object[][] refs = {
            { Pose.UPRIGHT, upright },
            { Pose.FACE_DOWN, normalize(FACE_DOWN_REF.clone()) },
            { Pose.LEFT_SIDE, normalize(LEFT_SIDE_REF.clone()) },
            { Pose.RIGHT_SIDE, normalize(RIGHT_SIDE_REF.clone()) },
        };
        for (Object[] r : refs) {
            double c = dot(n, (double[]) r[1]);
            if (c >= bestCos) {
                bestCos = c;
                best = (Pose) r[0];
            }
        }
        return best;
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double length(double[] v) {
        return Math.sqrt(dot(v, v));
    }

    private static double[] normalize(double[] v) {
        double l = length(v);
        if (l < 1e-9) return v;
        v[0] /= l;
        v[1] /= l;
        v[2] /= l;
        return v;
    }
}
