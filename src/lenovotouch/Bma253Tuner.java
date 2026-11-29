// SPDX-License-Identifier: MIT
package lenovotouch;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import me.jxl.kiosk.plugins.PluginHost;

/**
 * Runs and talks to the root helper ({@link Bma253Cli} {@code serve}) through Magisk {@code su}.
 *
 * <p>Kiosk Satellite cannot open {@code /dev/i2c-0} (root only, held by Lenovo's peripheralman) or
 * {@code /dev/input/event1} (root/input only), so one long-lived root process does both jobs:
 * keeping the tap sensitivity applied, and reporting screen touches. One {@code su} call per plugin
 * session means one Magisk toast instead of one per check.
 *
 * <p>Threading: {@link #start} and {@link #stop} may block (process start, Magisk prompt wait,
 * process exit) and must be called on the plugin's root executor, never on the tap worker or a KS
 * callback. Helper output is read on a dedicated reader thread and handed to {@link Listener}.
 */
public final class Bma253Tuner {
    /** Long enough for someone to answer a Magisk prompt. Magisk's default prompt timeout is about 10 s. */
    static final long READY_TIMEOUT_MS = 20_000L;
    private static final long EXIT_WAIT_MS = 400L;

    public static final String ROOT_SETUP_INSTRUCTIONS =
        "Sensitivity changes and the screen-touch filter need root (SU) for Kiosk Satellite:\n"
        + "1. KS Settings > App Launcher > Enable App Launcher\n"
        + "2. Edit Apps > enable Magisk\n"
        + "3. Enable Return Automatically when untouched > set time to 30 seconds\n"
        + "4. KS slideout menu > Apps > Magisk > SU > + (add) > Kiosk Satellite > BACK (top right)\n"
        + "5. Wait 30 seconds to return to KS\n"
        + "   If the timeout doesn't work or you get stuck, pull the power to reboot.\n"
        + "6. Return \"Return Automatically\" and \"time\" settings to how you choose.";

    public interface Listener {
        /** Sensitivity is in place. {@code wrote} is false when the chip already matched. */
        void onApplied(Bma253Sensitivity.Level level, boolean wrote);
        /** Lenovo's Things app reset the chip and the helper restored the setting. */
        void onReapplied(Bma253Sensitivity.Level level);
        void onTouchAvailable(boolean available, String detail);
        void onTouch(boolean down);
        /** The helper is running but could not read or set the chip (for example an I2C error). */
        void onError(String message);
        /** The helper could not start or stopped. {@code rootDenied} means su was missing or refused. */
        void onFailed(boolean rootDenied, String message);
    }

    private final PluginHost host;
    private final Listener listener;

    private Process proc;
    private OutputStream stdin;
    private Thread reader;
    private volatile boolean ready;
    private volatile boolean closing;
    private volatile Bma253Sensitivity.Level level;

    public Bma253Tuner(PluginHost host, Listener listener) {
        this.host = host;
        this.listener = listener;
    }

    public synchronized boolean isRunning() {
        return proc != null;
    }

    /** Starts the helper. Blocks up to {@link #READY_TIMEOUT_MS} while su (and any Magisk prompt) answers. */
    public void start(Bma253Sensitivity.Level level, boolean watchTouch) throws InterruptedException {
        final Process p;
        synchronized (this) {
            if (proc != null || closing) return;
            this.level = level;
            ready = false;
            String libPath;
            String pkgPath;
            try {
                libPath = host.nativeLibraryPath("bma253");
                pkgPath = host.packagePath();
            } catch (Throwable t) {
                listener.onFailed(false, "Root helper unavailable (" + describe(t) + ")");
                return;
            }
            String script = "export CLASSPATH=" + shellQuote(pkgPath)
                + "; exec /system/bin/app_process /system/bin lenovotouch.Bma253Cli "
                + shellQuote(libPath) + " serve " + level.rangeReg + " " + level.int9Reg
                + (watchTouch ? " 1" : " 0");
            String su = findSu();
            try {
                p = new ProcessBuilder(su, "-c", script).redirectErrorStream(true).start();
            } catch (Throwable t) {
                listener.onFailed(true, "Root (SU) not available (" + describe(t) + ")");
                return;
            }
            proc = p;
            stdin = p.getOutputStream();
            reader = new Thread(() -> readLoop(p), "lenovo-clock-touch-root-out");
            reader.setDaemon(true);
            reader.start();
        }

        long deadline = System.currentTimeMillis() + READY_TIMEOUT_MS;
        while (!ready && !closing && System.currentTimeMillis() < deadline) {
            if (!p.isAlive()) break;
            Thread.sleep(100);
        }
        if (ready || closing) return;
        boolean alive = p.isAlive();
        kill(p);
        listener.onFailed(true, alive
            ? "Root (SU) did not answer within " + (READY_TIMEOUT_MS / 1000) + " s"
            : "Root (SU) not enabled for Kiosk Satellite");
    }

    /** Sends a new sensitivity to the running helper. */
    public synchronized boolean set(Bma253Sensitivity.Level next) {
        if (proc == null || stdin == null) return false;
        level = next;
        try {
            stdin.write(("set " + next.rangeReg + " " + next.int9Reg + "\n").getBytes(StandardCharsets.US_ASCII));
            stdin.flush();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Stops the helper and waits briefly for it to exit. Safe to call repeatedly. */
    public void stop() {
        Process p;
        Thread r;
        OutputStream in;
        synchronized (this) {
            closing = true;
            p = proc;
            r = reader;
            in = stdin;
            proc = null;
            reader = null;
            stdin = null;
        }
        if (in != null) {
            try {
                in.write("quit\n".getBytes(StandardCharsets.US_ASCII));
                in.flush();
            } catch (Throwable ignored) {
            }
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
        if (p != null) {
            try {
                if (!p.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    kill(p);
                }
            } catch (InterruptedException e) {
                kill(p);
                Thread.currentThread().interrupt();
            }
        }
        if (r != null) {
            r.interrupt();
        }
    }

    private void readLoop(Process p) {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("ready ")) {
                    ready = true;
                    listener.onApplied(levelFrom(line), line.endsWith(" wrote"));
                } else if (line.startsWith("applied ")) {
                    listener.onApplied(levelFrom(line), line.endsWith(" wrote"));
                } else if (line.startsWith("reapplied ")) {
                    listener.onReapplied(levelFrom(line));
                } else if (line.equals("touch 1")) {
                    listener.onTouch(true);
                } else if (line.equals("touch 0")) {
                    listener.onTouch(false);
                } else if (line.equals("touch-ready")) {
                    listener.onTouchAvailable(true, "");
                } else if (line.startsWith("touch-unavailable")) {
                    listener.onTouchAvailable(false, line.substring("touch-unavailable".length()).trim());
                } else if (line.startsWith("error ")) {
                    // su worked, so a failed first apply must not wait for the ready timeout.
                    ready = true;
                    listener.onError(describeError(line));
                }
            }
        } catch (Throwable ignored) {
            // Stream closed by stop().
        }
        boolean wasCurrent;
        synchronized (this) {
            wasCurrent = proc == p;
            if (wasCurrent) {
                proc = null;
                stdin = null;
                reader = null;
            }
        }
        if (wasCurrent && ready && !closing) {
            listener.onFailed(false, "Root helper exited");
        }
    }

    /** Parses "{@code <word> <range> <int9> ...}" into a level, falling back to the last level sent. */
    private Bma253Sensitivity.Level levelFrom(String line) {
        String[] parts = line.split("\\s+");
        if (parts.length >= 3) {
            try {
                Bma253Sensitivity.Level l = Bma253Sensitivity.forRegisters(
                    Integer.decode(parts[1]), Integer.decode(parts[2]));
                if (l != null) return l;
            } catch (NumberFormatException ignored) {
            }
        }
        return level;
    }

    static String describeError(String line) {
        String[] parts = line.split("\\s+");
        String what = parts.length > 1 ? parts[1] : "";
        String code = parts.length > 2 ? parts[2] : "";
        if ("bad-set".equals(what)) return "Root helper rejected a sensitivity command";
        return "BMA253 I2C error" + (code.isEmpty() ? "" : " (" + code + ")")
            + ("check".equals(what) ? " while checking the chip" : "");
    }

    private static void kill(Process p) {
        try {
            p.destroy();
            if (!p.waitFor(200, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        }
    }

    private static String findSu() {
        for (String su : new String[] { "/system/bin/su", "/sbin/su", "/system/xbin/su" }) {
            if (new File(su).exists()) return su;
        }
        return "su";
    }

    private static String describe(Throwable t) {
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
