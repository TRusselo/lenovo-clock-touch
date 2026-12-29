// SPDX-License-Identifier: MIT
package lenovotouch;

import android.content.Context;

/**
 * The clock's system, as far as the plugin needs it. The plugin runs on two:
 *
 * <ul>
 *   <li><b>Lenovo's</b> (Android Things, with or without the root/KS installer): taps come from
 *       Lenovo's own app ({@link SparrowTapClient}), the rest from a root helper ({@link Bma253Tuner}).</li>
 *   <li><b>LineageOS for the clock</b>: taps, sensitivity, screen touches and the temperature come from
 *       its touch service ({@link ClockService}), motion and the top sensor from Android. No root.</li>
 * </ul>
 */
interface ClockSystem extends ClockService.Connector {
    boolean isLineage();

    /** {@code SystemClock.elapsedRealtime()}. */
    long now();

    /** Starts reading the accelerometer, on LineageOS. {@code null} when Android has none. */
    MotionSource motion(Context context, MotionSource.Listener listener);

    /** The sensor in the top edge, telling counts. Not started yet. */
    Proximity proximity(ProximityWatcher.Listener listener);

    interface MotionSource {
        interface Listener {
            /** One reading in m/s2, on the chip's axes, at {@code elapsedRealtime} {@code tMs}. */
            void onMotion(long tMs, float x, float y, float z);
        }

        /** LineageOS reports the clock's axes, with its panel on its side. Tells the same reading on the chip's. */
        static void toChip(float[] v, Listener listener, long tMs) {
            listener.onMotion(tMs, v[1], -v[0], v[2]);
        }

        void stop();
    }

    interface Proximity {
        void start(Context context);
        void stop();
        /** Runs {@code r} on the sensor's thread, if still listening. */
        void postDelayed(Runnable r, long delayMs);
    }
}
