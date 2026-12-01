// SPDX-License-Identifier: MIT
package lenovotouch;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import java.util.List;

/**
 * Listens to the clock's proximity sensor (LTR-578 in the top edge) through Android, no root.
 *
 * <p>Lenovo's Things app registers it as a dynamic sensor once its peripheral driver is up, which
 * can be after Kiosk Satellite starts, so a dynamic-sensor callback picks it up late too. Readings
 * arrive on a private handler thread.
 */
final class ProximityWatcher implements SensorEventListener {
    interface Listener {
        void onProximity(long tMs, float counts);
        /** {@code available}: listening; otherwise {@code detail} says why not. */
        void onProximityAvailable(boolean available, String detail);
    }

    private final Listener listener;
    private SensorManager sm;
    private HandlerThread thread;
    private Handler handler;
    private Sensor sensor;
    private SensorManager.DynamicSensorCallback dynamicCallback;

    ProximityWatcher(Listener listener) {
        this.listener = listener;
    }

    synchronized void start(Context context) {
        if (sm != null) return;
        sm = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        if (sm == null) {
            listener.onProximityAvailable(false, "no sensor service");
            return;
        }
        thread = new HandlerThread("lenovo-clock-touch-proximity");
        thread.start();
        handler = new Handler(thread.getLooper());
        if (!register()) {
            listener.onProximityAvailable(false, "waiting for the proximity sensor");
            dynamicCallback = new SensorManager.DynamicSensorCallback() {
                @Override
                public void onDynamicSensorConnected(Sensor s) {
                    if (s.getType() == Sensor.TYPE_PROXIMITY) register();
                }
            };
            sm.registerDynamicSensorCallback(dynamicCallback, handler);
        }
    }

    private synchronized boolean register() {
        if (sm == null || sensor != null) return sensor != null;
        Sensor s = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY);
        if (s == null) {
            List<Sensor> dyn = sm.getDynamicSensorList(Sensor.TYPE_PROXIMITY);
            if (!dyn.isEmpty()) s = dyn.get(0);
        }
        if (s == null) return false;
        if (!sm.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL, handler)) {
            listener.onProximityAvailable(false, "the proximity sensor refused the listener");
            return false;
        }
        sensor = s;
        listener.onProximityAvailable(true, "");
        return true;
    }

    synchronized void stop() {
        if (sm != null) {
            try {
                sm.unregisterListener(this);
                if (dynamicCallback != null) sm.unregisterDynamicSensorCallback(dynamicCallback);
            } catch (Throwable ignored) {
            }
        }
        if (thread != null) thread.quitSafely();
        sm = null;
        sensor = null;
        dynamicCallback = null;
        thread = null;
        handler = null;
    }

    /** Runs {@code r} on the sensor thread after {@code delayMs}, if still listening. */
    synchronized void postDelayed(Runnable r, long delayMs) {
        if (handler != null) handler.postDelayed(r, delayMs);
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        listener.onProximity(SystemClock.elapsedRealtime(), e.values[0]);
    }

    @Override
    public void onAccuracyChanged(Sensor s, int accuracy) {}
}
