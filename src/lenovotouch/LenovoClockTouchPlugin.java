// SPDX-License-Identifier: MIT
package lenovotouch;

import android.content.Context;
import android.view.View;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.KsTheme;
import me.jxl.kiosk.plugins.OverlayFactory;
import me.jxl.kiosk.plugins.OverlaySpec;
import me.jxl.kiosk.plugins.PluginHost;

/**
 * Kiosk Satellite plugin for Lenovo Smart Clock Gen 1 accelerometer tap gestures.
 *
 * <ul>
 *   <li>Receives hardware single-tap interrupts via {@code SparrowService} (no root required).</li>
 *   <li>Detects Single, Double, and Triple tap Gesture triggers.</li>
 *   <li>With root (Magisk su): keeps the BMA253 tap sensitivity applied, restoring it if Lenovo's
 *       Things app resets the chip, and ignores taps caused by pressing the screen.</li>
 *   <li>Provides a live Tap Tester readout on the settings page.</li>
 * </ul>
 *
 * <p>That is Lenovo's system. On LineageOS for the clock (see {@link ClockSystem}) there is no root and
 * no Lenovo app: {@link ClockService} and {@link MotionFeed} take their place, and everything after
 * them (counting taps, the filters, triggers and settings) is the same.
 *
 * <p>Threads: {@code worker} runs tap timing and the SparrowService connection and never blocks.
 * {@code rootWorker} runs anything that can block on su or the helper process.
 */
public final class LenovoClockTouchPlugin implements KioskPlugin {
    private static final String CONTEXT_OVERLAY_KEY = "ctx";
    private static final String SETUP_NOTE =
        "Configure tap actions in Gestures > Add Gesture > Plugin Trigger (Single tap, Double tap, Triple tap).";
    private static final String TESTER_IDLE =
        "Tap the clock 1, 2, or 3 times to test sensitivity and timing.";
    private static final long CONNECT_RETRY_MS = 15_000L;
    private static final int MAX_CONNECT_ATTEMPTS = 6;
    /** How long a triple tap waits for a late touch report before firing, while the filter is on. */
    static final long TRIPLE_TAP_GRACE_MS = TouchGuard.DEFAULT_MARGIN_MS / 2;

    private static final String SERVICE_MISSING = "The clock's touch service is not answering; trying again";

    private final ClockSystem system;
    /** LineageOS: the touch service and the motion sensor. {@code null} on Lenovo's system. */
    private ClockService service;
    private MotionFeed motionFeed;
    private ClockSystem.MotionSource motionSource;
    private volatile boolean noContext;

    private volatile PluginHost host;
    private volatile boolean stopping;
    private final Map<String, Object> settings = new ConcurrentHashMap<>();

    private ScheduledExecutorService worker;
    private ExecutorService rootWorker;
    private TapRecognizer recognizer;
    private SparrowTapClient sparrowClient;
    private volatile Bma253Tuner tuner;
    private final TouchGuard touchGuard = new TouchGuard();
    private final MotionGuard motionGuard = new MotionGuard();
    private final CoverRecognizer cover = new CoverRecognizer(t -> onCoverDetected());
    private volatile ClockSystem.Proximity proximity;
    private volatile Context appContext;
    private volatile boolean haveContext;
    private volatile String coverStatus = "";

    private volatile boolean sparrowConnected;
    private volatile String sparrowStatus = "Connecting to SparrowService...";
    private volatile String tuningStatus = "Stock sensitivity (Level 7, 375 mg)";
    private volatile String touchStatus = "";
    private volatile String motionStatus = "";
    private volatile String rotationStatus = "";
    /** Rotation last sent to the helper, or -1 when Android's own values are in place. */
    private volatile int requestedRotation = -1;
    private volatile boolean helperWatchesMotion;
    private volatile MotionRecognizer.Pose currentPose;
    private volatile String lastMotionText = "";
    private volatile String pendingUprightRun;
    private final AtomicInteger motionCounter = new AtomicInteger();
    private volatile boolean rootSetupVisible;
    private volatile boolean settingsPageOpen;
    private volatile boolean helperWatchesTouch;
    private volatile boolean helperTouchRequested;
    private final AtomicInteger connectAttempts = new AtomicInteger();
    /** Root settings (level/touch) whose helper start failed; not retried until they change or the plugin restarts. */
    private volatile String rootFailedFor;
    private volatile String lastHelperError;
    private volatile boolean loggedOtherTapEvent;

    private final AtomicInteger detectedCounter = new AtomicInteger();
    private final AtomicInteger ignoredCounter = new AtomicInteger();

    public LenovoClockTouchPlugin() {
        this(new AndroidClockSystem());
    }

    LenovoClockTouchPlugin(ClockSystem system) {
        this.system = system;
    }

    @Override
    public void start(PluginHost host, Map<String, Object> initial) {
        this.host = host;
        this.stopping = false;
        this.sparrowConnected = false;
        this.settingsPageOpen = false;
        this.rootSetupVisible = false;
        this.helperWatchesTouch = false;
        this.connectAttempts.set(0);
        this.rootFailedFor = null;
        this.lastHelperError = null;
        this.loggedOtherTapEvent = false;
        this.detectedCounter.set(0);
        this.ignoredCounter.set(0);
        touchGuard.reset();
        motionGuard.reset();
        this.helperWatchesMotion = false;
        this.currentPose = null;
        this.lastMotionText = "";
        this.pendingUprightRun = null;
        this.motionCounter.set(0);
        this.cover.reset();
        this.coverStatus = "";
        this.appContext = null;
        this.haveContext = false;
        this.noContext = false;
        if (system.isLineage()) sparrowStatus = "Connecting to the clock's touch service...";
        this.rotationStatus = "";
        this.requestedRotation = -1;

        settings.clear();
        if (initial != null) {
            for (Map.Entry<String, Object> e : initial.entrySet()) {
                if (e.getValue() != null) {
                    settings.put(e.getKey(), e.getValue());
                }
            }
        }

        worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "lenovo-clock-touch");
            t.setDaemon(true);
            return t;
        });
        rootWorker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "lenovo-clock-touch-root");
            t.setDaemon(true);
            return t;
        });

        recognizer = new TapRecognizer(worker, new TapRecognizer.Listener() {
            @Override
            public void onTapSequence(int count, long[] gapsMs) {
                onTapSequenceDetected(count, gapsMs, Long.MAX_VALUE);
            }

            @Override
            public void onTapSequence(int count, long[] gapsMs, long firstTapMs) {
                onTapSequenceDetected(count, gapsMs, firstTapMs);
            }
        });

        applyRecognizerSettings();
        touchStatus = ignoreScreenTouches() ? "Screen-touch filter starting..." : "";
        motionStatus = motionGestures() ? "Motion gestures starting..." : "";
        publishInitialReadings();
        updateHostStatus();

        scheduleRootUpdate();

        // Obtain Android Context via a 1x1 invisible transient overlay (public SDK pattern).
        acquireContextAndConnect();
    }

    @Override
    public void configure(Map<String, Object> next) {
        if (next != null) {
            for (Map.Entry<String, Object> e : next.entrySet()) {
                if (e.getValue() != null) {
                    settings.put(e.getKey(), e.getValue());
                }
            }
        }
        applyRecognizerSettings();
        scheduleRootUpdate();
        applyCoverSetting();
        if (!cpuTemperature()) publishCpuTemperature(null);
    }

    @Override
    public void execute(String command, Map<String, Object> arguments) {
        throw new IllegalArgumentException(
            "Lenovo Clock Touch uses Gesture triggers (Gestures > Add Gesture > Plugin Trigger).");
    }

    @Override
    public void onEvent(String event, Map<String, Object> payload) {
        if (stopping || event == null) return;
        if ("settings.page".equals(event)) {
            boolean open = payload != null && Boolean.TRUE.equals(payload.get("open"));
            settingsPageOpen = open;
            Bma253Tuner t = tuner;
            if (t != null) t.setStreaming(open && helperWatchesMotion);
            MotionFeed m = motionFeed();
            if (m != null) m.setStreaming(open);
            if (open) {
                publishText("tap_tester", "Tap tester", TESTER_IDLE);
                publishSensorStatus();
            } else {
                removeText("motion_live");
                removeText("proximity_live");
            }
        } else if ("settings.button".equals(event) && payload != null
                && "setUpright".equals(payload.get("id"))) {
            Object run = payload.get("run");
            setUprightFromCurrent(run == null ? null : run.toString());
        }
    }

    /** "Set current position as upright": asks the helper for the still gravity vector and saves it. */
    private void setUprightFromCurrent(String run) {
        if (system.isLineage()) {
            MotionFeed m = motionFeed();
            if (m == null) {
                setupResult(run, "error", "Motion gestures need to be on and running.");
                return;
            }
            pendingUprightRun = run;
            setupResult(run, "running", "Hold the clock still...");
            m.capture();
            return;
        }
        Bma253Tuner t = tuner;
        if (t == null || !helperWatchesMotion) {
            setupResult(run, "error", "Motion gestures need to be on and running (they need root).");
            return;
        }
        pendingUprightRun = run;
        setupResult(run, "running", "Hold the clock still...");
        if (!t.capture()) {
            pendingUprightRun = null;
            setupResult(run, "error", "The root helper is not running.");
        }
    }

    private void setupResult(String run, String state, String message) {
        PluginHost h = host;
        if (run == null || h == null) return;
        try {
            h.setupResult(run, state, message);
        } catch (Throwable ignored) {
            // Older Kiosk Satellite without setup controls.
        }
    }

    @Override
    public void stop() {
        stopping = true;
        stopProximity();
        if (recognizer != null) {
            recognizer.reset();
        }
        SparrowTapClient client;
        synchronized (this) {
            client = sparrowClient;
            sparrowClient = null;
        }
        if (client != null) {
            client.stop();
        }
        ClockService s;
        synchronized (this) {
            s = service;
            service = null;
        }
        if (s != null) {
            s.stop();
        }
        stopMotion();
        // Stop the root helper first: it also unblocks a rootWorker task waiting on su.
        Bma253Tuner t = tuner;
        tuner = null;
        if (t != null) {
            t.stop();
        }
        shutdown(rootWorker, 300);
        rootWorker = null;
        shutdown(worker, 300);
        worker = null;
        sparrowConnected = false;
    }

    private static void shutdown(ExecutorService exec, long waitMs) {
        if (exec == null) return;
        exec.shutdownNow();
        try {
            exec.awaitTermination(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    // --- Context acquisition & SparrowService connection ---

    private void acquireContextAndConnect() {
        final PluginHost h = host;
        if (h == null || stopping) return;
        connectAttempts.incrementAndGet();
        try {
            h.showOverlay(CONTEXT_OVERLAY_KEY, OverlaySpec.at(OverlaySpec.TOP_LEFT).size(1, 1).touchable(false), new OverlayFactory() {
                @Override
                public View create(Context context, KsTheme theme) {
                    final Context appCtx = context.getApplicationContext();
                    ScheduledExecutorService exec = worker;
                    if (exec != null && !stopping) {
                        try {
                            exec.execute(() -> onContext(appCtx));
                        } catch (RuntimeException ignored) {
                            // Plugin is stopping.
                        }
                    }
                    View v = new View(context);
                    v.post(() -> {
                        try {
                            h.hideOverlay(CONTEXT_OVERLAY_KEY);
                        } catch (Throwable ignored) {
                        }
                    });
                    return v;
                }
            });
        } catch (Throwable t) {
            sparrowStatus = "Unable to acquire Android context: " + t.getMessage();
            publishSensorStatus();
            updateHostStatus();
        }
        // If KS never builds the overlay (for example the screen was not ready), try again.
        ScheduledExecutorService exec = worker;
        if (exec != null && !stopping) {
            try {
                exec.schedule(this::retryConnectIfNeeded, CONNECT_RETRY_MS, TimeUnit.MILLISECONDS);
            } catch (RuntimeException ignored) {
            }
        }
    }

    void retryConnectIfNeeded() {
        if (stopping || haveContext) return;
        synchronized (this) {
            if (sparrowClient != null) return;
        }
        int attempts = connectAttempts.get();
        if (attempts >= MAX_CONNECT_ATTEMPTS && system.isLineage()) {
            // Taps don't need one, only the sensors do.
            noContext = true;
            scheduleRootUpdate();
            return;
        }
        if (attempts >= MAX_CONNECT_ATTEMPTS) {
            sparrowStatus = "Could not get an Android context from Kiosk Satellite; disable and re-enable the plugin";
            publishSensorStatus();
            updateHostStatus();
            return;
        }
        log("No Android context yet; retrying the overlay (attempt " + (attempts + 1) + ")");
        acquireContextAndConnect();
    }

    void onContext(Context context) {
        synchronized (this) {
            appContext = context;
            haveContext = true;
        }
        applyCoverSetting();
        if (system.isLineage()) {
            scheduleRootUpdate();
        } else {
            connectSparrow(context);
        }
    }

    private synchronized void connectSparrow(Context appContext) {
        if (stopping || sparrowClient != null || worker == null) return;
        sparrowClient = new SparrowTapClient(appContext, worker, new SparrowTapClient.Callback() {
            @Override
            public void onConnected() {
                sparrowConnected = true;
                sparrowStatus = "Connected (SparrowService BMA253)";
                publishSensorStatus();
                updateHostStatus();
                log("Connected to Lenovo Smart Clock SparrowService tap listener.");
            }

            @Override
            public void onDisconnected(String reason) {
                sparrowConnected = false;
                sparrowStatus = reason;
                publishSensorStatus();
                updateHostStatus();
                log("SparrowService: " + reason);
            }

            @Override
            public void onTap(int rawEvent, long elapsedRealtimeMs) {
                onRawTap(rawEvent, elapsedRealtimeMs);
            }
        });
        sparrowClient.start();
    }

    // --- Tap gesture handling & live Tap Tester ---

    private void onRawTap(int rawEvent, long tapMs) {
        if (stopping) return;
        if (rawEvent != 0) {
            // Lenovo only enables the chip's single-tap interrupt, and double taps are counted here
            // from single taps, so a hardware double-tap event would count twice. Log it once.
            if (!loggedOtherTapEvent) {
                loggedOtherTapEvent = true;
                log("Ignoring SparrowService tap event " + rawEvent + " (only single taps are used)");
            }
            return;
        }
        if (touchFilterActive() && touchGuard.blocksTap(tapMs)) {
            onTapIgnored("screen was being touched");
            return;
        }
        if (helperWatchesMotion && motionGuard.blocksTap(tapMs)) {
            onTapIgnored("the clock was moving");
            return;
        }
        TapRecognizer rec = recognizer;
        if (rec != null) {
            rec.onRawTap(tapMs);
        }
    }

    private void onTapSequenceDetected(int count, long[] gapsMs, long firstTapMs) {
        if (stopping) return;
        if (touchFilterActive() && firstTapMs != Long.MAX_VALUE && touchGuard.touchedSince(firstTapMs)) {
            onTapIgnored("screen was being touched");
            return;
        }
        if (helperWatchesMotion && firstTapMs != Long.MAX_VALUE && motionGuard.motionSince(firstTapMs)) {
            onTapIgnored("the clock was moving");
            return;
        }
        if (coverGesture() && cover.isCovered()) {
            onTapIgnored("a hand was over the top");
            return;
        }
        int n = detectedCounter.incrementAndGet();
        String label = TapRecognizer.labelForCount(count);
        String triggerId = TapRecognizer.triggerIdForCount(count);
        boolean suppressGesture = settingsPageOpen && pauseGesturesInTester();

        String testerText = formatTesterReadout(label, n, gapsMs, suppressGesture);
        publishText("tap_tester", "Tap tester", testerText);

        PluginHost h = host;
        if (!suppressGesture && triggerId != null && h != null) {
            try {
                h.fireTrigger(triggerId);
            } catch (Throwable t) {
                log("fireTrigger(" + triggerId + ") failed: " + t.getMessage());
            }
        }
    }

    private void onTapIgnored(String why) {
        int n = ignoredCounter.incrementAndGet();
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        publishText("tap_tester", "Tap tester",
            "Ignored tap: " + why + "\n" + time + " · " + n + " ignored since start");
    }

    /** Reports a slam, shake or pose change: tester readout plus the gesture trigger. */
    private void onMotionGesture(String triggerId, String label) {
        if (stopping || !motionGestures()) return;
        fireGesture(triggerId, label);
    }

    /** Tester readout plus the gesture trigger, unless gestures are paused while testing. */
    private void fireGesture(String triggerId, String label) {
        if (stopping) return;
        int n = motionCounter.incrementAndGet();
        boolean suppress = settingsPageOpen && pauseGesturesInTester();
        String text = formatMotionReadout(label, n, currentPose, suppress);
        lastMotionText = text;
        publishText("tap_tester", "Tap tester", text);
        PluginHost h = host;
        if (!suppress && h != null) {
            try {
                h.fireTrigger(triggerId);
            } catch (Throwable t) {
                log("fireTrigger(" + triggerId + ") failed: " + t.getMessage());
            }
        }
    }

    static String formatMotionReadout(String label, int seqNum, MotionRecognizer.Pose pose, boolean paused) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        StringBuilder sb = new StringBuilder();
        sb.append("Gesture Detected: ").append(label).append('\n');
        sb.append('#').append(seqNum).append(" · ").append(time);
        if (pose != null) sb.append(" · position ").append(pose.label);
        if (paused) sb.append(" (gestures paused)");
        return sb.toString();
    }

    static String triggerIdForPose(MotionRecognizer.Pose pose) {
        switch (pose) {
            case FACE_DOWN: return "faceDown";
            case LEFT_SIDE: return "leftSide";
            case RIGHT_SIDE: return "rightSide";
            default: return null;
        }
    }

    static String formatTesterReadout(String label, int seqNum, long[] gapsMs, long windowMs, boolean paused) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        StringBuilder sb = new StringBuilder();
        sb.append("Tap Detected: ").append(label).append('\n');
        sb.append('#').append(seqNum).append(" · ").append(time);
        if (gapsMs != null && gapsMs.length > 0) {
            sb.append(" · gap ");
            for (int i = 0; i < gapsMs.length; i++) {
                if (i > 0) sb.append(", ");
                sb.append(gapsMs[i]).append(" ms");
            }
        }
        sb.append(" · window ").append(windowMs).append(" ms");
        if (paused) {
            sb.append(" (gestures paused)");
        }
        return sb.toString();
    }

    private String formatTesterReadout(String label, int seqNum, long[] gapsMs, boolean paused) {
        return formatTesterReadout(label, seqNum, gapsMs, tapWindowMs(), paused);
    }

    // --- Root helper: sensitivity + screen-touch watcher ---

    private boolean touchFilterActive() {
        return ignoreScreenTouches() && helperWatchesTouch;
    }

    private void scheduleRootUpdate() {
        ExecutorService exec = rootWorker;
        if (exec == null || stopping) return;
        try {
            exec.execute(this::updateRootHelper);
        } catch (RuntimeException ignored) {
            // Stopping.
        }
    }

    /** Runs on rootWorker. Starts, updates or stops the helper to match the settings. */
    private void updateRootHelper() {
        if (stopping) return;
        if (system.isLineage()) {
            updateService();
            return;
        }
        Bma253Sensitivity.Level level = Bma253Sensitivity.forLevel(sensitivityLevel());
        boolean wantTouch = ignoreScreenTouches();
        // Rotation needs the accelerometer too, even with motion gestures off.
        boolean wantMotion = motionGestures() || screenRotation();
        boolean wantRoot = !level.isStock() || wantTouch || wantMotion || cpuTemperature();
        String rootKey = level.level + "/" + wantTouch + "/" + wantMotion + "/" + cpuTemperature();
        Bma253Tuner.MotionConfig motion = motionConfig();
        Bma253Tuner current = tuner;

        if (current != null && current.isRunning()) {
            if (!wantRoot) {
                // Put the chip back to stock before letting go of root.
                current.set(level);
                sleepQuietly(300);
                stopTuner(current);
                tuningStatus = level.summary();
                touchStatus = "";
                motionStatus = "";
                hideRootSetup();
                publishSensorStatus();
                updateHostStatus();
                return;
            }
            if (wantTouch == helperTouchRequested) {
                current.set(level);
                current.sendMotion(motion);
                applyRotation();
                if (!wantMotion && helperWatchesMotion) {
                    helperWatchesMotion = false;
                    motionGuard.reset();
                    motionStatus = "";
                    applyTapGrace();
                    publishSensorStatus();
                } else if (wantMotion && !helperWatchesMotion) {
                    motionStatus = "Motion gestures starting...";
                    publishSensorStatus();
                }
                current.setStreaming(settingsPageOpen && wantMotion);
                return;
            }
            stopTuner(current);
        } else if (current != null) {
            stopTuner(current);
        }

        if (!wantRoot) {
            rootFailedFor = null;
            tuningStatus = level.summary();
            touchStatus = "";
            motionStatus = "";
            hideRootSetup();
            publishSensorStatus();
            updateHostStatus();
            return;
        }
        if (rootKey.equals(rootFailedFor)) {
            // Root already failed for these settings; only a change to them (or a restart) retries su.
            return;
        }
        rootFailedFor = null;
        lastHelperError = null;

        tuningStatus = "Starting root helper (approve Kiosk Satellite in Magisk if asked)...";
        touchStatus = wantTouch ? "Screen-touch filter starting..." : "";
        motionStatus = wantMotion ? "Motion gestures starting..." : "";
        publishSensorStatus();
        Bma253Tuner next = new Bma253Tuner(host, new TunerListener(wantTouch, rootKey));
        tuner = next;
        setHelperWatchesTouch(false);
        helperTouchRequested = wantTouch;
        try {
            next.start(level, wantTouch, motion);
            if (settingsPageOpen && wantMotion) next.setStreaming(true);
        } catch (InterruptedException e) {
            next.stop();
            Thread.currentThread().interrupt();
        }
    }

    // --- LineageOS: the touch service and Android's motion sensor ---

    /** Runs on rootWorker. Starts the service's client and the motion sensor, and brings both up to date. */
    private void updateService() {
        Bma253Sensitivity.Level level = Bma253Sensitivity.forLevel(sensitivityLevel());
        boolean wantTouch = ignoreScreenTouches();
        ClockService s;
        synchronized (this) {
            if (stopping || worker == null) return;
            if (service == null) {
                service = new ClockService(system, worker, new ServiceListener());
                service.configure(level, wantTouch);
                service.start();
            }
            s = service;
        }
        if (!wantTouch) {
            setHelperWatchesTouch(false);
            touchGuard.reset();
            touchStatus = "";
        } else if (!helperWatchesTouch && touchStatus.isEmpty()) {
            touchStatus = "Screen-touch filter starting...";
        }
        s.configure(level, wantTouch);
        updateMotion();
        rotationStatus = screenRotation() ? "Android turns the screen on this system (Settings > Display > Auto-rotate screen)" : "";
        publishSensorStatus();
        updateHostStatus();
    }

    private void updateMotion() {
        if (!motionGestures()) {
            stopMotion();
            motionStatus = "";
            return;
        }
        synchronized (this) {
            if (stopping) return;
            if (motionSource != null) {
                motionFeed.configure(motionConfig());
                return;
            }
            if (!haveContext) {
                motionStatus = noContext ? "Motion gestures unavailable (disable and re-enable the plugin)" : "Motion gestures starting...";
                return;
            }
            MotionFeed feed = new MotionFeed(new ServiceListener());
            feed.configure(motionConfig());
            feed.setStreaming(settingsPageOpen);
            motionSource = system.motion(appContext, feed);
            motionFeed = motionSource == null ? null : feed;
            helperWatchesMotion = motionSource != null;
            motionStatus = motionSource != null ? "Motion gestures on" : "Motion gestures unavailable (no motion sensor)";
        }
        applyTapGrace();
    }

    private synchronized MotionFeed motionFeed() {
        return motionFeed;
    }

    private void stopMotion() {
        synchronized (this) {
            if (motionSource == null) return;
            motionSource.stop();
            motionSource = null;
            motionFeed = null;
            helperWatchesMotion = false;
        }
        motionGuard.reset();
        applyTapGrace();
    }

    /** What the touch service and the motion feed tell. Motion is handled as on Lenovo's system. */
    private final class ServiceListener extends TunerListener implements ClockService.Listener {
        ServiceListener() {
            super(true, "");
        }

        @Override
        public void onConnected() {
            if (stopping) return;
            sparrowConnected = true;
            sparrowStatus = "Connected (touch service, BMA253)";
            log("Connected to the clock's touch service");
            publishSensorStatus();
            updateHostStatus();
        }

        @Override
        public void onDisconnected() {
            if (stopping) return;
            sparrowConnected = false;
            sparrowStatus = SERVICE_MISSING;
            setHelperWatchesTouch(false);
            touchGuard.reset(); // a finger it told of may be gone by the time it is back
            touchStatus = ignoreScreenTouches() ? "Screen-touch filter waiting" : "";
            publishCpuTemperature(null);
            log(SERVICE_MISSING);
            publishSensorStatus();
            updateHostStatus();
        }

        @Override
        public void onTap() {
            onRawTap(0, system.now());
        }

        @Override
        public void onApplied(Bma253Sensitivity.Level level, boolean wrote) {
            if (stopping) return;
            lastHelperError = null;
            tuningStatus = level.summary();
            publishSensorStatus();
        }

        @Override
        public void onError(String message) {
            if (stopping) return;
            tuningStatus = message + "; sensitivity may not be applied, trying again";
            if (!message.equals(lastHelperError)) {
                lastHelperError = message;
                log("Touch service: " + message);
            }
            publishSensorStatus();
        }

        @Override
        public void onTouchAvailable(boolean available, String detail) {
            if (ignoreScreenTouches()) super.onTouchAvailable(available, detail);
        }
    }

    private void stopTuner(Bma253Tuner t) {
        t.stop();
        if (tuner == t) tuner = null;
        requestedRotation = -1; // the helper restores Android's rotation when it exits
        helperWatchesMotion = false;
        motionGuard.reset();
        setHelperWatchesTouch(false);
        touchGuard.reset();
    }

    private Bma253Tuner.MotionConfig motionConfig() {
        return new Bma253Tuner.MotionConfig(motionGestures() || screenRotation(),
            (int) Math.round(slamStrengthG() * 1000), uprightMg());
    }

    /**
     * Brings the screen rotation in line with the setting and the clock's position: portrait on the
     * chosen side, landscape upright, Android's own values back when the setting is off.
     */
    private void applyRotation() {
        Bma253Tuner t = tuner;
        if (t == null || stopping) return; // none on LineageOS, where Android turns the screen
        if (!screenRotation()) {
            if (requestedRotation != -1) {
                requestedRotation = -1;
                t.restoreRotation();
            }
            rotationStatus = "";
            return;
        }
        int r = RotationPolicy.rotationFor(currentPose, RotationPolicy.side(settings.get("rotationSide")));
        if (r >= 0 && r != requestedRotation) {
            requestedRotation = r;
            t.rotate(r);
        }
    }

    /** With rotation on, the chosen side turns the screen instead of firing its trigger. */
    private boolean poseUsedForRotation(MotionRecognizer.Pose pose) {
        return !system.isLineage() && screenRotation() && pose == RotationPolicy.side(settings.get("rotationSide"));
    }

    private boolean screenRotation() {
        return Boolean.TRUE.equals(settings.get("screenRotation"));
    }

    private void setHelperWatchesTouch(boolean watching) {
        helperWatchesTouch = watching;
        applyTapGrace();
    }

    /** While the touch filter is live, triple taps wait briefly so a late touch report can still cancel them. */
    private void applyTapGrace() {
        TapRecognizer rec = recognizer;
        if (rec != null) {
            rec.setMaxTapGraceMs(touchFilterActive() || helperWatchesMotion ? TRIPLE_TAP_GRACE_MS : 0L);
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private class TunerListener implements Bma253Tuner.Listener {
        private final boolean watchTouch;
        private final String rootKey;

        TunerListener(boolean watchTouch, String rootKey) {
            this.watchTouch = watchTouch;
            this.rootKey = rootKey;
        }

        @Override
        public void onApplied(Bma253Sensitivity.Level level, boolean wrote) {
            if (stopping) return;
            lastHelperError = null;
            rootFailedFor = null;
            tuningStatus = level.summary() + " [root]";
            log("BMA253 sensitivity -> " + level.summary() + (wrote ? " (written)" : " (already set)"));
            hideRootSetup();
            publishSensorStatus();
            updateHostStatus();
        }

        @Override
        public void onReapplied(Bma253Sensitivity.Level level) {
            if (stopping) return;
            lastHelperError = null;
            tuningStatus = level.summary() + " [root, restored after a Lenovo reset]";
            log("BMA253 config was reset by the Things app; restored " + level.summary());
            publishSensorStatus();
        }

        @Override
        public void onError(String message) {
            if (stopping) return;
            tuningStatus = message + "; sensitivity may not be applied, retrying every "
                + (Bma253Cli.CHECK_INTERVAL_MS / 1000) + " s";
            if (!message.equals(lastHelperError)) {
                lastHelperError = message;
                log("Root helper: " + message);
            }
            publishSensorStatus();
        }

        @Override
        public void onTouchAvailable(boolean available, String detail) {
            if (stopping) return;
            setHelperWatchesTouch(available && watchTouch);
            touchStatus = available ? "Screen-touch filter on" : "Screen-touch filter unavailable (" + detail + "), retrying";
            if (!available) touchGuard.reset();
            publishSensorStatus();
        }

        @Override
        public void onTouch(boolean down) {
            touchGuard.onTouch(down, system.now());
        }

        @Override
        public void onFailed(boolean rootDenied, String message) {
            if (stopping) return;
            helperWatchesMotion = false;
            motionGuard.reset();
            setHelperWatchesTouch(false);
            touchGuard.reset();
            rootFailedFor = rootKey;
            publishCpuTemperature(null); // no root: "No data", no tile
            motionStatus = !motionGestures() ? ""
                : rootDenied ? "Motion gestures need root"
                : "Motion gestures off (" + message + ")";
            rotationStatus = !screenRotation() ? ""
                : rootDenied ? "Screen rotation needs root"
                : "Screen rotation off (" + message + ")";
            requestedRotation = -1;
            String run = pendingUprightRun;
            pendingUprightRun = null;
            setupResult(run, "error", message);
            boolean sensitivityWanted = !Bma253Sensitivity.forLevel(sensitivityLevel()).isStock();
            if (!sensitivityWanted) {
                tuningStatus = Bma253Sensitivity.forLevel(Bma253Sensitivity.DEFAULT_LEVEL).summary();
            } else if (rootDenied) {
                tuningStatus = message + " — using stock 375 mg (Level 7)";
            } else {
                tuningStatus = message + "; sensitivity is no longer kept";
            }
            touchStatus = !watchTouch ? ""
                : rootDenied ? "Screen-touch filter needs root"
                : "Screen-touch filter off (" + message + ")";
            log("Root helper: " + message);
            // The setup card is for sensitivity; a stock clock without root just loses the touch filter.
            if (rootDenied && sensitivityWanted) {
                rootSetupVisible = true;
                publishText("root_setup", "Root (SU) setup", Bma253Tuner.ROOT_SETUP_INSTRUCTIONS);
            } else {
                hideRootSetup();
            }
            publishSensorStatus();
            updateHostStatus();
        }

        @Override
        public void onMotionAvailable(boolean available, String detail) {
            if (stopping) return;
            helperWatchesMotion = available && motionGestures();
            if (!available) motionGuard.reset();
            motionStatus = !motionGestures() ? ""
                : available ? "Motion gestures on"
                : "Motion gestures unavailable (" + detail + "), retrying";
            applyTapGrace();
            publishSensorStatus();
        }

        @Override
        public void onStrongMotion(long tMs) {
            motionGuard.onStrongMotion(tMs);
        }

        @Override
        public void onSlam(long tMs, int peakMg) {
            log("Slam (peak " + peakMg + " mg)");
            onMotionGesture("slam", "Slam");
        }

        @Override
        public void onShake(long tMs) {
            onMotionGesture("shake", "Shake");
        }

        @Override
        public void onPose(MotionRecognizer.Pose pose, long tMs, boolean initial) {
            currentPose = pose;
            applyRotation();
            if (initial) {
                if (settingsPageOpen) publishSensorStatus();
                return;
            }
            // Upright is the clock's resting position, not a gesture; the chosen rotation side turns
            // the screen instead.
            String trigger = triggerIdForPose(pose);
            if (trigger == null || poseUsedForRotation(pose)) return;
            onMotionGesture(trigger, pose.label);
        }

        @Override
        public void onRotation(int requested, boolean ok, int actual) {
            if (stopping) return;
            if (ok) {
                rotationStatus = requested == RotationPolicy.LANDSCAPE ? "Screen rotation on (landscape)" : "Screen rotation on (portrait)";
            } else {
                rotationStatus = "Screen rotation blocked: set Kiosk Satellite's Screen orientation to Automatic";
                log("Rotation to " + requested + " did not take (display at " + actual + "); KS Screen orientation is probably forced");
            }
            publishSensorStatus();
        }

        @Override
        public void onRotationRestored() {
            log("Android rotation settings restored");
        }

        @Override
        public void onCpuTemperature(Double celsius) {
            if (stopping) return;
            publishCpuTemperature(celsius);
        }

        @Override
        public void onAccel(int xMg, int yMg, int zMg, int maxMg) {
            if (stopping || !settingsPageOpen) return;
            MotionRecognizer.Pose pose = currentPose;
            publishText("motion_live", "Accelerometer", String.format(Locale.US,
                "x %+.2f  y %+.2f  z %+.2f g · peak %.2f g · %s",
                xMg / 1000.0, yMg / 1000.0, zMg / 1000.0, maxMg / 1000.0,
                pose == null ? "position not settled" : pose.label));
        }

        @Override
        public void onCapture(int[] gravityMg) {
            String run = pendingUprightRun;
            pendingUprightRun = null;
            if (gravityMg == null) {
                setupResult(run, "error", "The clock was moving. Leave it still for a second and try again.");
                return;
            }
            String value = gravityMg[0] + "," + gravityMg[1] + "," + gravityMg[2];
            settings.put("uprightReference", value);
            PluginHost h = host;
            try {
                if (h != null) h.updateSettings(java.util.Collections.<String, Object>singletonMap("uprightReference", value));
            } catch (Throwable t) {
                log("Could not save the upright position: " + t.getMessage());
            }
            Bma253Tuner tu = tuner;
            if (tu != null) tu.sendMotion(motionConfig());
            MotionFeed m = motionFeed();
            if (m != null) m.configure(motionConfig());
            setupResult(run, "success", String.format(Locale.US,
                "Saved this position as Upright (%.2f, %.2f, %.2f g).",
                gravityMg[0] / 1000.0, gravityMg[1] / 1000.0, gravityMg[2] / 1000.0));
        }
    }

    private void hideRootSetup() {
        if (rootSetupVisible) {
            rootSetupVisible = false;
            removeText("root_setup");
        }
    }

    // --- Settings helpers & readings ---

    private void applyRecognizerSettings() {
        TapRecognizer rec = recognizer;
        if (rec != null) {
            rec.configure(tapWindowMs(), TapRecognizer.DEFAULT_MAX_TAPS);
        }
        applyTapGrace();
    }

    private int sensitivityLevel() {
        Object v = settings.get("sensitivity");
        int n = v instanceof Number ? ((Number) v).intValue() : Bma253Sensitivity.DEFAULT_LEVEL;
        return Bma253Sensitivity.clamp(n);
    }

    private long tapWindowMs() {
        Object v = settings.get("tapWindowMs");
        long n = v instanceof Number ? ((Number) v).longValue() : TapRecognizer.DEFAULT_WINDOW_MS;
        return Math.max(150L, Math.min(1000L, n));
    }

    private boolean pauseGesturesInTester() {
        Object v = settings.get("pauseGesturesInTester");
        return !(v instanceof Boolean) || (Boolean) v;
    }

    // --- Cover top (proximity sensor, no root) ---

    private boolean coverGesture() {
        Object v = settings.get("coverGesture");
        return !(v instanceof Boolean) || (Boolean) v;
    }

    private synchronized void applyCoverSetting() {
        if (stopping) return;
        boolean ready = haveContext;
        if (!coverGesture()) {
            stopProximity();
            if (!coverStatus.isEmpty()) {
                coverStatus = "";
                publishSensorStatus();
            }
            return;
        }
        if (proximity != null || !ready) return;
        ClockSystem.Proximity w = system.proximity(new ProximityWatcher.Listener() {
            @Override
            public void onProximity(long tMs, float counts) {
                if (stopping) return;
                cover.onReading(tMs, counts);
                ClockSystem.Proximity pw = proximity;
                if (pw != null) {
                    pw.postDelayed(() -> cover.onIdle(system.now()),
                        CoverRecognizer.STILL_NEAR_MS + 50);
                }
                if (settingsPageOpen) {
                    publishText("proximity_live", "Top sensor", String.format(Locale.US, "%.0f counts · %s",
                        counts, counts >= CoverRecognizer.NEAR_COUNTS ? "covered" : "clear"));
                }
            }

            @Override
            public void onProximityAvailable(boolean available, String detail) {
                if (stopping) return;
                coverStatus = available ? "Cover top on" : "Cover top unavailable (" + detail + ")";
                publishSensorStatus();
            }
        });
        proximity = w;
        try {
            w.start(appContext);
        } catch (Throwable t) {
            proximity = null;
            coverStatus = "Cover top unavailable (" + t.getMessage() + ")";
            publishSensorStatus();
        }
    }

    private synchronized void stopProximity() {
        ClockSystem.Proximity w = proximity;
        proximity = null;
        if (w != null) w.stop();
        cover.reset();
    }

    private void onCoverDetected() {
        if (stopping || !coverGesture()) return;
        // A tap sequence still waiting for its window started with the hand arriving: drop it.
        TapRecognizer rec = recognizer;
        if (rec != null) rec.reset();
        fireGesture("coverTop", "Cover top");
    }

    // --- CPU temperature (root helper reads the mtktscpu thermal zone) ---

    static final double TEMP_WARN_C = 80.0;
    private volatile boolean tempPublished;

    private boolean cpuTemperature() {
        Object v = settings.get("cpuTemperature");
        return !(v instanceof Boolean) || (Boolean) v;
    }

    static Map<String, Object> temperatureMetadata() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("unit", "°C");
        m.put("deviceClass", "temperature");
        m.put("stateClass", "measurement");
        m.put("accuracyDecimals", 1);
        return m;
    }

    static String formatTemperatureTile(double celsius) {
        return String.format(Locale.US, "%.0f °C", celsius);
    }

    /** Publishes the HA sensor and the Overview tile, or removes them when the setting is off. */
    private void publishCpuTemperature(Double celsius) {
        PluginHost h = host;
        if (h == null || stopping) return;
        try {
            if (!cpuTemperature()) {
                if (tempPublished) {
                    tempPublished = false;
                    h.removeSensor("cpu_temperature");
                    h.removeStatusTile("cpu_temp");
                }
                return;
            }
            tempPublished = true;
            h.publishSensor("cpu_temperature", "CPU temperature", temperatureMetadata(), celsius);
            if (celsius == null) {
                h.removeStatusTile("cpu_temp");
            } else {
                h.publishStatusTile("cpu_temp", "Temp", celsius >= TEMP_WARN_C ? "warn" : "on",
                    formatTemperatureTile(celsius));
            }
        } catch (Throwable t) {
            // Older Kiosk Satellite without numeric sensors or tiles.
        }
    }

    private boolean motionGestures() {
        Object v = settings.get("motionGestures");
        return !(v instanceof Boolean) || (Boolean) v;
    }

    private double slamStrengthG() {
        Object v = settings.get("slamStrength");
        double g = v instanceof Number ? ((Number) v).doubleValue() : MotionRecognizer.DEFAULT_SLAM_G;
        return Math.max(MotionRecognizer.MIN_SLAM_G, Math.min(MotionRecognizer.MAX_SLAM_G, g));
    }

    /** The saved upright vector ("x,y,z" in milli-g), or the stock stand angle. */
    private int[] uprightMg() {
        return parseUpright(settings.get("uprightReference"));
    }

    static int[] parseUpright(Object v) {
        if (v instanceof String) {
            String[] p = ((String) v).trim().split("\\s*,\\s*");
            if (p.length == 3) {
                try {
                    int[] mg = { Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]) };
                    if (Math.sqrt((double) mg[0] * mg[0] + (double) mg[1] * mg[1] + (double) mg[2] * mg[2]) >= 500) {
                        return mg;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        double[] d = MotionRecognizer.DEFAULT_UPRIGHT;
        return new int[] { (int) Math.round(d[0] * 1000), (int) Math.round(d[1] * 1000), (int) Math.round(d[2] * 1000) };
    }

    private boolean ignoreScreenTouches() {
        Object v = settings.get("ignoreScreenTouches");
        return !(v instanceof Boolean) || (Boolean) v;
    }

    static final String SINGLE_TAP_CAUTION =
        "⚠ Use Single tap with caution: it can fire by accident. Bumping the clock, putting something down "
        + "on the table, a door slamming or pressing the screen hard can register as one tap. Map Single tap "
        + "only to something harmless, and use Double or Triple tap for anything that matters.";

    private void publishInitialReadings() {
        publishText("single_tap_caution", "Single tap caution", SINGLE_TAP_CAUTION);
        publishSensorStatus();
        publishText("tap_tester", "Tap tester", TESTER_IDLE);
    }

    private void publishSensorStatus() {
        String touch = touchStatus;
        String motion = motionStatus;
        publishText("sensor_status", "Sensor & sensitivity",
            sparrowStatus + " · " + tuningStatus + (touch.isEmpty() ? "" : " · " + touch)
                + (motion.isEmpty() ? "" : " · " + motion)
                + (rotationStatus.isEmpty() ? "" : " · " + rotationStatus)
                + (coverStatus.isEmpty() ? "" : " · " + coverStatus));
        PluginHost h = host;
        if (h == null || stopping) return;
        try {
            String tileLevel = sparrowConnected ? "on" : "warn";
            String tileText = sparrowConnected
                ? "Ready (sensitivity " + sensitivityLevel() + "/10)"
                : sparrowStatus;
            h.publishStatusTile("tap_sensor", "Clock Tap", tileLevel, tileText);
        } catch (Throwable ignored) {
        }
    }

    private void updateHostStatus() {
        PluginHost h = host;
        if (stopping || h == null) return;
        try {
            if (sparrowConnected) {
                h.status("Ready — " + SETUP_NOTE, false);
            } else {
                h.status(sparrowStatus, false);
            }
        } catch (Throwable ignored) {
        }
    }

    private void publishText(String key, String name, String value) {
        PluginHost h = host;
        if (stopping || h == null) return;
        try {
            h.publishTextSensor(key, name, value);
        } catch (Throwable ignored) {
        }
    }

    private void removeText(String key) {
        PluginHost h = host;
        if (stopping || h == null) return;
        try {
            h.removeTextSensor(key);
        } catch (Throwable ignored) {
        }
    }

    private void log(String msg) {
        try {
            PluginHost h = host;
            if (h != null) h.log(msg);
        } catch (Throwable ignored) {
        }
    }
}
