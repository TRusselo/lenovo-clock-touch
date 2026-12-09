// SPDX-License-Identifier: MIT
package lenovotouch;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;

public final class CpuTemperatureTest {
    public static void main(String[] args) throws Exception {
        // The clock's zones as of 2026-12-09: the CPU zone is found by type, not by number.
        File root = Files.createTempDirectory("thermal").toFile();
        zone(root, 0, "mtktswmt", "0");
        zone(root, 1, "mtktscpu", "68500");
        zone(root, 2, "mtktspmic", "59000");
        File temp = CpuTemperature.findZone(root, CpuTemperature.CPU_ZONE_TYPE);
        assert temp != null && temp.getParentFile().getName().equals("thermal_zone1") : temp;
        assert CpuTemperature.readMilliC(temp) == 68500;

        // Renumbered zones still work; a missing type gives null.
        File root2 = Files.createTempDirectory("thermal").toFile();
        zone(root2, 4, "mtktscpu", "40600");
        assert CpuTemperature.readMilliC(CpuTemperature.findZone(root2, "mtktscpu")) == 40600;
        assert CpuTemperature.findZone(root2, "nope") == null;
        assert CpuTemperature.readMilliC(null) == null;

        // Parsing: 0 means "no sensor"; junk and implausible values are unreadable, never zero.
        assert CpuTemperature.parseMilliC("71000\n") == 71000;
        assert CpuTemperature.parseMilliC("0") == null;
        assert CpuTemperature.parseMilliC("-50000") == null;
        assert CpuTemperature.parseMilliC("200000") == null;
        assert CpuTemperature.parseMilliC("abc") == null;
        assert CpuTemperature.parseMilliC(null) == null;

        // What Home Assistant gets: a temperature sensor in degrees C, like the Echo Plus plugin.
        Map<String, Object> m = LenovoClockTouchPlugin.temperatureMetadata();
        assert "°C".equals(m.get("unit")) && "temperature".equals(m.get("deviceClass"));
        assert "measurement".equals(m.get("stateClass")) && Integer.valueOf(1).equals(m.get("accuracyDecimals"));
        assert "69 °C".equals(LenovoClockTouchPlugin.formatTemperatureTile(68.5)) || "68 °C".equals(LenovoClockTouchPlugin.formatTemperatureTile(68.5));
        assert "45 °C".equals(LenovoClockTouchPlugin.formatTemperatureTile(45.0));
    }

    private static void zone(File root, int n, String type, String temp) throws IOException {
        File z = new File(root, "thermal_zone" + n);
        z.mkdirs();
        try (FileWriter w = new FileWriter(new File(z, "type"))) { w.write(type + "\n"); }
        try (FileWriter w = new FileWriter(new File(z, "temp"))) { w.write(temp + "\n"); }
    }
}
