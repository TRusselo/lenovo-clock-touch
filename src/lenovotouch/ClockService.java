// SPDX-License-Identifier: MIT
package lenovotouch;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Talks to the touch service of LineageOS for the clock (clocktouchd in that ROM).
 *
 * <p>It takes {@code set <range> <threshold>}, {@code touch 0|1} and {@code quit}, a line each, and
 * tells {@code applied <range> <threshold> wrote|kept}, {@code error apply <errno>}, {@code tap 0},
 * {@code touch 0|1}, {@code touch-ready}, {@code touch-unavailable <errno>} and {@code temp <milli-C>}.
 *
 * <p>The connection is kept up for as long as the plugin runs: the service may start later than Kiosk
 * Satellite, or start over. It forgets the settings then, so they are sent with every connection.
 *
 * <p>Threading: {@link #start}, {@link #configure} and {@link #stop} don't wait for the service. The
 * listener is called on the reader thread.
 */
final class ClockService {
    static final long RETRY_MS = 1_000L;
    static final long RETRY_MAX_MS = 30_000L;
    static final long REAPPLY_MS = 10_000L;

    interface Link {
        InputStream in() throws IOException;
        OutputStream out() throws IOException;
        /** Also wakes a thread that is reading. */
        void close() throws IOException;
    }

    interface Connector {
        Link connect() throws IOException;
    }

    interface Listener {
        void onConnected();
        /** The service went away or never answered. Told once, then tried again until it is back. */
        void onDisconnected();
        void onTap();
        void onApplied(Bma253Sensitivity.Level level, boolean wrote);
        void onError(String message);
        void onTouchAvailable(boolean available, String detail);
        void onTouch(boolean down);
        void onCpuTemperature(Double celsius);
    }

    private final Connector connector;
    private final ScheduledExecutorService worker;
    private final Listener listener;
    private final long retryMs;
    private final long reapplyMs;

    private Bma253Sensitivity.Level level = Bma253Sensitivity.forLevel(Bma253Sensitivity.DEFAULT_LEVEL);
    private boolean watchTouch;
    private Link link;
    private Thread thread;
    private volatile boolean stopped;

    ClockService(Connector connector, ScheduledExecutorService worker, Listener listener) {
        this(connector, worker, listener, RETRY_MS, REAPPLY_MS);
    }

    ClockService(Connector connector, ScheduledExecutorService worker, Listener listener, long retryMs, long reapplyMs) {
        this.connector = connector;
        this.worker = worker;
        this.listener = listener;
        this.retryMs = retryMs;
        this.reapplyMs = reapplyMs;
    }

    synchronized void start() {
        if (thread != null || stopped) return;
        thread = new Thread(this::run, "lenovo-clock-touch-service");
        thread.setDaemon(true);
        thread.start();
    }

    /** What the service should do from now on. Only changes are sent. */
    synchronized void configure(Bma253Sensitivity.Level level, boolean watchTouch) {
        boolean newLevel = level != this.level;
        boolean newTouch = watchTouch != this.watchTouch;
        this.level = level;
        this.watchTouch = watchTouch;
        if (newLevel) sendLevel();
        if (newTouch) send(watchTouch ? "touch 1" : "touch 0");
    }

    void stop() {
        Thread t;
        synchronized (this) {
            stopped = true;
            send("quit");
            closeLink();
            t = thread;
            thread = null;
        }
        if (t != null) t.interrupt();
    }

    private void run() {
        long wait = retryMs;
        boolean told = false;
        while (!stopped) {
            Link l = null;
            try {
                l = connector.connect();
                synchronized (this) {
                    if (stopped) {
                        l.close();
                        return;
                    }
                    link = l;
                }
                listener.onConnected();
                told = false;
                wait = retryMs;
                synchronized (this) {
                    sendLevel();
                    if (watchTouch) send("touch 1");
                }
                BufferedReader in = new BufferedReader(new InputStreamReader(l.in(), StandardCharsets.US_ASCII));
                String line;
                while ((line = in.readLine()) != null && !stopped) hear(line.trim());
            } catch (IOException | RuntimeException ignored) {
                // Not there, or gone.
            }
            synchronized (this) {
                closeLink();
            }
            if (stopped) return;
            if (!told) {
                told = true;
                listener.onDisconnected();
            }
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                return;
            }
            wait = Math.min(RETRY_MAX_MS, wait * 2);
        }
    }

    private void hear(String line) {
        String[] p = line.split("\\s+");
        try {
            switch (p[0]) {
                case "tap":
                    if (p.length > 1 && "0".equals(p[1])) listener.onTap();
                    return;
                case "touch":
                    if (p.length > 1) listener.onTouch("1".equals(p[1]));
                    return;
                case "touch-ready":
                    listener.onTouchAvailable(true, "");
                    return;
                case "touch-unavailable":
                    listener.onTouchAvailable(false, p.length > 1 ? p[1] : "");
                    return;
                case "temp": {
                    Integer milli = CpuTemperature.parseMilliC(p.length > 1 ? p[1] : null);
                    listener.onCpuTemperature(milli == null ? null : milli / 1000.0);
                    return;
                }
                case "applied": {
                    Bma253Sensitivity.Level l = p.length < 3 ? null
                        : Bma253Sensitivity.forRegisters(Integer.decode(p[1]), Integer.decode(p[2]));
                    listener.onApplied(l == null ? currentLevel() : l, line.endsWith(" wrote"));
                    return;
                }
                case "error":
                    if (p.length > 1 && "apply".equals(p[1])) {
                        listener.onError(Bma253Tuner.describeError(line));
                        reapplyLater();
                    } else {
                        listener.onError("The touch service refused a command");
                    }
                    return;
                default:
                    // A newer service may say more.
            }
        } catch (NumberFormatException ignored) {
            if ("applied".equals(p[0])) listener.onApplied(currentLevel(), line.endsWith(" wrote"));
        }
    }

    private synchronized Bma253Sensitivity.Level currentLevel() {
        return level;
    }

    /** The service tries the chip once per request. */
    private void reapplyLater() {
        try {
            worker.schedule(() -> {
                synchronized (this) {
                    if (!stopped) sendLevel();
                }
            }, reapplyMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignored) {
            // The plugin is stopping.
        }
    }

    private void sendLevel() {
        send("set " + level.rangeReg + " " + level.int9Reg);
    }

    /** Holding the lock. Nothing is lost when it fails: the reader connects again and sends everything. */
    private void send(String line) {
        if (link == null) return;
        try {
            OutputStream out = link.out();
            out.write((line + "\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException e) {
            closeLink();
        }
    }

    private void closeLink() {
        Link l = link;
        link = null;
        if (l == null) return;
        try {
            l.close();
        } catch (IOException ignored) {
        }
    }
}
