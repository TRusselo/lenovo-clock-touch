// SPDX-License-Identifier: MIT
package lenovotouch;

import java.util.Arrays;

/** LineageOS reports the clock's axes, with its panel on its side. The gestures are measured on the chip's. */
public final class ChipAxesTest {
    private static void check(float[] android, float[] chip) {
        float[] got = new float[3];
        ClockSystem.MotionSource.toChip(android, (t, x, y, z) -> { got[0] = x; got[1] = y; got[2] = z; }, 7);
        assert Arrays.equals(got, chip) : Arrays.toString(got);
    }

    public static void main(String[] args) {
        check(new float[] { 0.1f, 9.0f, 3.8f }, new float[] { 9.0f, -0.1f, 3.8f });   // on its base
        check(new float[] { 9.6f, 0.2f, 0.3f }, new float[] { 0.2f, -9.6f, 0.3f });   // on its left side
        check(new float[] { 0f, 0f, -9.8f }, new float[] { 0f, -0f, -9.8f });         // face down
        System.out.println("PASS ChipAxesTest");
    }
}
