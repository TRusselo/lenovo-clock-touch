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
 *
 * <p>On that system Android's proximity sensor tells the chip's counts. LineageOS for the clock only
 * tells near or far there, as Android wants it, and has the counts as a sensor of its own
 * ({@link #TYPE_COUNT}). It is asked for one reading per {@link #COUNT_PERIOD_US}, Lenovo's pace,
 * which {@link CoverRecognizer} is tuned to.
 */
final class ProximityWatcher implements SensorEventListener, ClockSystem.Proximity {
    /** com.lenovo.sensor.proximity_count: the first private type after Android's 0x10000. */
    static final int TYPE_COUNT = 0x10001;
    static final int COUNT_PERIOD_US = 600_000;

    interface Listener {
        void onProximity(long tMs, float counts);
        /** {@code available}: listening; otherwise {@code detail} says why not. */
        void onProximityAvailable(boolean available, String detail);
    }

    private final Listener listener;
    private final int type;
    private final int period;
    private SensorManager sm;
    private HandlerThread thread;
    private Handler handler;
    private Sensor sensor;
    private SensorManager.DynamicSensorCallback dynamicCallback;

    ProximityWatcher(Listener listener) {
        this(listener, Sensor.TYPE_PROXIMITY, SensorManager.SENSOR_DELAY_NORMAL);
    }

    /** {@code period}: microseconds, or one of Android's {@code SENSOR_DELAY_} values. */
    ProximityWatcher(Listener listener, int type, int period) {
        this.listener = listener;
        this.type = type;
        this.period = period;
    }

    @Override
    public synchronized void start(Context context) {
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
                    if (s.getType() == type) register();
                }
            };
            sm.registerDynamicSensorCallback(dynamicCallback, handler);
        }
    }

    private synchronized boolean register() {
        if (sm == null || sensor != null) return sensor != null;
        Sensor s = sm.getDefaultSensor(type);
        if (s == null) {
            List<Sensor> dyn = sm.getDynamicSensorList(type);
            if (!dyn.isEmpty()) s = dyn.get(0);
        }
        if (s == null) return false;
        if (!sm.registerListener(this, s, period, handler)) {
            listener.onProximityAvailable(false, "the proximity sensor refused the listener");
            return false;
        }
        sensor = s;
        listener.onProximityAvailable(true, "");
        return true;
    }

    @Override
    public synchronized void stop() {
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
    @Override
    public synchronized void postDelayed(Runnable r, long delayMs) {
        if (handler != null) handler.postDelayed(r, delayMs);
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        listener.onProximity(SystemClock.elapsedRealtime(), e.values[0]);
    }

    @Override
    public void onAccuracyChanged(Sensor s, int accuracy) {}
}
