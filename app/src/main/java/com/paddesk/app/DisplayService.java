package com.paddesk.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.Sensor;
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
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** DisplayService: window/system brightness + auto-brightness detection, and screen capture. */
public final class DisplayService {
    public static final int REQ_SCREEN_CAPTURE = 2002;
    private static final int NOTIFY_CAPTURE = 3001;

    private static WeakReference<MainActivity> activityRef = new WeakReference<>(null);

    private final Context context;
    private final EventBus events;
    private final StreamService streams;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Map<String, Integer> windowLevels = new HashMap<>();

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
    }
}
