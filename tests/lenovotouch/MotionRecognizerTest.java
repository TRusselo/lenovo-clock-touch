// SPDX-License-Identifier: MIT
package lenovotouch;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;

public final class MotionRecognizerTest {
    private static final class Recorder implements MotionRecognizer.Listener {
        final List<String> events = new ArrayList<>();
        final List<Long> strong = new ArrayList<>();
        String segment = "";

        @Override public void onSlam(long tMs, double peakG) { events.add(segment + ":slam"); }
        @Override public void onShake(long tMs) { events.add(segment + ":shake"); }
        @Override public void onPose(long tMs, MotionRecognizer.Pose pose, boolean initial) {
            events.add(segment + ":" + pose.wire + (initial ? "(initial)" : ""));
        }
        @Override public void onStrongMotion(long tMs) { strong.add(tMs); }
    }

    public static void main(String[] args) throws Exception {
        testPoses();
        testSlamAndTapAndMove();
        testShake();
        testReplay();
        testLiveReplay();
        testMotionGuard();
        testSetBackUpright();
        testFirmTapsInARow();
    }

    /**
     * Two and three firm taps in a row, put together from three recorded ones (2.0 to 2.9 g). The clock
     * rings after each, and that must not pass for being picked up before the next.
     */
    private static void testFirmTapsInARow() throws Exception {
        List<List<double[]>> taps = new ArrayList<>();
        for (long start : new long[] { 12600, 15060, 38140 }) {
            List<double[]> tap = new ArrayList<>();
            try (BufferedReader in = new BufferedReader(new FileReader("tests/fixtures/motion-live-2026-11-29.csv"))) {
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.startsWith("#") || line.startsWith("t_ms")) continue;
                    String[] p = line.split(",");
                    long t = Long.parseLong(p[0]);
                    if (t < start || t > start + 260) continue;
                    tap.add(new double[] { t - start, Integer.parseInt(p[1]) / 1000.0,
                        Integer.parseInt(p[2]) / 1000.0, Integer.parseInt(p[3]) / 1000.0 });
                }
            }
            assert tap.size() >= 10 : start + ": " + tap.size();
            taps.add(tap);
        }
        for (long gap = 140; gap <= 600; gap += 20) {
            for (int first = 0; first < 3; first++) {
                for (int count = 2; count <= 3; count++) {
                    Recorder rec = new Recorder();
                    MotionRecognizer r = new MotionRecognizer(rec);
                    long t = feed(r, 0, 1500, 0.92, -0.01, 0.385);
                    for (int i = 0; i < count; i++) {
                        long begin = t;
                        for (double[] s : taps.get((first + i) % 3)) {
                            if (s[0] >= gap) break;
                            t = begin + (long) s[0];
                            r.onSample(t, s[1], s[2], s[3]);
                        }
                        t = feed(r, t + 20, begin + gap - t - 20, 0.92, -0.01, 0.385);
                    }
                    feed(r, t, 1500, 0.92, -0.01, 0.385);
                    String what = count + " taps, " + gap + " ms apart, from " + first + ": ";
                    assert rec.strong.isEmpty() : what + "strong at " + rec.strong;
                    assert rec.events.equals(java.util.Arrays.asList(":upright(initial)")) : what + rec.events;
                }
            }
        }
    }

    /** Setting the clock back on its base trips the tap interrupt; it must count as motion, not a tap. */
    private static void testSetBackUpright() {
        Recorder rec = new Recorder();
        MotionRecognizer r = new MotionRecognizer(rec);
        long t = feed(r, 0, 1500, 0.92, -0.01, 0.385);
        t = feed(r, t, 300, 0.6, -0.6, 0.35);          // turning onto its left side
        t = feed(r, t, 2500, 0.02, -0.98, 0.30);       // resting on its side
        int restingStrong = rec.strong.size();
        // Taps while resting on the side are still taps: nothing new reported.
        t = feed(r, t, 20, 0.5, -1.4, 0.3);
        t = feed(r, t, 1500, 0.02, -0.98, 0.30);
        assert rec.strong.size() == restingStrong : rec.strong;
        // Gently back upright, no big peak: reported as motion right up to the landing.
        t = feed(r, t, 300, 0.6, -0.6, 0.35);
        long landing = t;
        t = feed(r, t, 40, 1.05, -0.05, 0.40);
        assert rec.strong.size() > restingStrong;
        MotionGuard g = new MotionGuard();
        for (long s : rec.strong) g.onStrongMotion(s);
        assert g.blocksTap(landing + 60) : "tap at landing should be dropped";
        // Once it has rested upright again, taps count.
        t = feed(r, t, 1500, 0.92, -0.01, 0.385);
        int settled = rec.strong.size();
        t = feed(r, t, 20, 1.6, -0.01, 0.4);
        t = feed(r, t, 1500, 0.92, -0.01, 0.385);
        assert rec.strong.size() == settled : rec.strong;
        assert rec.events.contains(":left") && rec.events.get(rec.events.size() - 1).equals(":upright") : rec.events;
    }

    private static long feed(MotionRecognizer r, long t, long ms, double x, double y, double z) {
        for (long end = t + ms; t < end; t += 20) r.onSample(t, x, y, z);
        return t;
    }

    private static void testPoses() {
        Recorder rec = new Recorder();
        MotionRecognizer r = new MotionRecognizer(rec);
        long t = feed(r, 0, 1500, 0.92, -0.01, 0.385);
        assert rec.events.equals(java.util.Arrays.asList(":upright(initial)")) : rec.events;
        t = feed(r, t, 1500, 0.01, -0.04, -0.93);
        t = feed(r, t, 1500, 0.02, -0.98, 0.30);
        t = feed(r, t, 1500, -0.02, 0.90, 0.29);
        t = feed(r, t, 300, 0.5, 0.5, 0.5);   // moving through: never still long enough
        t = feed(r, t, 1500, 0.92, -0.01, 0.385);
        assert rec.events.equals(java.util.Arrays.asList(
            ":upright(initial)", ":face_down", ":left", ":right", ":upright")) : rec.events;

        // Tilted 45 degrees: no pose, and coming back to upright is not a change.
        feed(r, t, 1500, 0.70, -0.70, 0.10);
        assert rec.events.size() == 5 : rec.events;

        // A custom upright reference.
        Recorder rec2 = new Recorder();
        MotionRecognizer r2 = new MotionRecognizer(rec2);
        r2.setUpright(0.0, 0.0, 1.0);
        feed(r2, 0, 1500, 0.0, 0.05, 0.99);
        assert rec2.events.equals(java.util.Arrays.asList(":upright(initial)")) : rec2.events;
        assert r2.stillGravity() != null;
    }

    private static void testSlamAndTapAndMove() {
        Recorder rec = new Recorder();
        MotionRecognizer r = new MotionRecognizer(rec);
        long t = feed(r, 0, 1500, 0.92, -0.01, 0.385);

        // A top tap: 1.6 g for one sample, a dip, back to rest. No burst, nothing reported.
        t = feed(r, t, 20, 1.55, -0.01, 0.40);
        t = feed(r, t, 20, 0.55, 0.0, 0.30);
        t = feed(r, t, 1500, 0.92, -0.01, 0.385);
        assert rec.events.size() == 1 && rec.strong.isEmpty() : rec.events + " " + rec.strong;

        // A firm tap: 2.2 g on a resting clock. Hard, but no pick-up first: not a slam, not strong motion.
        t = feed(r, t, 20, 2.0, -0.8, 0.4);
        t = feed(r, t, 20, 0.9, -0.5, 0.4);
        t = feed(r, t, 1500, 0.92, -0.01, 0.385);
        assert rec.events.size() == 1 && rec.strong.isEmpty() : rec.events + " " + rec.strong;

        // A slam: picked up (light and tilted), brought down at 2.6 g, back to rest in the same position.
        t = feed(r, t, 200, 0.1, -0.2, -0.35);
        t = feed(r, t, 20, 2.5, 0.3, 0.6);
        t = feed(r, t, 20, 0.1, 0.0, 0.05);
        t = feed(r, t, 1500, 0.92, -0.01, 0.385);
        assert rec.events.contains(":slam") : rec.events;
        assert !rec.strong.isEmpty();
        int afterSlam = rec.events.size();

        // Picked up and put down hard on its face: a move, not a slam, and the new position still fires.
        t = feed(r, t, 2000, 0.92, -0.01, 0.385);
        t = feed(r, t, 200, 0.2, 0.1, -0.3);
        t = feed(r, t, 20, -0.4, 0.5, -2.3);
        t = feed(r, t, 20, 0.0, 0.0, -0.2);
        t = feed(r, t, 3000, 0.01, -0.04, -0.93);
        List<String> tail = rec.events.subList(afterSlam, rec.events.size());
        assert tail.equals(java.util.Arrays.asList(":face_down")) : tail;
    }

    private static void testShake() {
        Recorder rec = new Recorder();
        MotionRecognizer r = new MotionRecognizer(rec);
        long t = feed(r, 0, 1500, 0.92, -0.01, 0.385);
        for (int i = 0; i < 6; i++) {
            t = feed(r, t, 60, 0.92, (i % 2 == 0 ? 2.2 : -2.2), 0.385);
            t = feed(r, t, 60, 0.92, -0.01, 0.385);
        }
        t = feed(r, t, 3000, 0.92, -0.01, 0.385);
        assert rec.events.equals(java.util.Arrays.asList(":upright(initial)", ":shake")) : rec.events;
    }

    /**
     * Replays the 2026-11-29 recording (Lenovo's debug log, converted to chip axes at 50 Hz by
     * tests/fixtures/make_motion_fixture.py): taps and knocks give nothing, slams and shakes are
     * found, and every position change is reported.
     */
    private static void testReplay() throws Exception {
        Recorder rec = new Recorder();
        MotionRecognizer r = new MotionRecognizer(rec);
        try (BufferedReader in = new BufferedReader(new FileReader("tests/fixtures/motion-2026-11-29.csv"))) {
            String line = in.readLine();
            while ((line = in.readLine()) != null) {
                String[] p = line.split(",");
                rec.segment = p[4];
                r.onSample(Long.parseLong(p[0]),
                    Integer.parseInt(p[1]) / 1000.0, Integer.parseInt(p[2]) / 1000.0, Integer.parseInt(p[3]) / 1000.0);
            }
        }
        List<String> expected = java.util.Arrays.asList(
            "setup:upright(initial)",
            "H_slam:slam", "H_slam:slam",
            "I_shake:shake", "I_shake:shake",
            "K_face_down_up_x2:face_down", "K_face_down_up_x2:upright",
            "K_face_down_up_x2:face_down", "K_face_down_up_x2:upright",
            "L_left_side_x2:left", "L_left_side_x2:upright", "L_left_side_x2:left",
            "M_right_side_x2:right", "M_right_side_x2:upright", "M_right_side_x2:right");
        assert rec.events.equals(expected) : rec.events;
    }

    /**
     * Replays the root helper's own 50 Hz readings from the clock (rounds 2 and 3, 2026-11-29): five
     * pick-up slams, firm taps up to 2.9 g and normal taps give nothing, one shake, and setting the
     * clock down on its face or side is a position change, not a slam. Strong motion is never
     * reported for a tap.
     */
    private static void testLiveReplay() throws Exception {
        Recorder rec = new Recorder();
        MotionRecognizer r = new MotionRecognizer(new MotionRecognizer.Listener() {
            @Override public void onSlam(long tMs, double peakG) { rec.onSlam(tMs, peakG); }
            @Override public void onShake(long tMs) { rec.onShake(tMs); }
            @Override public void onPose(long tMs, MotionRecognizer.Pose pose, boolean initial) { rec.onPose(tMs, pose, initial); }
            @Override public void onStrongMotion(long tMs) {
                assert !rec.segment.endsWith("tap") : "strong motion during " + rec.segment + " at " + tMs;
            }
        });
        try (BufferedReader in = new BufferedReader(new FileReader("tests/fixtures/motion-live-2026-11-29.csv"))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("#") || line.startsWith("t_ms")) continue;
                String[] p = line.split(",");
                rec.segment = p[4];
                r.onSample(Long.parseLong(p[0]),
                    Integer.parseInt(p[1]) / 1000.0, Integer.parseInt(p[2]) / 1000.0, Integer.parseInt(p[3]) / 1000.0);
            }
        }
        List<String> expected = java.util.Arrays.asList(
            "slam:upright(initial)",
            "slam:slam", "slam:slam", "slam:slam",
            "slam:slam", "slam:slam",
            "shake:shake",
            "face_down_up:face_down", "face_down_up:upright",
            "left_up:left", "left_up:upright");
        assert rec.events.equals(expected) : rec.events;
    }

    private static void testMotionGuard() {
        MotionGuard g = new MotionGuard();
        assert !g.blocksTap(1000) && !g.motionSince(0);
        g.onStrongMotion(5000);
        assert g.blocksTap(4950);   // tap interrupt can come a little before the helper's report
        assert g.blocksTap(5900);
        assert !g.blocksTap(6100);
        assert !g.blocksTap(4800);
        assert g.motionSince(5050);
        assert !g.motionSince(5200);
        g.reset();
        assert !g.blocksTap(5000);
    }
}
