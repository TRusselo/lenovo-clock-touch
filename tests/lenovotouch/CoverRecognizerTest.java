// SPDX-License-Identifier: MIT
package lenovotouch;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;

public final class CoverRecognizerTest {
    public static void main(String[] args) throws Exception {
        testReplay();
        testTapDoesNotCover();
        testStillHandCountsViaIdle();
        testRearm();
    }

    /**
     * The close-range run on the clock (2026-12-01): touching, 1 cm and 2 cm each fire once; 3 cm,
     * 5 cm and waves at any speed fire nothing; nothing fires while clear.
     */
    private static void testReplay() throws Exception {
        List<String> fired = new ArrayList<>();
        String[] step = { "" };
        CoverRecognizer c = new CoverRecognizer(t -> fired.add(step[0]));
        try (BufferedReader in = new BufferedReader(new FileReader("tests/fixtures/proximity-2026-12-01.csv"))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("#") || line.startsWith("t_ms")) continue;
                String[] p = line.split(",");
                step[0] = p[2];
                c.onReading(Long.parseLong(p[0]), Float.parseFloat(p[1]));
            }
        }
        assert fired.equals(java.util.Arrays.asList("touch", "1cm", "2cm")) : fired;
    }

    /** A tap on the top edge covers the sensor for one reading at most. */
    private static void testTapDoesNotCover() {
        List<Long> fired = new ArrayList<>();
        CoverRecognizer c = new CoverRecognizer(fired::add);
        c.onReading(0, 47);
        c.onReading(600, 650);   // finger on the top edge
        c.onReading(1200, 48);   // lifted before the next reading
        c.onIdle(2200);
        assert fired.isEmpty() : fired;
        assert !c.isCovered();
    }

    /** The driver only reports changes: a perfectly still hand may send one reading. */
    private static void testStillHandCountsViaIdle() {
        List<Long> fired = new ArrayList<>();
        CoverRecognizer c = new CoverRecognizer(fired::add);
        c.onReading(0, 45);
        c.onReading(600, 400);
        c.onIdle(600 + CoverRecognizer.STILL_NEAR_MS - 1);
        assert fired.isEmpty();
        c.onIdle(600 + CoverRecognizer.STILL_NEAR_MS);
        assert fired.size() == 1 && c.isCovered();
    }

    /** One cover fires once; it re-arms only after a clear reading below 70. */
    private static void testRearm() {
        List<Long> fired = new ArrayList<>();
        CoverRecognizer c = new CoverRecognizer(fired::add);
        long t = 0;
        for (int i = 0; i < 6; i++) c.onReading(t += 600, 500);
        assert fired.size() == 1;
        c.onReading(t += 600, 80);    // between thresholds: not re-armed
        c.onReading(t += 600, 500);
        c.onReading(t += 600, 500);
        assert fired.size() == 1;
        c.onReading(t += 600, 50);    // clear
        c.onReading(t += 600, 500);
        c.onReading(t += 600, 500);
        assert fired.size() == 2 : fired;
    }
}
