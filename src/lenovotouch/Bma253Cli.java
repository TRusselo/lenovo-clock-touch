// SPDX-License-Identifier: MIT
package lenovotouch;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * Root helper run via {@code su} + {@code app_process}, because Kiosk Satellite cannot open
 * {@code /dev/i2c-0} or {@code /dev/input/*} itself.
 *
 * <pre>
 *   CLASSPATH=&lt;plugin.jar&gt; app_process /system/bin lenovotouch.Bma253Cli &lt;libbma253.so&gt; get
 *   CLASSPATH=&lt;plugin.jar&gt; app_process /system/bin lenovotouch.Bma253Cli &lt;libbma253.so&gt; set &lt;range&gt; &lt;int9&gt;
 *   CLASSPATH=&lt;plugin.jar&gt; app_process /system/bin lenovotouch.Bma253Cli &lt;libbma253.so&gt; serve &lt;range&gt; &lt;int9&gt; &lt;touch 0|1&gt; [&lt;motion 0|1&gt; &lt;slamMg&gt; &lt;uprightX&gt; &lt;uprightY&gt; &lt;uprightZ&gt;]
 *   CLASSPATH=&lt;plugin.jar&gt; app_process /system/bin lenovotouch.Bma253Cli &lt;libbma253.so&gt; motiontest &lt;seconds&gt; [periodMs]
 * </pre>
 *
 * <p>{@code serve} is what the plugin runs. It stays up while the plugin runs and:
 * <ul>
 *   <li>applies the sensitivity once (only writing if the chip differs) and prints {@code ready ...};</li>
 *   <li>checks the chip every {@value #CHECK_INTERVAL_MS} ms and restores the setting if Lenovo's
 *       Things app reset it, printing {@code reapplied ...};</li>
 *   <li>if touch is 1, prints {@code touch 1} / {@code touch 0} as fingers go down and up, and if the
 *       touchscreen goes away, tries to open it again every {@value #TOUCH_RETRY_MS} ms;</li>
 *   <li>if motion is 1, polls the accelerometer and prints motion and pose lines ({@link MotionWatcher});</li>
 *   <li>reads {@code set <range> <int9>}, {@code motion 0|1}, {@code stream 0|1}, {@code slam <mg>},
 *       {@code upright <x> <y> <z>}, {@code capture}, {@code rotate <0-3>|restore} and {@code quit}
 *       from stdin (restoring any rotation it changed), and exits when
 *       stdin closes, so it never outlives the plugin.</li>
 * </ul>
 */
public final class Bma253Cli {
    static final long CHECK_INTERVAL_MS = 10_000L;
    static final long TOUCH_RETRY_MS = 10_000L;
    /** How often the CPU temperature is read and printed as {@code temp <milli-C>}. */
    static final long TEMP_INTERVAL_MS = 30_000L;
    private static final int TOUCH_POLL_MS = 1000;

    private static final Object chipLock = new Object();
    private static volatile int targetRange;
    private static volatile int targetInt9;
    private static PrintStream out;
    private static MotionWatcher motion;
    private static ScreenRotator rotator;
    private static volatile boolean exiting;

    public static void main(String[] args) {
        if (args.length < 2) {
            System.err.println("usage: Bma253Cli <libPath> <get|set|serve> [range] [int9] [touch]");
            System.exit(2);
            return;
        }
        try {
            Bma253Native.load(args[0]);
            if ("get".equals(args[1])) {
                int packed = Bma253Native.readConfig();
                if (packed < 0) {
                    System.err.println("readConfig failed: " + packed);
                    System.exit(exitCode(packed));
                    return;
                }
                System.out.println("ok " + ((packed >> 8) & 0xFF) + " " + (packed & 0xFF));
                System.exit(0);
            } else if ("set".equals(args[1]) && args.length >= 4) {
                int range = Integer.decode(args[2]);
                int int9 = Integer.decode(args[3]);
                int rc = Bma253Native.writeConfig(range, int9);
                if (rc < 0) {
                    System.err.println("writeConfig failed: " + rc);
                    System.exit(exitCode(rc));
                    return;
                }
                System.out.println("ok " + range + " " + int9);
                System.exit(0);
            } else if ("serve".equals(args[1]) && args.length >= 5) {
                boolean withMotion = args.length >= 6 && "1".equals(args[5]);
                motion = new MotionWatcher(Bma253Cli::emit, MotionWatcher.DEFAULT_PERIOD_MS);
                if (args.length >= 10) {
                    motion.setSlamMg(Integer.decode(args[6]));
                    motion.setUpright(Integer.decode(args[7]), Integer.decode(args[8]), Integer.decode(args[9]));
                }
                serve(Integer.decode(args[2]), Integer.decode(args[3]), "1".equals(args[4]), withMotion);
            } else if ("motiontest".equals(args[1]) && args.length >= 3) {
                motionTest(Integer.decode(args[2]), args.length >= 4 ? Integer.decode(args[3]) : MotionWatcher.DEFAULT_PERIOD_MS);
            } else {
                System.err.println("invalid command");
                System.exit(2);
            }
        } catch (Throwable t) {
            System.err.println("error: " + t.getMessage());
            System.exit(1);
        }
    }

    private static int exitCode(int negErrno) {
        return Math.min(125, Math.max(1, -negErrno));
    }

    /** Prints motion lines and |a| for a while, without touching the chip config. For testing on a clock. */
    private static void motionTest(int seconds, int periodMs) throws InterruptedException {
        out = new PrintStream(System.out, true);
        long t0 = android.os.SystemClock.elapsedRealtime();
        motion = new MotionWatcher(line -> {
            if (line.startsWith("accel ")) {
                String[] p = line.split(" ");
                double x = Integer.parseInt(p[1]) / 1000.0, y = Integer.parseInt(p[2]) / 1000.0, z = Integer.parseInt(p[3]) / 1000.0;
                line = line + String.format(java.util.Locale.US, " |a|=%.3f max=%.3f",
                    Math.sqrt(x * x + y * y + z * z), Integer.parseInt(p[4]) / 1000.0);
            }
            emit(String.format(java.util.Locale.US, "%8.2f %s", (android.os.SystemClock.elapsedRealtime() - t0) / 1000.0, line));
        }, periodMs);
        motion.setStreaming(true);
        motion.setStreamEveryMs(0);
        motion.start();
        Thread.sleep(seconds * 1000L);
        motion.stop();
        System.exit(0);
    }

    private static void serve(int range, int int9, boolean touch, boolean withMotion) {
        out = new PrintStream(System.out, true);
        targetRange = range;
        targetInt9 = int9;

        int rc = apply();
        if (rc < 0) {
            emit("error apply " + rc);
        } else {
            emit("ready " + range + " " + int9 + (rc == 1 ? " wrote" : " kept"));
        }

        rotator = new ScreenRotator(Bma253Cli::emit);
        // Whatever ends the helper (quit, stdin or stdout closing, SIGTERM), put Android's rotation back.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            exiting = true;
            rotator.restore();
        }, "bma253-restore"));
        if (withMotion) {
            motion.start();
        }

        Thread stdin = new Thread(Bma253Cli::readCommands, "bma253-stdin");
        stdin.setDaemon(true);
        stdin.start();

        int touchFd = -1;
        int lastTouchError = 0;
        long nextTouchRetry = Long.MAX_VALUE;
        if (touch) {
            touchFd = Bma253Native.openTouch();
            if (touchFd >= 0) {
                emit("touch-ready");
            } else {
                lastTouchError = touchFd;
                emit("touch-unavailable " + touchFd);
                nextTouchRetry = System.currentTimeMillis() + TOUCH_RETRY_MS;
            }
        }

        long nextCheck = System.currentTimeMillis() + CHECK_INTERVAL_MS;
        long nextTemp = 0;
        java.io.File tempFile = null;
        boolean down = false;
        while (true) {
            if (touch && touchFd < 0 && System.currentTimeMillis() >= nextTouchRetry) {
                touchFd = Bma253Native.openTouch();
                if (touchFd >= 0) {
                    lastTouchError = 0;
                    nextTouchRetry = Long.MAX_VALUE;
                    emit("touch-ready");
                } else {
                    if (touchFd != lastTouchError) {
                        lastTouchError = touchFd;
                        emit("touch-unavailable " + touchFd);
                    }
                    nextTouchRetry = System.currentTimeMillis() + TOUCH_RETRY_MS;
                }
            }
            if (touchFd >= 0) {
                int t = Bma253Native.waitTouch(touchFd, TOUCH_POLL_MS);
                if (t == 0 || t == 1) {
                    boolean nowDown = t == 1;
                    if (nowDown != down) {
                        down = nowDown;
                        emit(down ? "touch 1" : "touch 0");
                    }
                } else if (t < 0) {
                    emit("touch-unavailable " + t);
                    Bma253Native.close(touchFd);
                    touchFd = -1;
                    lastTouchError = t;
                    nextTouchRetry = System.currentTimeMillis() + TOUCH_RETRY_MS;
                    if (down) {
                        // Don't leave the plugin thinking a finger is still on the screen.
                        down = false;
                        emit("touch 0");
                    }
                }
            } else {
                try {
                    Thread.sleep(TOUCH_POLL_MS);
                } catch (InterruptedException e) {
                    System.exit(0);
                }
            }
            long now = System.currentTimeMillis();
            if (now >= nextTemp) {
                nextTemp = now + TEMP_INTERVAL_MS;
                if (tempFile == null) tempFile = CpuTemperature.findZone(CpuTemperature.THERMAL, CpuTemperature.CPU_ZONE_TYPE);
                Integer mc = CpuTemperature.readMilliC(tempFile);
                if (mc == null) tempFile = null; // look the zone up again next time
                emit(mc == null ? "temp-unavailable" : "temp " + mc);
            }
            if (now >= nextCheck) {
                nextCheck = now + CHECK_INTERVAL_MS;
                int r = apply();
                if (r == 1) {
                    emit("reapplied " + targetRange + " " + targetInt9);
                } else if (r < 0) {
                    emit("error check " + r);
                }
            }
        }
    }

    private static int apply() {
        synchronized (chipLock) {
            return Bma253Native.applyConfig(targetRange, targetInt9);
        }
    }

    private static void readCommands() {
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String line;
            while ((line = in.readLine()) != null) {
                String[] p = line.trim().split("\\s+");
                if (p.length == 1 && "quit".equals(p[0])) {
                    break;
                }
                if (p.length == 2 && "motion".equals(p[0])) {
                    if ("1".equals(p[1])) motion.start(); else motion.stop();
                    continue;
                }
                if (p.length == 2 && "stream".equals(p[0])) {
                    motion.setStreaming("1".equals(p[1]));
                    continue;
                }
                if (p.length == 2 && "rotate".equals(p[0])) {
                    if ("restore".equals(p[1])) {
                        rotator.restore();
                    } else {
                        try {
                            rotator.rotate(Integer.parseInt(p[1]));
                        } catch (NumberFormatException e) {
                            emit("error bad-command");
                        }
                    }
                    continue;
                }
                if (p.length == 1 && "capture".equals(p[0])) {
                    motion.capture();
                    continue;
                }
                try {
                    if (p.length == 2 && "slam".equals(p[0])) {
                        motion.setSlamMg(Integer.decode(p[1]));
                        continue;
                    }
                    if (p.length == 4 && "upright".equals(p[0])) {
                        motion.setUpright(Integer.decode(p[1]), Integer.decode(p[2]), Integer.decode(p[3]));
                        continue;
                    }
                } catch (NumberFormatException e) {
                    emit("error bad-command");
                    continue;
                }
                if (p.length == 3 && "set".equals(p[0])) {
                    try {
                        targetRange = Integer.decode(p[1]);
                        targetInt9 = Integer.decode(p[2]);
                    } catch (NumberFormatException e) {
                        emit("error bad-set");
                        continue;
                    }
                    int rc = apply();
                    emit(rc < 0 ? "error apply " + rc
                        : "applied " + targetRange + " " + targetInt9 + (rc == 1 ? " wrote" : " kept"));
                }
            }
        } catch (Throwable ignored) {
            // stdin broken: the plugin is gone.
        }
        System.exit(0);
    }

    private static void emit(String line) {
        PrintStream o = out;
        boolean broken;
        synchronized (Bma253Cli.class) {
            o.println(line);
            broken = o.checkError();
        }
        if (broken && !exiting) {
            // stdout closed: the plugin is gone. Exit outside the lock: the shutdown hook emits too.
            System.exit(0);
        }
    }
}
