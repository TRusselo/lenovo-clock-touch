// SPDX-License-Identifier: MIT
package lenovotouch;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Root-helper side of screen rotation: locks Android's rotation with {@code settings put system}.
 *
 * <p>The clock's panel is natively portrait (480x800); landscape is rotation 1. Android has no
 * rotation sensor here, so the plugin decides from the BMA253 and the helper sets
 * {@code accelerometer_rotation=0} and {@code user_rotation=N}. The values found before the first
 * change are kept and put back by {@link #restore()}, which the helper also runs when it exits.
 *
 * <p>Kiosk Satellite's own Screen orientation setting must be Automatic: a forced orientation
 * there overrides this. After each change the helper reads the display rotation back and reports
 * {@code rotation N ok} or {@code rotation N blocked <actual>}.
 */
final class ScreenRotator {
    interface Out {
        void emit(String line);
    }

    private static final String SETTINGS = "/system/bin/settings";
    /** The logical display's rotation, from {@code dumpsys display} ("mOverrideDisplayInfo=... rotation N"). */
    private static final Pattern ROTATION = Pattern.compile("mOverrideDisplayInfo=DisplayInfo\\{.*?, rotation (\\d)");

    private final Out out;
    private String origAccel;
    private String origUser;
    private boolean changed;

    ScreenRotator(Out out) {
        this.out = out;
    }

    synchronized void rotate(int rotation) {
        if (rotation < 0 || rotation > 3) return;
        if (!changed) {
            origAccel = get("accelerometer_rotation");
            origUser = originalUserRotation(origAccel, get("user_rotation"));
            changed = true;
            out.emit("rotation-saved " + origAccel + " " + origUser);
        }
        put("accelerometer_rotation", "0");
        put("user_rotation", Integer.toString(rotation));
        try {
            Thread.sleep(700);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int actual = displayRotation();
        out.emit("rotation " + rotation + (actual == rotation ? " ok" : " blocked " + actual));
    }

    /**
     * The {@code user_rotation} to restore later. A rotation lock that isn't landscape is almost
     * certainly a portrait lock this plugin left behind (a helper killed before it could restore),
     * so landscape is put back instead. The clock installer locks landscape the same way (0, 1).
     */
    static String originalUserRotation(String accel, String user) {
        if ("0".equals(accel) && user != null && !Integer.toString(RotationPolicy.LANDSCAPE).equals(user)) {
            return Integer.toString(RotationPolicy.LANDSCAPE);
        }
        return user;
    }

    /** Puts back the values found before the first change. Safe to call repeatedly. */
    synchronized void restore() {
        if (!changed) return;
        if (origAccel != null) put("accelerometer_rotation", origAccel);
        if (origUser != null) put("user_rotation", origUser);
        changed = false;
        out.emit("rotation-restored " + origAccel + " " + origUser);
    }

    private static String get(String key) {
        String v = run(SETTINGS, "get", "system", key).trim();
        return v.isEmpty() || "null".equals(v) ? null : v;
    }

    private static void put(String key, String value) {
        run(SETTINGS, "put", "system", key, value);
    }

    private static int displayRotation() {
        Matcher m = ROTATION.matcher(run("/system/bin/dumpsys", "display"));
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    private static String run(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null && sb.length() < 65536) sb.append(line).append('\n');
            }
            if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly();
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }
}
