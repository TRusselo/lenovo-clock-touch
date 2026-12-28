// SPDX-License-Identifier: MIT
package lenovotouch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Android's accelerometer readings (m/s2) turned into what the root helper reports on Lenovo's system. */
public final class MotionFeedTest {
    private static final double G = 9.80665;

    private static final class Recorder implements Bma253Tuner.Listener {
        final List<String> events = new ArrayList<>();

        @Override public void onApplied(Bma253Sensitivity.Level l, boolean wrote) {}
        @Override public void onReapplied(Bma253Sensitivity.Level l) {}
        @Override public void onTouchAvailable(boolean available, String detail) {}
        @Override public void onTouch(boolean down) {}
        @Override public void onError(String message) {}
        @Override public void onFailed(boolean rootDenied, String message) {}
        @Override public void onSlam(long t, int peakMg) { events.add("slam " + peakMg); }
        @Override public void onShake(long t) { events.add("shake"); }
        @Override public void onPose(MotionRecognizer.Pose p, long t, boolean initial) { events.add(p.wire + (initial ? " initial" : "")); }
        @Override public void onAccel(int x, int y, int z, int max) { events.add("accel " + x + " " + y + " " + z + " " + max); }
        @Override public void onCapture(int[] mg) { events.add("capture " + Arrays.toString(mg)); }
    }

    public static void main(String[] args) {
        Recorder rec = new Recorder();
        MotionFeed feed = new MotionFeed(rec);
        feed.configure(new Bma253Tuner.MotionConfig(true, 1900, new int[] { 920, -10, 385 }));
        feed.capture();
        assert rec.events.equals(Arrays.asList("capture null")) : rec.events;
        rec.events.clear();

        long t = feed(feed, 0, 1500, 0.92, -0.01, 0.385);
        t = feed(feed, t, 1500, 0.02, -0.98, 0.30);
        t = feed(feed, t, 1500, -0.02, 0.90, 0.29);
        t = feed(feed, t, 1500, 0.01, -0.04, -0.93);
        assert rec.events.equals(Arrays.asList("upright initial", "left", "right", "face_down")) : rec.events;
        rec.events.clear();
        feed.capture();
        assert rec.events.equals(Arrays.asList("capture [10, -40, -930]")) : rec.events;
        rec.events.clear();

        // Live readings, about five a second, only while asked. The last number is the peak since the one before.
        feed.setStreaming(true);
        feed.onSample(t, 0, 0, (float) (2 * G));
        feed.onSample(t + 20, 0, 0, (float) (3 * G));
        feed.onSample(t + 200, 0, 0, (float) G);
        assert rec.events.contains("accel 0 0 2000 2000") && rec.events.contains("accel 0 0 1000 3000") : rec.events;
        feed.setStreaming(false);
        rec.events.clear();
        feed.onSample(t + 500, 0, 0, (float) G);
        assert rec.events.isEmpty() : rec.events;

        // A slam: picked up, brought down hard, in the same position. The strength setting decides.
        feed.reset();
        t = slam(feed, t + 10_000);
        assert rec.events.contains("slam 2200") : rec.events;
        rec.events.clear();
        feed.configure(new Bma253Tuner.MotionConfig(true, 3000, new int[] { 920, -10, 385 }));
        slam(feed, t + 10_000);
        assert !rec.events.toString().contains("slam") : rec.events;

        // Another upright position.
        feed.configure(new Bma253Tuner.MotionConfig(true, 1900, new int[] { 500, 0, 860 }));
        feed.reset();
        rec.events.clear();
        feed(feed, t + 30_000, 1500, 0.5, 0, 0.86);
        assert rec.events.equals(Arrays.asList("upright initial")) : rec.events;
    }

    private static long slam(MotionFeed feed, long t) {
        t = feed(feed, t, 1500, 0.92, -0.01, 0.385);
        t = feed(feed, t, 300, 0.4, 0, 0.17);
        t = feed(feed, t, 40, 2.03, 0, 0.848);
        return feed(feed, t, 2500, 0.92, -0.01, 0.385);
    }

    private static long feed(MotionFeed f, long t, long ms, double x, double y, double z) {
        for (long end = t + ms; t < end; t += 20) f.onSample(t, (float) (x * G), (float) (y * G), (float) (z * G));
        return t;
    }
}
