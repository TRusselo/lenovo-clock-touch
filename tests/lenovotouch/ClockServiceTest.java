// SPDX-License-Identifier: MIT
package lenovotouch;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/** The LineageOS touch service's client, against a stand-in service on a real socket. */
public final class ClockServiceTest {
    private static final class Recorder implements ClockService.Listener {
        final List<String> events = new CopyOnWriteArrayList<>();

        @Override public void onConnected() { events.add("connected"); }
        @Override public void onDisconnected() { events.add("disconnected"); }
        @Override public void onTap() { events.add("tap"); }
        @Override public void onApplied(Bma253Sensitivity.Level l, boolean wrote) { events.add("level " + l.level + (wrote ? " wrote" : " kept")); }
        @Override public void onError(String message) { events.add("error " + message); }
        @Override public void onTouchAvailable(boolean available, String detail) { events.add("screen " + available + detail); }
        @Override public void onTouch(boolean down) { events.add("touch " + down); }
        @Override public void onCpuTemperature(Double c) { events.add("temp " + c); }
    }

    public static void main(String[] args) throws Exception {
        ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
        try {
            testWords(worker);
            testComesBack(worker);
            testAsksAgainAfterAnError(worker);
            testStopsWhileNothingAnswers(worker);
        } finally {
            worker.shutdownNow();
        }
    }

    private static void testWords(ScheduledExecutorService worker) throws Exception {
        try (FakeClockService clock = new FakeClockService()) {
            Recorder rec = new Recorder();
            ClockService s = new ClockService(clock, worker, rec, 20, 20);
            s.configure(Bma253Sensitivity.forLevel(9), true);
            s.start();
            clock.await("set 3 3");
            clock.await("touch 1");
            clock.say("applied 3 3 wrote", "tap 0", "touch-ready", "touch 1", "touch 0", "touch-unavailable -19",
                "temp 48250", "temp 0", "something new", "applied x y", "tap");
            clock.say("error bad-command", "temp 50000");
            FakeClockService.await(rec.events, "temp 50.0");
            assert rec.events.equals(java.util.Arrays.asList("connected", "level 9 wrote", "tap", "screen true", "touch true",
                "touch false", "screen false-19", "temp 48.25", "temp null", "level 9 kept",
                "error The touch service refused a command", "temp 50.0")) : rec.events;

            // Only what changed is sent again.
            clock.heard.clear();
            s.configure(Bma253Sensitivity.forLevel(9), false);
            clock.await("touch 0");
            assert clock.heard.size() == 1 : clock.heard;
            s.configure(Bma253Sensitivity.forLevel(2), false);
            clock.await("set 5 10");
            assert clock.heard.size() == 2 : clock.heard;

            long t = System.nanoTime();
            s.stop();
            clock.await("quit");
            assert System.nanoTime() - t < 1_000_000_000L : "stop hung";
            Thread.sleep(100);
            assert !rec.events.contains("disconnected") : rec.events;
            assert clock.connections == 1 : clock.connections;
        }
    }

    /** The service may start after Kiosk Satellite, or start over: everything is told again. */
    private static void testComesBack(ScheduledExecutorService worker) throws Exception {
        try (FakeClockService clock = new FakeClockService()) {
            clock.refuse = true;
            Recorder rec = new Recorder();
            ClockService s = new ClockService(clock, worker, rec, 20, 20);
            s.configure(Bma253Sensitivity.forLevel(4), true);
            s.start();
            FakeClockService.await(rec.events, "disconnected");
            Thread.sleep(150);
            assert rec.events.size() == 1 : "told once: " + rec.events;
            clock.refuse = false;
            clock.await("set 5 6");
            clock.heard.clear();
            clock.hangUp();
            clock.await("set 5 6");
            clock.await("touch 1");
            clock.say("tap 0");
            FakeClockService.await(rec.events, "tap");
            assert rec.events.equals(java.util.Arrays.asList(
                "disconnected", "connected", "disconnected", "connected", "tap")) : rec.events;
            s.stop();
        }
    }

    private static void testAsksAgainAfterAnError(ScheduledExecutorService worker) throws Exception {
        try (FakeClockService clock = new FakeClockService()) {
            Recorder rec = new Recorder();
            ClockService s = new ClockService(clock, worker, rec, 20, 20);
            s.configure(Bma253Sensitivity.forLevel(4), false);
            s.start();
            clock.await("set 5 6");
            clock.heard.clear();
            clock.say("error apply -5");
            clock.await("set 5 6");
            FakeClockService.await(rec.events, "error BMA253 I2C error (-5)");
            clock.say("applied 5 6 wrote");
            FakeClockService.await(rec.events, "level 4 wrote");
            clock.heard.clear();
            Thread.sleep(100);
            assert clock.heard.isEmpty() : clock.heard;
            s.stop();
        }
    }

    private static void testStopsWhileNothingAnswers(ScheduledExecutorService worker) throws Exception {
        try (FakeClockService clock = new FakeClockService()) {
            clock.refuse = true;
            Recorder rec = new Recorder();
            ClockService s = new ClockService(clock, worker, rec, 20, 20);
            s.start();
            FakeClockService.await(rec.events, "disconnected");
            s.stop();
            clock.refuse = false;
            Thread.sleep(150);
            assert clock.connections == 0 : clock.connections;
        }
    }
}
