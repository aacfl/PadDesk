package com.paddesk.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** DisplayService: window/system brightness + auto-brightness detection, and screen capture. */
public final class DisplayService {
    public static final int REQ_SCREEN_CAPTURE = 2002;
    private static final int NOTIFY_CAPTURE = 3001;
    private static final int AOD_BRIGHTNESS = 12;
    private static final int SLEEP_BRIGHTNESS = 8;
    private static final long SLEEP_CHECK_INTERVAL_MS = 15000L;

    private static WeakReference<MainActivity> activityRef = new WeakReference<>(null);

    private final Context context;
    private final EventBus events;
    private final StreamService streams;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Handler settingsHandler = new Handler(Looper.getMainLooper());
    private final Handler autoHandler = new Handler(Looper.getMainLooper());
    private final Map<String, Integer> windowLevels = new HashMap<>();
    private volatile long lastInteractionAt = System.currentTimeMillis();
    private boolean sleepActive = false;
    private boolean sleepApplied = false;
    private boolean aodActive = false;
    private boolean tickerStarted = false;
    private boolean autoRunning = false;
    private float autoTarget = -1f;
    private float autoCurrent = -1f;
    private float autoSmoothedLux = -1f;
    private long autoLastTickMs = 0L;
    private int lastAutoApplied = -1;
    private SensorManager autoSensorManager;
    private SensorEventListener autoListener;
    private final Runnable autoTicker = new Runnable() {
        @Override
        public void run() {
            if (!autoRunning) return;
            try {
                autoTick();
            } catch (Exception ignored) {
            }
            autoHandler.postDelayed(this, 50L);
        }
    };
    private final Runnable sleepTicker = new Runnable() {
        @Override
        public void run() {
            try {
                updateSleepState(loadDisplaySettings());
            } catch (Exception ignored) {
            }
            settingsHandler.postDelayed(this, SLEEP_CHECK_INTERVAL_MS);
        }
    };

    private static final class CaptureSession {
        String moduleId;
        String streamId;
        MediaProjection projection;
        VirtualDisplay display;
        ImageReader reader;
        HandlerThread thread;
        Handler handler;
        volatile boolean running;
        boolean stopping;
        long lastFrameMs;
    }

    private CaptureSession capture;
    private CountDownLatch captureLatch;
    private JSONObject captureResult;
    private String pendingModuleId;
    private String pendingStreamId;

    public DisplayService(Context context, EventBus events, StreamService streams) {
        this.context = context.getApplicationContext();
        this.events = events;
        this.streams = streams;
    }

    public static void attachActivity(MainActivity activity) {
        activityRef = new WeakReference<>(activity);
    }

    public static void detachActivity() {
        activityRef = new WeakReference<>(null);
    }

    public static MainActivity getActivity() {
        return activityRef.get();
    }

    private static JSONObject error(String code, String message, boolean retryable) {
        try {
            JSONObject err = new JSONObject();
            err.put("code", code);
            err.put("message", message);
            err.put("retryable", retryable);
            JSONObject res = new JSONObject();
            res.put("ok", false);
            res.put("error", err);
            return res;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static JSONObject ok(JSONObject result) throws Exception {
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("result", result);
        return res;
    }

    private boolean hasLightSensor() {
        SensorManager sm = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        return sm != null && sm.getDefaultSensor(Sensor.TYPE_LIGHT) != null;
    }

    private boolean canWriteSystem() {
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                return Settings.System.canWrite(context);
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    private int systemBrightness() {
        try {
            return Settings.System.getInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 255);
        } catch (Exception e) {
            return 255;
        }
    }

    private int systemMode() {
        try {
            return Settings.System.getInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, 0);
        } catch (Exception e) {
            return 0;
        }
    }

    public JSONObject brightnessGet(String moduleId, JSONObject args) throws Exception {
        String scope = args.optString("scope", "window");
        boolean hasLight = hasLightSensor();
        boolean canWrite = canWriteSystem();
        JSONObject result = new JSONObject();
        result.put("scope", scope);
        result.put("hasLightSensor", hasLight);
        result.put("autoSupported", hasLight);
        result.put("canWriteSystem", canWrite);
        if ("system".equals(scope)) {
            result.put("level", systemBrightness());
            result.put("mode", systemMode() == 1 ? "auto" : "manual");
        } else if ("window".equals(scope)) {
            Integer lvl = windowLevels.get(moduleId);
            result.put("level", lvl == null ? 255 : lvl);
            result.put("mode", "manual");
        } else {
            return error("PAD-DSP-003", "invalid brightness scope: " + scope, false);
        }
        return ok(result);
    }

    public JSONObject brightnessSet(String moduleId, JSONObject args) throws Exception {
        String scope = args.optString("scope", "window");
        boolean hasLight = hasLightSensor();
        if ("window".equals(scope)) {
            int level = args.has("level") ? args.optInt("level", 255) : (windowLevels.containsKey(moduleId) ? windowLevels.get(moduleId) : 255);
            if (level < 0 || level > 255) return error("PAD-DSP-003", "level must be 0..255", false);
            windowLevels.put(moduleId, level);
            final float brightness = level / 255f;
            mainHandler.post(() -> {
                MainActivity a = activityRef.get();
                if (a != null) a.setWindowBrightness(brightness);
            });
            JSONObject result = new JSONObject();
            result.put("scope", scope);
            result.put("level", level);
            result.put("mode", "manual");
            publishBrightness(moduleId, scope, level, "manual", "module");
            return ok(result);
        }
        if (!"system".equals(scope)) return error("PAD-DSP-003", "invalid brightness scope: " + scope, false);
        String mode = args.optString("mode", "");
        int level = args.has("level") ? args.optInt("level", systemBrightness()) : systemBrightness();
        if (args.has("level") && (level < 0 || level > 255)) return error("PAD-DSP-003", "level must be 0..255", false);
        if (!mode.isEmpty() && !"manual".equals(mode) && !"auto".equals(mode)) {
            return error("PAD-DSP-003", "mode must be manual or auto", false);
        }
        if ("auto".equals(mode) && !hasLight) {
            return error("PAD-DSP-006", "auto brightness unsupported: no ambient light sensor", false);
        }
        if (!canWriteSystem()) {
            return error("PAD-DSP-007", "WRITE_SETTINGS permission required", true);
        }
        try {
            if ("auto".equals(mode)) {
                Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC);
            } else {
                if ("manual".equals(mode)) {
                    Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                }
                if (args.has("level") || !"manual".equals(mode)) {
                    Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, level);
                }
            }
        } catch (SecurityException e) {
            return error("PAD-DSP-007", "WRITE_SETTINGS permission required", true);
        } catch (Exception e) {
            return error("PAD-DSP-005", "brightness set failed: " + e.getMessage(), false);
        }
        String actualMode = systemMode() == 1 ? "auto" : "manual";
        int actualLevel = systemBrightness();
        JSONObject result = new JSONObject();
        result.put("scope", scope);
        result.put("level", actualLevel);
        result.put("mode", actualMode);
        result.put("hasLightSensor", hasLight);
        result.put("autoSupported", hasLight);
        publishBrightness(moduleId, scope, actualLevel, actualMode, "module");
        return ok(result);
    }

    private void publishBrightness(String moduleId, String scope, int level, String mode, String source) {
        try {
            JSONObject p = new JSONObject();
            p.put("scope", scope);
            p.put("level", level);
            p.put("mode", mode);
            p.put("source", source);
            events.publish("core.display", "core.display.brightness.changed", p);
        } catch (Exception ignored) {
        }
    }

    // ---- Framework display settings (0.10.0) ----

    private File settingsFile() {
        return new File(ConfigStore.frameworkDir(context), "display.json");
    }

    private JSONObject loadDisplaySettings() {
        JSONObject o = ConfigStore.readJson(settingsFile());
        try {
            if (!o.has("brightness")) o.put("brightness", systemBrightness());
            if (!o.has("timeoutMs")) {
                long t = 60000L;
                try {
                    t = Settings.System.getLong(context.getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, 60000L);
                } catch (Exception ignored) {
                }
                o.put("timeoutMs", t);
            }
            if (!o.has("keepAwake")) o.put("keepAwake", false);
            if (!o.has("autoBrightness")) o.put("autoBrightness", false);
            if (!o.has("sleepMode")) o.put("sleepMode", false);
            if (!o.has("sleepStart")) o.put("sleepStart", "22:00");
            if (!o.has("sleepEnd")) o.put("sleepEnd", "07:00");
            if (!o.has("aod")) o.put("aod", false);
        } catch (Exception ignored) {
        }
        return o;
    }

    private void saveDisplaySettings(JSONObject o) throws Exception {
        ConfigStore.writeJsonAtomic(settingsFile(), o);
    }

    private static int parseMinutes(String value, int fallback) {
        try {
            String[] parts = value.trim().split(":");
            if (parts.length != 2) return fallback;
            int h = Integer.parseInt(parts[0].trim());
            int m = Integer.parseInt(parts[1].trim());
            if (h < 0 || h > 23 || m < 0 || m > 59) return fallback;
            return h * 60 + m;
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String normalizeTime(String value, String fallback) {
        try {
            String[] parts = value.trim().split(":");
            if (parts.length != 2) return null;
            int h = Integer.parseInt(parts[0].trim());
            int m = Integer.parseInt(parts[1].trim());
            if (h < 0 || h > 23 || m < 0 || m > 59) return null;
            return String.format("%02d:%02d", h, m);
        } catch (Exception e) {
            return fallback == null ? null : fallback;
        }
    }

    private boolean inSleepWindow(JSONObject o) {
        if (!o.optBoolean("sleepMode", false)) return false;
        int start = parseMinutes(o.optString("sleepStart", "22:00"), 22 * 60);
        int end = parseMinutes(o.optString("sleepEnd", "07:00"), 7 * 60);
        if (start == end) return false;
        Calendar c = Calendar.getInstance();
        int now = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        if (start < end) return now >= start && now < end;
        return now >= start || now < end;
    }

    private void writeSystemTimeout(long ms) {
        if (!canWriteSystem()) return;
        try {
            Settings.System.putLong(context.getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, ms);
        } catch (Exception e) {
            LogService.w("DisplayService", "timeout write failed: " + e.getMessage());
        }
    }

    private void applyKeepAwake() {
        JSONObject o = loadDisplaySettings();
        boolean aod = o.optBoolean("aod", false);
        boolean keep = o.optBoolean("keepAwake", false) || aod || aodActive;
        if (sleepApplied && !aod && !aodActive) keep = false;
        final boolean flag = keep;
        mainHandler.post(() -> {
            MainActivity a = activityRef.get();
            if (a != null) a.setKeepScreenOn(flag);
        });
    }

    private void applyWindowBrightnessValue(int level) {
        final float b = Math.max(0, Math.min(255, level)) / 255f;
        mainHandler.post(() -> {
            MainActivity a = activityRef.get();
            if (a != null) a.setWindowBrightness(b);
        });
    }

    private void clearWindowBrightnessOverride() {
        mainHandler.post(() -> {
            MainActivity a = activityRef.get();
            if (a != null) a.setWindowBrightness(-1f);
        });
    }

    // ---- Framework-managed auto brightness (0.10.1): faster response + smooth transitions ----

    private boolean startAutoBrightness(JSONObject o) {
        if (!hasLightSensor()) return false;
        if (autoRunning) return true;
        SensorManager sm = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        Sensor light = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_LIGHT);
        if (light == null) return false;
        autoSensorManager = sm;
        autoTarget = -1f;
        autoCurrent = Math.max(0f, Math.min(255f, o.optInt("brightness", systemBrightness())));
        autoSmoothedLux = -1f;
        autoLastTickMs = 0L;
        lastAutoApplied = -1;
        autoRunning = true;
        autoListener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {
                if (!autoRunning || event == null || event.values == null || event.values.length == 0) return;
                float lux = Math.max(0f, event.values[0]);
                if (autoSmoothedLux < 0f) {
                    autoSmoothedLux = lux;
                } else {
                    // React quickly when getting brighter, ease off when getting darker.
                    float alpha = lux > autoSmoothedLux ? 0.7f : 0.3f;
                    autoSmoothedLux += (lux - autoSmoothedLux) * alpha;
                }
                // Perceptual curve: 0 lux -> 16, 10 -> 73, 100 -> 126, 1000 -> 181, 10000 -> 236.
                float target = 16f + 55f * (float) Math.log10(autoSmoothedLux + 1.0);
                autoTarget = Math.max(12f, Math.min(255f, target));
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {
            }
        };
        try {
            sm.registerListener(autoListener, light, SensorManager.SENSOR_DELAY_UI);
        } catch (Exception e) {
            LogService.w("DisplayService", "auto brightness sensor register failed: " + e.getMessage());
            autoListener = null;
            autoRunning = false;
            return false;
        }
        autoHandler.removeCallbacks(autoTicker);
        autoHandler.post(autoTicker);
        applyWindowBrightnessValue(Math.round(autoCurrent));
        return true;
    }

    private void stopAutoBrightness() {
        if (!autoRunning && autoListener == null) return;
        autoRunning = false;
        autoHandler.removeCallbacks(autoTicker);
        try {
            if (autoSensorManager != null && autoListener != null) {
                autoSensorManager.unregisterListener(autoListener);
            }
        } catch (Exception ignored) {
        }
        autoListener = null;
        autoSensorManager = null;
        autoTarget = -1f;
        autoCurrent = -1f;
        autoSmoothedLux = -1f;
        autoLastTickMs = 0L;
        lastAutoApplied = -1;
    }

    private void autoTick() {
        if (!autoRunning) return;
        if (aodActive || sleepApplied) {
            autoLastTickMs = System.currentTimeMillis();
            return;
        }
        if (autoCurrent < 0f) autoCurrent = systemBrightness();
        if (autoTarget < 0f) autoTarget = autoCurrent;
        long now = System.currentTimeMillis();
        if (autoLastTickMs == 0L) autoLastTickMs = now;
        float dt = Math.max(0.01f, Math.min(0.5f, (now - autoLastTickMs) / 1000f));
        autoLastTickMs = now;
        float diff = autoTarget - autoCurrent;
        if (Math.abs(diff) < 0.35f) {
            autoCurrent = autoTarget;
        } else {
            // Faster attack when ambient light increases, gentler release when it drops.
            float tau = diff > 0f ? 0.35f : 0.85f;
            float alpha = 1f - (float) Math.exp(-dt / tau);
            autoCurrent += diff * alpha;
        }
        int level = Math.max(0, Math.min(255, Math.round(autoCurrent)));
        if (level != lastAutoApplied) {
            lastAutoApplied = level;
            applyWindowBrightnessValue(level);
        }
    }

    private void applyEffectiveBrightness(JSONObject o) {
        if (aodActive) {
            applyWindowBrightnessValue(AOD_BRIGHTNESS);
            return;
        }
        if (sleepApplied) {
            applyWindowBrightnessValue(SLEEP_BRIGHTNESS);
            return;
        }
        if (autoRunning) {
            int level = autoCurrent >= 0f ? Math.round(autoCurrent) : o.optInt("brightness", systemBrightness());
            applyWindowBrightnessValue(level);
            return;
        }
        if (canWriteSystem()) {
            clearWindowBrightnessOverride();
            return;
        }
        int level = o.optInt("brightness", systemBrightness());
        applyWindowBrightnessValue(level);
    }

    private void updateSleepState(JSONObject o) {
        boolean active = inSleepWindow(o);
        if (active && !sleepApplied) {
            sleepApplied = true;
            if (canWriteSystem()) writeSystemTimeout(15000L);
        } else if (!active && sleepApplied) {
            sleepApplied = false;
            if (canWriteSystem() && !o.optBoolean("keepAwake", false)) {
                writeSystemTimeout(o.optLong("timeoutMs", 60000L));
            }
        }
        sleepActive = active;
        applyKeepAwake();
        applyEffectiveBrightness(o);
    }

    private void startSleepTicker() {
        if (tickerStarted) return;
        tickerStarted = true;
        settingsHandler.postDelayed(sleepTicker, SLEEP_CHECK_INTERVAL_MS);
    }

    public void noteInteraction() {
        lastInteractionAt = System.currentTimeMillis();
    }

    public void applyInitial(MainActivity activity) {
        JSONObject o = loadDisplaySettings();
        if (o.optBoolean("autoBrightness", false) && hasLightSensor()) {
            if (!startAutoBrightness(o) && canWriteSystem()) {
                try {
                    Settings.System.putInt(context.getContentResolver(),
                            Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                } catch (Exception ignored) {
                }
            }
        } else {
            stopAutoBrightness();
        }
        updateSleepState(o);
        startSleepTicker();
    }

    public JSONObject settingsGet() throws Exception {
        JSONObject o = loadDisplaySettings();
        boolean hasLight = hasLightSensor();
        boolean canWrite = canWriteSystem();
        boolean autoOn = o.optBoolean("autoBrightness", false) && hasLight;
        int level;
        if (autoOn) {
            level = autoRunning && autoCurrent >= 0f ? Math.round(autoCurrent)
                    : (canWrite ? systemBrightness() : o.optInt("brightness", systemBrightness()));
        } else {
            level = canWrite ? systemBrightness() : o.optInt("brightness", systemBrightness());
        }
        JSONObject result = new JSONObject();
        JSONObject b = new JSONObject();
        b.put("level", level);
        b.put("mode", autoOn ? "auto" : "manual");
        b.put("hasLightSensor", hasLight);
        b.put("autoSupported", hasLight);
        b.put("canWriteSystem", canWrite);
        result.put("brightness", b);
        result.put("timeoutMs", o.optLong("timeoutMs", 60000L));
        result.put("keepAwake", o.optBoolean("keepAwake", false));
        result.put("sleepMode", o.optBoolean("sleepMode", false));
        result.put("sleepStart", o.optString("sleepStart", "22:00"));
        result.put("sleepEnd", o.optString("sleepEnd", "07:00"));
        result.put("sleepActive", sleepActive || inSleepWindow(o));
        result.put("aod", o.optBoolean("aod", false));
        result.put("aodActive", aodActive);
        result.put("idleMs", Math.max(0L, System.currentTimeMillis() - lastInteractionAt));
        return ok(result);
    }

    public JSONObject settingsSet(JSONObject args) throws Exception {
        JSONObject o = loadDisplaySettings();
        try {
            if (args.has("brightness")) {
                int level = args.optInt("brightness", -1);
                if (level < 0 || level > 255) return error("PAD-DSP-003", "level must be 0..255", false);
                if (o.optBoolean("autoBrightness", false) || autoRunning) {
                    o.put("autoBrightness", false);
                    stopAutoBrightness();
                    if (canWriteSystem()) {
                        Settings.System.putInt(context.getContentResolver(),
                                Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                    }
                }
                o.put("brightness", level);
                if (canWriteSystem()) {
                    Settings.System.putInt(context.getContentResolver(),
                            Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                    Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, level);
                }
                publishBrightness("user", "system", level, "manual", "user");
            }
            if (args.has("autoBrightness")) {
                boolean on = args.optBoolean("autoBrightness", false);
                if (on && !hasLightSensor()) {
                    return error("PAD-DSP-006", "auto brightness unsupported: no ambient light sensor", false);
                }
                if (on) {
                    o.put("autoBrightness", true);
                    if (canWriteSystem()) {
                        Settings.System.putInt(context.getContentResolver(),
                                Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC);
                    }
                    if (!startAutoBrightness(o)) {
                        o.put("autoBrightness", false);
                        return error("PAD-DSP-006", "auto brightness sensor unavailable", false);
                    }
                    publishBrightness("user", "system", Math.round(autoCurrent), "auto", "user");
                } else {
                    // Keep the current auto level as the new manual level to avoid a brightness jump.
                    int manualLevel = (autoRunning && autoCurrent >= 0f)
                            ? Math.max(0, Math.min(255, Math.round(autoCurrent)))
                            : o.optInt("brightness", systemBrightness());
                    o.put("autoBrightness", false);
                    o.put("brightness", manualLevel);
                    stopAutoBrightness();
                    if (canWriteSystem()) {
                        Settings.System.putInt(context.getContentResolver(),
                                Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                        Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, manualLevel);
                    }
                    publishBrightness("user", "system", manualLevel, "manual", "user");
                }
            }
            if (args.has("timeoutMs")) {
                long t = args.optLong("timeoutMs", 60000L);
                if (t == -1) {
                    o.put("keepAwake", true);
                } else {
                    if (!canWriteSystem()) return error("PAD-DSP-007", "WRITE_SETTINGS permission required", true);
                    if (t < 15000L) t = 15000L;
                    o.put("keepAwake", false);
                    o.put("timeoutMs", t);
                    if (!sleepApplied) writeSystemTimeout(t);
                }
            }
            if (args.has("keepAwake")) {
                boolean keep = args.optBoolean("keepAwake", false);
                o.put("keepAwake", keep);
                if (!keep && args.has("timeoutMs")) {
                    long t = args.optLong("timeoutMs", 60000L);
                    if (t > 0) {
                        o.put("timeoutMs", t);
                        if (!sleepApplied) writeSystemTimeout(t);
                    }
                }
            }
            if (args.has("sleepMode")) o.put("sleepMode", args.optBoolean("sleepMode", false));
            if (args.has("sleepStart")) {
                String v = normalizeTime(args.optString("sleepStart", ""), null);
                if (v == null) return error("PAD-DSP-003", "sleepStart must be HH:mm", false);
                o.put("sleepStart", v);
            }
            if (args.has("sleepEnd")) {
                String v = normalizeTime(args.optString("sleepEnd", ""), null);
                if (v == null) return error("PAD-DSP-003", "sleepEnd must be HH:mm", false);
                o.put("sleepEnd", v);
            }
            if (args.has("aod")) {
                boolean on = args.optBoolean("aod", false);
                o.put("aod", on);
                if (!on) aodActive = false;
            }
            if (args.has("aodActive")) {
                boolean active = args.optBoolean("aodActive", false);
                if (active && !o.optBoolean("aod", false)) {
                    return error("PAD-DSP-003", "aod is disabled", false);
                }
                aodActive = active;
            }
            saveDisplaySettings(o);
        } catch (SecurityException e) {
            return error("PAD-DSP-007", "WRITE_SETTINGS permission required", true);
        } catch (Exception e) {
            return error("PAD-DSP-005", "display settings failed: " + e.getMessage(), false);
        }
        if (args.has("sleepMode") || args.has("sleepStart") || args.has("sleepEnd")) {
            updateSleepState(o);
        } else {
            applyKeepAwake();
            applyEffectiveBrightness(o);
        }
        return settingsGet();
    }

    public JSONObject idleInfo() throws Exception {
        JSONObject o = loadDisplaySettings();
        JSONObject result = new JSONObject();
        result.put("idleMs", Math.max(0L, System.currentTimeMillis() - lastInteractionAt));
        result.put("timeoutMs", o.optLong("timeoutMs", 60000L));
        result.put("keepAwake", o.optBoolean("keepAwake", false));
        result.put("aod", o.optBoolean("aod", false));
        result.put("aodActive", aodActive);
        result.put("sleepMode", o.optBoolean("sleepMode", false));
        result.put("sleepActive", sleepActive);
        return ok(result);
    }

    public JSONObject openWriteSettings() throws Exception {
        final Intent intent = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS);
        intent.setData(android.net.Uri.parse("package:" + context.getPackageName()));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        mainHandler.post(() -> {
            try {
                MainActivity a = activityRef.get();
                if (a != null) a.startActivity(intent);
                else context.startActivity(intent);
            } catch (Exception e) {
                LogService.w("DisplayService", "open write settings failed: " + e.getMessage());
            }
        });
        JSONObject r = new JSONObject();
        r.put("opened", true);
        return ok(r);
    }

    public JSONObject captureStart(String moduleId, JSONObject args) throws Exception {
        synchronized (this) {
            if (capture != null && capture.running) {
                if (moduleId.equals(capture.moduleId)) {
                    JSONObject r = new JSONObject();
                    r.put("sessionId", "capture-" + capture.streamId);
                    r.put("streamId", capture.streamId);
                    r.put("status", "active");
                    return ok(r);
                }
                return error("PAD-DSP-002", "display capture is busy", true);
            }
            final MainActivity activity = activityRef.get();
            if (activity == null) return error("PAD-DSP-002", "no foreground activity for screen capture", true);
            JSONObject stream = streams.create(moduleId, "screen", "jpeg");
            pendingModuleId = moduleId;
            pendingStreamId = stream.getString("streamId");
            captureLatch = new CountDownLatch(1);
            captureResult = null;
            mainHandler.post(() -> {
                try {
                    MediaProjectionManager mpm = (MediaProjectionManager) context.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                    activity.startActivityForResult(mpm.createScreenCaptureIntent(), REQ_SCREEN_CAPTURE);
                } catch (Exception e) {
                    captureResult = error("PAD-DSP-002", "cannot request screen capture: " + e.getMessage(), true);
                    if (captureLatch != null) captureLatch.countDown();
                }
            });
        }
        boolean got;
        try {
            got = captureLatch.await(25, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            got = false;
        }
        JSONObject result;
        synchronized (this) {
            result = captureResult;
            captureLatch = null;
            if (result == null) {
                result = error("PAD-CAP-004", "screen capture consent timeout", true);
                streams.close(pendingStreamId);
            }
        }
        if (!got && result == null) return error("PAD-CAP-004", "screen capture consent timeout", true);
        return result;
    }

    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_SCREEN_CAPTURE) return;
        synchronized (this) {
            if (pendingModuleId == null || pendingStreamId == null) return;
            String moduleId = pendingModuleId;
            String streamId = pendingStreamId;
            pendingModuleId = null;
            pendingStreamId = null;
            if (resultCode != Activity.RESULT_OK || data == null) {
                streams.close(streamId);
                captureResult = error("PAD-DSP-001", "screen capture consent denied", false);
                if (captureLatch != null) captureLatch.countDown();
                AuditService.record(context, moduleId, "display.capture.denied", null);
                return;
            }
            try {
                MediaProjectionManager mpm = (MediaProjectionManager) context.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                final MediaProjection projection = mpm.getMediaProjection(resultCode, data);
                if (projection == null) {
                    streams.close(streamId);
                    captureResult = error("PAD-DSP-002", "MediaProjection unavailable", true);
                    if (captureLatch != null) captureLatch.countDown();
                    return;
                }
                final CaptureSession cs = new CaptureSession();
                cs.moduleId = moduleId;
                cs.streamId = streamId;
                cs.projection = projection;
                cs.running = true;
                int width = 640, height = 360;
                try {
                    android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
                    width = Math.min(640, Math.max(160, dm.widthPixels / 2));
                    height = Math.min(360, Math.max(120, dm.heightPixels / 2));
                } catch (Exception ignored) {
                }
                final int capW = width;
                final int capH = height;
                cs.reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
                cs.thread = new HandlerThread("PadDeskCapture");
                cs.thread.start();
                cs.handler = new Handler(cs.thread.getLooper());
                cs.display = projection.createVirtualDisplay("PadDeskCapture", capW, capH,
                        context.getResources().getDisplayMetrics().densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        cs.reader.getSurface(), null, cs.handler);
                cs.reader.setOnImageAvailableListener(reader -> {
                    Image image = null;
                    try {
                        image = reader.acquireLatestImage();
                        if (image == null) return;
                        long now = System.currentTimeMillis();
                        if (now - cs.lastFrameMs < 400) return;
                        cs.lastFrameMs = now;
                        Image.Plane plane = image.getPlanes()[0];
                        ByteBuffer buffer = plane.getBuffer();
                        int pixelStride = plane.getPixelStride();
                        int rowStride = plane.getRowStride();
                        int rowPadding = rowStride - pixelStride * capW;
                        Bitmap bmp = Bitmap.createBitmap(capW + rowPadding / pixelStride, capH, Bitmap.Config.ARGB_8888);
                        bmp.copyPixelsFromBuffer(buffer);
                        Bitmap cropped = Bitmap.createBitmap(bmp, 0, 0, capW, capH);
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        cropped.compress(Bitmap.CompressFormat.JPEG, 60, out);
                        streams.push(cs.streamId, out.toByteArray());
                        if (bmp != cropped) bmp.recycle();
                        cropped.recycle();
                    } catch (Exception e) {
                        LogService.w("DisplayService", "capture frame failed: " + e.getMessage());
                    } finally {
                        if (image != null) image.close();
                    }
                }, cs.handler);
                projection.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        stopCaptureInternal(cs);
                    }
                }, cs.handler);
                capture = cs;
                NotifyHelper.show(context, NOTIFY_CAPTURE, "PadDesk 屏幕捕获", "正在捕获屏幕（模块 " + moduleId + "）");
                JSONObject r = new JSONObject();
                r.put("sessionId", "capture-" + streamId);
                r.put("streamId", streamId);
                r.put("status", "active");
                captureResult = ok(r);
                AuditService.record(context, moduleId, "display.capture.start", new JSONObject().put("streamId", streamId));
            } catch (Exception e) {
                streams.close(streamId);
                captureResult = error("PAD-DSP-002", "screen capture failed: " + e.getMessage(), true);
            }
            if (captureLatch != null) captureLatch.countDown();
        }
    }

    public JSONObject captureStop(String moduleId, JSONObject args) throws Exception {
        synchronized (this) {
            if (capture == null || !moduleId.equals(capture.moduleId)) {
                return error("PAD-DSP-002", "no active capture session for module", false);
            }
            CaptureSession cs = capture;
            stopCaptureInternal(cs);
            JSONObject r = new JSONObject();
            r.put("stopped", true);
            return ok(r);
        }
    }

    private void stopCaptureInternal(CaptureSession cs) {
        if (cs == null) return;
        synchronized (this) {
            if (cs.stopping) return;
            cs.stopping = true;
            cs.running = false;
        }
        try {
            if (cs.display != null) cs.display.release();
        } catch (Exception ignored) {
        }
        try {
            if (cs.reader != null) cs.reader.close();
        } catch (Exception ignored) {
        }
        try {
            if (cs.projection != null) cs.projection.stop();
        } catch (Exception ignored) {
        }
        try {
            if (cs.thread != null) cs.thread.quitSafely();
        } catch (Exception ignored) {
        }
        streams.close(cs.streamId);
        NotifyHelper.cancel(context, NOTIFY_CAPTURE);
        synchronized (this) {
            if (capture == cs) capture = null;
        }
        AuditService.record(context, cs.moduleId, "display.capture.stop", null);
    }

    public void closeModule(String moduleId) {
        CaptureSession cs;
        synchronized (this) {
            cs = capture != null && moduleId.equals(capture.moduleId) ? capture : null;
        }
        if (cs != null) stopCaptureInternal(cs);
        windowLevels.remove(moduleId);
    }

    public void closeAll() {
        CaptureSession cs;
        synchronized (this) {
            cs = capture;
        }
        if (cs != null) stopCaptureInternal(cs);
        windowLevels.clear();
        tickerStarted = false;
        settingsHandler.removeCallbacks(sleepTicker);
        stopAutoBrightness();
    }
}
