// SPDX-License-Identifier: MIT
package lenovotouch;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** The real {@link ClockSystem}. Only calls into Android; what can be decided is decided elsewhere. */
final class AndroidClockSystem implements ClockSystem {
    /** LineageOS's name for the clock. Lenovo's system calls it mt8167s_som. */
    static final String LINEAGE_DEVICE = "cube";
    /** /dev/socket/clocktouch */
    private static final String SERVICE = "clocktouch";
    /** 50 a second, as the root helper reads the chip. */
    private static final int MOTION_PERIOD_US = 20_000;

    static boolean isLineage(String device) {
        return LINEAGE_DEVICE.equals(device);
    }

    @Override
    public boolean isLineage() {
        return isLineage(Build.DEVICE);
    }

    @Override
    public long now() {
        return SystemClock.elapsedRealtime();
    }

    @Override
    public ClockService.Link connect() throws IOException {
        final LocalSocket socket = new LocalSocket();
        try {
            socket.connect(new LocalSocketAddress(SERVICE, LocalSocketAddress.Namespace.RESERVED));
        } catch (IOException e) {
            socket.close();
            throw e;
        }
        return new ClockService.Link() {
            @Override
            public InputStream in() throws IOException {
                return socket.getInputStream();
            }

            @Override
            public OutputStream out() throws IOException {
                return socket.getOutputStream();
            }

            @Override
            public void close() throws IOException {
                try {
                    // Closing alone leaves a thread that is reading asleep.
                    socket.shutdownInput();
                } catch (IOException ignored) {
                    // Already gone.
                }
                socket.close();
            }
        };
    }

    @Override
    public MotionSource motion(Context context, MotionSource.Listener listener) {
        SensorManager sm = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        Sensor sensor = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (sensor == null) return null;
        HandlerThread thread = new HandlerThread("lenovo-clock-touch-motion");
        thread.start();
        SensorEventListener events = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent e) {
                listener.onMotion(e.timestamp / 1_000_000L, e.values[0], e.values[1], e.values[2]);
            }

            @Override
            public void onAccuracyChanged(Sensor s, int accuracy) {}
        };
        if (!sm.registerListener(events, sensor, MOTION_PERIOD_US, new Handler(thread.getLooper()))) {
            thread.quitSafely();
            return null;
        }
        return () -> {
            sm.unregisterListener(events);
            thread.quitSafely();
        };
    }

    @Override
    public Proximity proximity(ProximityWatcher.Listener listener) {
        return isLineage()
            ? new ProximityWatcher(listener, ProximityWatcher.TYPE_COUNT, ProximityWatcher.COUNT_PERIOD_US)
            : new ProximityWatcher(listener);
    }
}
