package com.paddesk.app;

import android.Manifest;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.res.AssetManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotterResult;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Foreground service running offline keyword spotting (sherpa-onnx KWS) on a local
 * microphone capture. On a wake word hit it releases the microphone, publishes
 * core.voice.wakeword.detected, and waits for voice.wakeword.resume (or auto-resumes).
 */
public final class WakeWordService extends Service {
    public static final String ACTION_START = "com.paddesk.app.action.WAKE_START";
    public static final String ACTION_STOP = "com.paddesk.app.action.WAKE_STOP";
    private static final int NOTIFY_ID = 3005;
    private static final int SAMPLE_RATE = 16000;
    private static final int FRAME_SAMPLES = 1600; // 0.1 s
    private static final long AUTO_RESUME_MS = 30000L;
    private static final long RETRY_RESUME_MS = 2000L;
    private static final String[] MODEL_ASSETS = {
            "encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt", "keywords.txt"
    };

    public interface MicBusyChecker {
        boolean isMicBusy();
    }

    private static volatile WakeWordService instance;
    private static volatile EventBus eventBus;
    private static volatile MicBusyChecker micBusyChecker;
    private static volatile CountDownLatch startLatch;
    private static volatile JSONObject startOutcome;
    private static final Object START_LOCK = new Object();

    private final Object audioLock = new Object();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean running;
    private volatile boolean triggered;
    private volatile boolean pausedByExternal;
    private volatile float threshold = 0.25f;
    private volatile String activeKeyword = "小爱同学";
    private AudioRecord record;
    private Thread audioThread;
    private KeywordSpotter spotter;
    private OnlineStream stream;
    private PowerManager.WakeLock wakeLock;
    private final Runnable autoResumeTask = new Runnable() {
        @Override
        public void run() {
            if (running && triggered) {
                triggered = false;
                startAudioCapture();
            }
        }
    };

    public static void setEventBus(EventBus bus) {
        eventBus = bus;
    }

    public static void setMicBusyChecker(MicBusyChecker checker) {
        micBusyChecker = checker;
    }

    private static JSONObject ok(JSONObject result) {
        try {
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("result", result);
            return res;
        } catch (Exception e) {
            return new JSONObject();
        }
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

    private static boolean hasAndroidPermission(Context ctx) {
        if (Build.VERSION.SDK_INT < 23) return true;
        return ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private static float thresholdFromArgs(JSONObject args) {
        float t = args == null ? 0.25f : (float) args.optDouble("threshold", 0.25);
        if (t < 0.05f) t = 0.05f;
        if (t > 0.95f) t = 0.95f;
        return t;
    }

    private static JSONObject statusJson() {
        try {
            WakeWordService s = instance;
            JSONObject res = new JSONObject();
            res.put("running", s != null && s.running);
            res.put("listening", s != null && s.running && !s.triggered && !s.pausedByExternal && s.audioThread != null);
            res.put("triggered", s != null && s.triggered);
            res.put("paused", s != null && s.pausedByExternal);
            res.put("keyword", s != null ? s.activeKeyword : "小爱同学");
            res.put("threshold", s != null ? s.threshold : 0.25f);
            res.put("sampleRate", SAMPLE_RATE);
            return res;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public static JSONObject status() {
        return ok(statusJson());
    }

    public static JSONObject start(Context ctx, JSONObject args) throws Exception {
        if (!hasAndroidPermission(ctx)) {
            return error("PAD-MED-001", "RECORD_AUDIO permission not granted", false);
        }
        synchronized (START_LOCK) {
            WakeWordService s = instance;
            if (s != null && s.running) {
                s.threshold = thresholdFromArgs(args);
                if (s.triggered || s.pausedByExternal || s.audioThread == null) {
                    s.triggered = false;
                    s.pausedByExternal = false;
                    s.startAudioCapture();
                }
                return ok(statusJson());
            }
            CountDownLatch latch = new CountDownLatch(1);
            startLatch = latch;
            startOutcome = null;
            Intent intent = new Intent(ctx, WakeWordService.class);
            intent.setAction(ACTION_START);
            intent.putExtra("threshold", thresholdFromArgs(args));
            ctx.startService(intent);
            boolean done = latch.await(10, TimeUnit.SECONDS);
            JSONObject out = startOutcome;
            if (!done) return error("PAD-MED-007", "wakeword start timeout", true);
            return out != null ? out : error("PAD-MED-007", "wakeword start failed", false);
        }
    }

    public static JSONObject stop(Context ctx) {
        WakeWordService s = instance;
        if (s != null) s.stopAll();
        try {
            ctx.stopService(new Intent(ctx, WakeWordService.class));
        } catch (Exception ignored) {
        }
        return ok(statusJson());
    }

    public static JSONObject resume() {
        WakeWordService s = instance;
        if (s == null || !s.running) return ok(statusJson());
        s.mainHandler.removeCallbacks(s.autoResumeTask);
        s.triggered = false;
        s.pausedByExternal = false;
        s.startAudioCapture();
        return ok(statusJson());
    }

    public static void pauseForMic() {
        WakeWordService s = instance;
        if (s == null || !s.running) return;
        boolean wasListening = s.audioThread != null && !s.triggered;
        if (wasListening) {
            s.pausedByExternal = true;
            s.stopAudioCaptureSync();
        }
    }

    public static void resumeAfterMic() {
        WakeWordService s = instance;
        if (s == null || !s.running) return;
        if (s.pausedByExternal) {
            s.pausedByExternal = false;
            s.startAudioCapture();
        }
    }

    private static void signalStart(JSONObject outcome) {
        startOutcome = outcome;
        CountDownLatch latch = startLatch;
        startLatch = null;
        if (latch != null) latch.countDown();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopAll();
            return START_NOT_STICKY;
        }
        float th = intent != null ? intent.getFloatExtra("threshold", 0.25f) : 0.25f;
        threshold = th;
        running = true;
        startForegroundCompat("正在准备语音唤醒…");
        new Thread(() -> {
            try {
                ensureModelFiles();
                initSpotter();
                acquireWakeLock();
                AuditService.record(this, "framework", "voice.wakeword.start",
                        new JSONObject().put("keyword", activeKeyword).put("threshold", threshold));
                updateNotification("语音唤醒已开启（" + activeKeyword + "）");
                startAudioCapture();
                signalStart(ok(statusJson()));
            } catch (Throwable t) {
                LogService.e("WakeWord", "init failed: " + t);
                stopAll();
                signalStart(error("PAD-MED-007", "wakeword init failed: " + t.getMessage(), false));
            }
        }, "PadDeskWakeWordInit").start();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopAudioCaptureSync();
        releaseSpotter();
        releaseWakeLock();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    private void startForegroundCompat(String text) {
        try {
            android.app.Notification n = NotifyHelper.build(this, NOTIFY_ID, "PadDesk 语音唤醒", text);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFY_ID, n);
            }
        } catch (Exception e) {
            LogService.w("WakeWord", "startForeground failed: " + e.getMessage());
        }
    }

    private void updateNotification(String text) {
        try {
            NotifyHelper.show(this, NOTIFY_ID, "PadDesk 语音唤醒", text);
        } catch (Exception ignored) {
        }
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PadDesk:WakeWord");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Exception e) {
            LogService.w("WakeWord", "wakelock failed: " + e.getMessage());
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
    }

    private File ensureModelFiles() throws Exception {
        File dir = new File(getFilesDir(), "wakeword");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("cannot create model dir");
        AssetManager assets = getAssets();
        for (String name : MODEL_ASSETS) {
            File out = new File(dir, name);
            if (!"keywords.txt".equals(name) && out.exists() && out.length() > 0) continue;
            try (InputStream in = assets.open("wakeword/" + name);
                 OutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
        }
        return dir;
    }

    private void initSpotter() throws Exception {
        File dir = new File(getFilesDir(), "wakeword");
        String enc = new File(dir, "encoder.int8.onnx").getAbsolutePath();
        String dec = new File(dir, "decoder.onnx").getAbsolutePath();
        String joi = new File(dir, "joiner.int8.onnx").getAbsolutePath();
        String tokens = new File(dir, "tokens.txt").getAbsolutePath();
        String keywords = new File(dir, "keywords.txt").getAbsolutePath();
        OnlineTransducerModelConfig transducer = new OnlineTransducerModelConfig();
        transducer.setEncoder(enc);
        transducer.setDecoder(dec);
        transducer.setJoiner(joi);
        OnlineModelConfig modelConfig = new OnlineModelConfig();
        modelConfig.setTransducer(transducer);
        modelConfig.setTokens(tokens);
        modelConfig.setNumThreads(1);
        modelConfig.setDebug(false);
        modelConfig.setProvider("cpu");
        modelConfig.setModelType("zipformer2");
        FeatureConfig feat = new FeatureConfig();
        feat.setSampleRate(SAMPLE_RATE);
        feat.setFeatureDim(80);
        KeywordSpotterConfig config = new KeywordSpotterConfig();
        config.setFeatConfig(feat);
        config.setModelConfig(modelConfig);
        config.setMaxActivePaths(4);
        config.setKeywordsFile(keywords);
        config.setKeywordsScore(1.5f);
        config.setKeywordsThreshold(threshold);
        config.setNumTrailingBlanks(2);
        spotter = new KeywordSpotter((AssetManager) null, config);
    }

    private void releaseSpotter() {
        OnlineStream st = stream;
        stream = null;
        if (st != null) {
            try { st.release(); } catch (Exception ignored) {}
        }
        KeywordSpotter sp = spotter;
        spotter = null;
        if (sp != null) {
            try { sp.release(); } catch (Exception ignored) {}
        }
    }

    private synchronized void startAudioCapture() {
        if (!running || triggered || pausedByExternal) return;
        if (audioThread != null && audioThread.isAlive()) return;
        if (spotter == null) return;
        if (micBusyChecker != null && micBusyChecker.isMicBusy()) {
            scheduleAutoResume(RETRY_RESUME_MS);
            return;
        }
        AudioRecord rec = null;
        try {
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) throw new Exception("microphone unavailable");
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf * 2, FRAME_SAMPLES * 2 * 4));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new Exception("microphone not initialized");
            }
            OnlineStream st = spotter.createStream("");
            if (st == null || st.getPtr() == 0) throw new Exception("createStream failed");
            stream = st;
            synchronized (audioLock) {
                record = rec;
                audioThread = new Thread(this::audioLoop, "PadDeskWakeWord");
                audioThread.start();
            }
            updateNotification("语音唤醒已开启（" + activeKeyword + "）");
        } catch (Throwable t) {
            LogService.e("WakeWord", "startAudioCapture failed: " + t);
            if (rec != null) {
                try { rec.release(); } catch (Exception ignored) {}
            }
            scheduleAutoResume(RETRY_RESUME_MS);
        }
    }

    private void audioLoop() {
        final AudioRecord rec = record;
        String detected = null;
        try {
            rec.startRecording();
            short[] shortBuf = new short[FRAME_SAMPLES];
            while (running && !triggered && !pausedByExternal) {
                int n = rec.read(shortBuf, 0, shortBuf.length);
                if (n <= 0) {
                    if (n < 0) break;
                    continue;
                }
                float[] floatBuf = new float[n];
                for (int i = 0; i < n; i++) floatBuf[i] = shortBuf[i] / 32768.0f;
                OnlineStream st = stream;
                KeywordSpotter sp = spotter;
                if (st == null || sp == null) break;
                st.acceptWaveform(floatBuf, SAMPLE_RATE);
                while (sp.isReady(st)) {
                    sp.decode(st);
                    KeywordSpotterResult r = sp.getResult(st);
                    String kw = r == null ? "" : r.getKeyword();
                    if (kw != null && !kw.trim().isEmpty()) {
                        detected = kw.trim();
                        triggered = true;
                        break;
                    }
                }
                if (detected != null) break;
            }
        } catch (Throwable t) {
            if (running) LogService.w("WakeWord", "audio loop error: " + t.getMessage());
        } finally {
            try { rec.stop(); } catch (Exception ignored) {}
            try { rec.release(); } catch (Exception ignored) {}
            OnlineStream st = stream;
            stream = null;
            if (st != null) {
                try { st.release(); } catch (Exception ignored) {}
            }
            synchronized (audioLock) {
                if (record == rec) record = null;
                if (audioThread == Thread.currentThread()) audioThread = null;
            }
        }
        if (detected != null && running) onDetected(detected);
    }

    private void onDetected(String keyword) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("keyword", keyword);
            payload.put("ts", System.currentTimeMillis());
            if (eventBus != null) eventBus.publish("core", "core.voice.wakeword.detected", payload);
            AuditService.record(this, "framework", "voice.wakeword.detected", payload);
        } catch (Exception e) {
            LogService.w("WakeWord", "publish failed: " + e.getMessage());
        }
        updateNotification("已唤醒：" + keyword + "（等待指令）");
        scheduleAutoResume(AUTO_RESUME_MS);
    }

    private void scheduleAutoResume(long delayMs) {
        mainHandler.removeCallbacks(autoResumeTask);
        mainHandler.postDelayed(autoResumeTask, delayMs);
    }

    private void stopAudioCaptureSync() {
        AudioRecord rec;
        Thread t;
        synchronized (audioLock) {
            rec = record;
            t = audioThread;
        }
        if (rec != null) {
            try { rec.stop(); } catch (Exception ignored) {}
        }
        if (t != null && t != Thread.currentThread()) {
            try { t.join(1500); } catch (Exception ignored) {}
        }
    }

    private void stopAll() {
        running = false;
        triggered = false;
        pausedByExternal = false;
        mainHandler.removeCallbacks(autoResumeTask);
        stopAudioCaptureSync();
        releaseSpotter();
        releaseWakeLock();
        try {
            AuditService.record(this, "framework", "voice.wakeword.stop", null);
        } catch (Exception ignored) {
        }
        NotifyHelper.cancel(this, NOTIFY_ID);
        try { stopForeground(true); } catch (Exception ignored) {}
        try { stopSelf(); } catch (Exception ignored) {}
        signalStart(ok(statusJson()));
    }
}
