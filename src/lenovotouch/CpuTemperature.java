// SPDX-License-Identifier: MIT
package lenovotouch;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;

/**
 * Reads the clock's CPU temperature from the kernel thermal zone named {@value #CPU_ZONE_TYPE}.
 *
 * <p>The MT8167S exposes three zones: mtktswmt (Wi-Fi/BT combo chip, always 0 here), mtktscpu (the
 * SoC) and mtktspmic (the power chip, which only follows the CPU). The files are world-readable, but
 * SELinux lets only root read them, so this runs in the root helper. The zone is looked up by its
 * type, not its number. Values are milli-degrees Celsius.
 */
final class CpuTemperature {
    static final String CPU_ZONE_TYPE = "mtktscpu";
    static final File THERMAL = new File("/sys/class/thermal");

    private CpuTemperature() {}

    /** The {@code temp} file of the zone whose {@code type} is {@code type}, or {@code null}. */
    static File findZone(File thermalRoot, String type) {
        File[] zones = thermalRoot.listFiles();
        if (zones == null) return null;
        java.util.Arrays.sort(zones);
        for (File z : zones) {
            if (!z.getName().matches("thermal_zone[0-9]+")) continue;
            if (type.equals(readLine(new File(z, "type")))) return new File(z, "temp");
        }
        return null;
    }

    /** Milli-degrees from a {@code temp} file, or {@code null} if unreadable or implausible. */
    static Integer readMilliC(File temp) {
        if (temp == null) return null;
        return parseMilliC(readLine(temp));
    }

    /** Parses a thermal {@code temp} value; plausible range -40 to 150 degrees C, 0 counts as "no sensor". */
    static Integer parseMilliC(String raw) {
        if (raw == null) return null;
        try {
            int v = Integer.parseInt(raw.trim());
            if (v == 0 || v < -40_000 || v > 150_000) return null;
            return v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String readLine(File f) {
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String s = r.readLine();
            return s == null ? null : s.trim();
        } catch (IOException e) {
            return null;
        }
    }
}
