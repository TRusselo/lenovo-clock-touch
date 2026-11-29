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
 *   CLASSPATH=&lt;plugin.jar&gt; app_process /system/bin lenovotouch.Bma253Cli &lt;libbma253.so&gt; serve &lt;range&gt; &lt;int9&gt; &lt;touch 0|1&gt;
 * </pre>
 *
 * <p>{@code serve} is what the plugin runs. It stays up while the plugin runs and:
 * <ul>
 *   <li>applies the sensitivity once (only writing if the chip differs) and prints {@code ready ...};</li>
 *   <li>checks the chip every {@value #CHECK_INTERVAL_MS} ms and restores the setting if Lenovo's
 *       Things app reset it, printing {@code reapplied ...};</li>
 *   <li>if touch is 1, prints {@code touch 1} / {@code touch 0} as fingers go down and up, and if the
 *       touchscreen goes away, tries to open it again every {@value #TOUCH_RETRY_MS} ms;</li>
 *   <li>reads {@code set <range> <int9>} and {@code quit} from stdin, and exits when stdin closes,
 *       so it never outlives the plugin.</li>
 * </ul>
 */
public final class Bma253Cli {
    static final long CHECK_INTERVAL_MS = 10_000L;
    static final long TOUCH_RETRY_MS = 10_000L;
    private static final int TOUCH_POLL_MS = 1000;

    private static final Object chipLock = new Object();
    private static volatile int targetRange;
    private static volatile int targetInt9;
    private static PrintStream out;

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
                serve(Integer.decode(args[2]), Integer.decode(args[3]), "1".equals(args[4]));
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

    private static void serve(int range, int int9, boolean touch) {
        out = new PrintStream(System.out, true);
        targetRange = range;
        targetInt9 = int9;

        int rc = apply();
        if (rc < 0) {
            emit("error apply " + rc);
        } else {
            emit("ready " + range + " " + int9 + (rc == 1 ? " wrote" : " kept"));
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
        synchronized (Bma253Cli.class) {
            o.println(line);
            if (o.checkError()) {
                // stdout closed: the plugin is gone.
                System.exit(0);
            }
        }
    }
}
