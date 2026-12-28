// SPDX-License-Identifier: MIT
package lenovotouch;

import android.content.Context;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import me.jxl.kiosk.plugins.OverlayFactory;
import me.jxl.kiosk.plugins.OverlaySpec;
import me.jxl.kiosk.plugins.PluginHost;

/** The whole plugin on the clock's LineageOS: a stand-in touch service and stand-in sensors, no root and no Lenovo app. */
public final class LineageSystemTest {
    private static final class FakeHost implements PluginHost {
        final Map<String, String> texts = new ConcurrentHashMap<>();
        final List<String> history = new CopyOnWriteArrayList<>();
        final List<String> fired = new CopyOnWriteArrayList<>();
        final List<String> temperatures = new CopyOnWriteArrayList<>();
        final List<String> results = new CopyOnWriteArrayList<>();
        final Map<String, Object> saved = new ConcurrentHashMap<>();
        volatile int askedForHelper;
        volatile String tile = "";
        volatile String status = "";

        @Override public void showWindow(String title, String message, String buttonLabel) {}
        @Override public void hideWindow() {}
        @Override public void log(String message) { history.add(message); }
        @Override public void status(String message, boolean error) { status = message; }
        @Override public void showOverlay(String key, OverlaySpec spec, OverlayFactory factory) {}
        @Override public void hideOverlay(String key) {}
        @Override public void publishStatusTile(String key, String title, String level, String text) { if (key.equals("tap_sensor")) tile = level + " " + text; }
        @Override public void publishTextSensor(String key, String name, String state) { texts.put(key, state); history.add(state); }
        @Override public void removeTextSensor(String key) { texts.remove(key); }
        @Override public void publishSensor(String key, String name, Map<String, Object> meta, Double state) { temperatures.add(String.valueOf(state)); }
        @Override public void removeSensor(String key) { temperatures.add("removed"); }
        @Override public void removeStatusTile(String key) {}
        @Override public void updateSettings(Map<String, Object> values) { saved.putAll(values); }
        @Override public boolean setupResult(String run, String state, String message) { results.add(state); return true; }
        @Override public void fireTrigger(String id) { fired.add(id); }
        @Override public String nativeLibraryPath(String name) { askedForHelper++; throw new UnsupportedOperationException(); }
        @Override public String packagePath() { askedForHelper++; throw new UnsupportedOperationException(); }
    }

    private static final class FakeSystem implements ClockSystem {
        final FakeClockService service;
        volatile MotionSource.Listener motion;
        volatile ProximityWatcher.Listener top;
        volatile boolean noMotionSensor;

        FakeSystem() throws IOException { service = new FakeClockService(); }

        @Override public boolean isLineage() { return true; }
        @Override public long now() { return System.nanoTime() / 1_000_000L; }
        @Override public ClockService.Link connect() throws IOException { return service.connect(); }
        @Override public MotionSource motion(Context context, MotionSource.Listener listener) {
            if (noMotionSensor) return null;
            motion = listener;
            return () -> motion = null;
        }
        @Override public Proximity proximity(ProximityWatcher.Listener listener) {
            return new Proximity() {
                @Override public void start(Context context) { top = listener; listener.onProximityAvailable(true, ""); }
                @Override public void stop() { top = null; }
                @Override public void postDelayed(Runnable r, long delayMs) {}
            };
        }

        void hold(double x, double y, double z, long ms) {
            long t = now();
            MotionSource.Listener l = motion;
            for (long i = 0; i < ms; i += 20) l.onMotion(t + i, (float) (x * 9.80665), (float) (y * 9.80665), (float) (z * 9.80665));
        }
    }

    private static FakeHost host;
    private static FakeSystem system;
    private static LenovoClockTouchPlugin plugin;

    private static void start(Object... settings) throws Exception {
        host = new FakeHost();
        system = new FakeSystem();
        plugin = new LenovoClockTouchPlugin(system);
        plugin.start(host, map(settings));
    }

    private static Map<String, Object> map(Object... s) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < s.length; i += 2) m.put((String) s[i], s[i + 1]);
        return m;
    }

    private static void stop() throws Exception {
        plugin.stop();
        assert system.motion == null && system.top == null : "sensors left on";
        system.service.await("quit");
        system.service.close();
        // Never root, never Lenovo's app, and never a word about them.
        assert host.askedForHelper == 0;
        for (String s : host.history) {
            assert !s.matches("(?is).*(root|magisk|sparrow|\\bsu\\b|things).*") : s;
        }
        assert !host.texts.containsKey("root_setup");
    }

    public static void main(String[] args) throws Exception {
        testTaps();
        testTapsWithEverythingOff();
        testScreenTouches();
        testMotionAndSides();
        testMotionBeforeTaps();
        testUpright();
        testCoverTop();
        testTemperatureAndStatus();
        testNoContextIsNoReasonToStop();
        testWhichSystem();
    }

    private static void testTaps() throws Exception {
        start("tapWindowMs", 300);
        system.service.await("set 5 3");
        system.service.await("touch 1");
        system.service.say("applied 5 3 kept", "touch-ready", "tap 0");
        FakeClockService.await(host.fired, "singleTap");
        for (int i = 0; i < 2; i++) { system.service.say("tap 0"); Thread.sleep(200); }
        FakeClockService.await(host.fired, "doubleTap");
        for (int i = 0; i < 3; i++) { system.service.say("tap 0"); Thread.sleep(200); }
        FakeClockService.await(host.fired, "tripleTap");
        assert host.fired.equals(Arrays.asList("singleTap", "doubleTap", "tripleTap")) : host.fired;
        stop();
    }

    private static void testTapsWithEverythingOff() throws Exception {
        start("tapWindowMs", 150, "ignoreScreenTouches", false, "motionGestures", false, "coverGesture", false, "cpuTemperature", false);
        plugin.onContext(null);
        system.service.await("set 5 3");
        system.service.say("temp 48000", "tap 0");
        FakeClockService.await(host.fired, "singleTap");
        assert !system.service.heard.contains("touch 1") : system.service.heard;
        assert system.motion == null && system.top == null;
        assert !host.temperatures.contains("48.0") : host.temperatures;
        // Settings changed while it runs.
        plugin.configure(map("sensitivity", 9, "ignoreScreenTouches", true, "motionGestures", true));
        system.service.await("set 3 3");
        system.service.await("touch 1");
        for (int i = 0; i < 100 && system.motion == null; i++) Thread.sleep(10);
        assert system.motion != null;
        plugin.configure(map("motionGestures", false));
        for (int i = 0; i < 100 && system.motion != null; i++) Thread.sleep(10);
        assert system.motion == null;
        assert system.service.connections == 1;
        stop();
    }

    private static void testScreenTouches() throws Exception {
        start("tapWindowMs", 150);
        system.service.await("touch 1");
        system.service.say("touch-ready", "touch 1", "tap 0", "touch 0");
        Thread.sleep(500);
        assert host.fired.isEmpty() : host.fired;
        assert host.texts.get("tap_tester").contains("screen was being touched") : host.texts;
        // The tap can also come first.
        system.service.say("tap 0", "touch 1", "touch 0");
        Thread.sleep(500);
        assert host.fired.isEmpty() : host.fired;
        system.service.say("tap 0");
        FakeClockService.await(host.fired, "singleTap");
        // A finger was on the screen when the service went away: it can't block taps for good.
        system.service.say("touch 1");
        Thread.sleep(50);
        system.service.heard.clear();
        system.service.hangUp();
        system.service.await("touch 1");
        host.fired.clear();
        system.service.say("touch-ready", "tap 0");
        FakeClockService.await(host.fired, "singleTap");
        stop();
    }

    private static void testMotionAndSides() throws Exception {
        // Android turns the screen here, so the side's own gesture keeps working with the setting on.
        start("screenRotation", true, "rotationSide", RotationPolicy.OPTION_LEFT);
        assert system.motion == null : "needs Android's context first";
        plugin.onContext(null);
        for (int i = 0; i < 100 && system.motion == null; i++) Thread.sleep(10);
        system.hold(0.92, -0.01, 0.385, 1500);
        system.hold(0.02, -0.98, 0.30, 1500);
        FakeClockService.await(host.fired, "leftSide");
        String status = host.texts.get("sensor_status");
        assert status.contains("Motion gestures on") && status.contains("Android turns the screen") : status;
        stop();
    }

    private static void testMotionBeforeTaps() throws Exception {
        start("tapWindowMs", 150);
        plugin.onContext(null);
        for (int i = 0; i < 100 && system.motion == null; i++) Thread.sleep(10);
        system.service.await("set 5 3");
        system.hold(0.92, -0.01, 0.385, 1500);
        system.hold(0.1, -0.95, 0.2, 200);
        system.service.say("tap 0");
        Thread.sleep(400);
        assert !host.fired.contains("singleTap") : host.fired;
        assert host.history.toString().contains("the clock was moving") : host.history;
        stop();
    }

    private static void testUpright() throws Exception {
        start("motionGestures", false);
        plugin.onContext(null);
        plugin.onEvent("settings.button", map("id", "setUpright", "run", "1"));
        assert host.results.equals(Arrays.asList("error")) : host.results;
        plugin.configure(map("motionGestures", true));
        for (int i = 0; i < 100 && system.motion == null; i++) Thread.sleep(10);
        Thread.sleep(50);
        plugin.onEvent("settings.page", map("open", true));
        system.hold(0.5, 0, 0.86, 1500);
        assert host.texts.get("motion_live").contains("+0.50") : host.texts;
        plugin.onEvent("settings.button", map("id", "setUpright", "run", "2"));
        assert host.results.equals(Arrays.asList("error", "running", "success")) : host.results;
        assert "500,0,860".equals(host.saved.get("uprightReference")) : host.saved;
        stop();
    }

    private static void testCoverTop() throws Exception {
        start();
        plugin.onContext(null);
        long t = system.now();
        system.top.onProximity(t, 45);
        system.top.onProximity(t + 600, 140);
        assert host.fired.isEmpty();
        system.top.onProximity(t + 1200, 150);
        assert host.fired.equals(Arrays.asList("coverTop")) : host.fired;
        stop();
        // Android's own proximity sensor only says near or far on this system; the count has a sensor of its own.
        assert ProximityWatcher.TYPE_COUNT == 0x10001 && ProximityWatcher.COUNT_PERIOD_US == 600_000;
    }

    private static void testTemperatureAndStatus() throws Exception {
        host = new FakeHost();
        system = new FakeSystem();
        system.service.refuse = true;
        plugin = new LenovoClockTouchPlugin(system);
        plugin.start(host, map("sensitivity", 3));
        for (int i = 0; i < 200 && !host.status.contains("touch service"); i++) Thread.sleep(10);
        assert host.status.contains("touch service") : host.status;
        assert host.tile.startsWith("warn ") : host.tile;
        system.service.refuse = false;
        system.service.await("set 5 8");
        system.service.say("applied 5 8 wrote", "temp 48250");
        FakeClockService.await(host.temperatures, "48.25");
        assert host.status.startsWith("Ready") : host.status;
        assert host.tile.startsWith("on Ready (sensitivity 3/10)") : host.tile;
        assert host.texts.get("sensor_status").contains("Level 3") : host.texts;
        system.service.refuse = true;
        host.temperatures.clear();
        system.service.hangUp();
        FakeClockService.await(host.temperatures, "null");
        system.service.refuse = false;
        system.service.heard.clear();
        system.service.await("set 5 8");
        plugin.configure(map("cpuTemperature", false));
        FakeClockService.await(host.temperatures, "removed");
        // No motion sensor: said so, and the rest works.
        stop();
        start();
        system.noMotionSensor = true;
        plugin.onContext(null);
        for (int i = 0; i < 200 && !host.texts.get("sensor_status").contains("Motion gestures unavailable"); i++) Thread.sleep(10);
        assert host.texts.get("sensor_status").contains("Motion gestures unavailable") : host.texts;
        stop();
    }

    /** Taps need no Android context, so giving up on one must not hide that they work. */
    private static void testNoContextIsNoReasonToStop() throws Exception {
        start("tapWindowMs", 150);
        system.service.await("set 5 3");
        for (int i = 0; i < 10; i++) plugin.retryConnectIfNeeded();
        for (int i = 0; i < 200 && !host.texts.get("sensor_status").contains("Motion gestures unavailable"); i++) Thread.sleep(10);
        assert host.texts.get("sensor_status").contains("Motion gestures unavailable") : host.texts;
        assert host.status.startsWith("Ready") : host.status;
        system.service.say("tap 0");
        FakeClockService.await(host.fired, "singleTap");
        stop();
    }

    private static void testWhichSystem() {
        assert AndroidClockSystem.isLineage("cube");
        assert !AndroidClockSystem.isLineage("mt8167s_som");
        assert !AndroidClockSystem.isLineage(null);
    }
}
