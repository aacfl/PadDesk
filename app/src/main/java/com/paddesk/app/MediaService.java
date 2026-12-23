package com.paddesk.app;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** MediaService: microphone/camera/playback/record/encode sessions with single-owner arbitration. */
public final class MediaService {
    private static final int NOTIFY_MIC = 3002;
    private static final int NOTIFY_CAMERA = 3003;
    private static final int NOTIFY_RECORD = 3004;

    private static final class Session {
        String id;
        String moduleId;
        String kind;
        String streamId;
        AudioRecord audioRecord;
        Thread micThread;
        volatile boolean running;
        Camera camera;
        SurfaceTexture previewTexture;
        int cameraWidth;
        int cameraHeight;
        MediaPlayer player;
        volatile boolean paused;
        volatile boolean completed;
        File tempFile;
        MediaRecorder recorder;
        String path;
        long startedAt;
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        long lastCameraFrame;
    }

    private final Context context;
    private final EventBus events;
    private final StreamService streams;
    private final Map<String, Session> sessions = new HashMap<>();
    private int seq = 0;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private volatile boolean ttsFailed = false;
    private final Object ttsLock = new Object();

    public MediaService(Context context, EventBus events, StreamService streams) {
        this.context = context.getApplicationContext();
        this.events = events;
        this.streams = streams;
    }

    private boolean hasAndroidPermission(String permission) {
        if (Build.VERSION.SDK_INT < 23) return true;
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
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

    private synchronized Session findActive(String kind) {
        for (Session s : sessions.values()) if (kind.equals(s.kind) && s.running) return s;
        return null;
    }

    private synchronized Session findSession(String moduleId, String sessionId) {
        Session s = sessions.get(sessionId);
        if (s == null || !moduleId.equals(s.moduleId)) return null;
        return s;
    }

    private JSONObject busy(String kind, Session holder) throws Exception {
        JSONObject res = error("PAD-MED-002", kind + " resource busy", true);
        if (holder != null) {
            JSONObject details = new JSONObject();
            details.put("resource", kind);
            details.put("holder", holder.moduleId);
            res.getJSONObject("error").put("details", details);
        }
        return res;
    }

    public JSONObject microphoneStart(String moduleId, JSONObject args) throws Exception {
        if (!hasAndroidPermission(Manifest.permission.RECORD_AUDIO)) {
            return error("PAD-MED-001", "RECORD_AUDIO permission not granted", false);
        }
        Session holder = findActive("microphone");
        if (holder != null) return busy("microphone", holder);
        int sampleRate = args.optInt("sampleRate", 16000);
        if (sampleRate != 8000 && sampleRate != 16000 && sampleRate != 44100 && sampleRate != 48000) {
            return error("PAD-MED-003", "unsupported sampleRate: " + sampleRate, false);
        }
        int channels = args.optInt("channels", 1);
        if (channels != 1 && channels != 2) return error("PAD-MED-003", "unsupported channels", false);
        int frameMs = Math.max(10, Math.min(100, args.optInt("frameMs", 20)));
        int channelConfig = channels == 1 ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
        int minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) return error("PAD-MED-005", "microphone unavailable", false);
        WakeWordService.pauseForMic();
        AudioRecord record;
        try {
            record = new AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, channelConfig,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf, sampleRate * channels * 2 / 10));
        } catch (Exception e) {
            WakeWordService.resumeAfterMic();
            return error("PAD-MED-005", "microphone open failed: " + e.getMessage(), false);
        }
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            try { record.release(); } catch (Exception ignored) {}
            WakeWordService.resumeAfterMic();
            return error("PAD-MED-005", "microphone not initialized", false);
        }
        final Session s = new Session();
        s.id = "media-" + (++seq);
        s.moduleId = moduleId;
        s.kind = "microphone";
        JSONObject stream = streams.create(moduleId, "audio", "pcm16");
        s.streamId = stream.getString("streamId");
        s.audioRecord = record;
        s.running = true;
        final int frameBytes = Math.max(320, sampleRate * frameMs / 1000 * channels * 2);
        s.micThread = new Thread(() -> {
            byte[] buf = new byte[frameBytes];
            try {
                record.startRecording();
                while (s.running) {
                    int n = record.read(buf, 0, buf.length);
                    if (n > 0) {
                        byte[] chunk = new byte[n];
                        System.arraycopy(buf, 0, chunk, 0, n);
                        streams.push(s.streamId, chunk);
                    } else if (n < 0) {
                        break;
                    }
                }
            } catch (Exception e) {
                LogService.w("MediaService", "mic read failed: " + e.getMessage());
            } finally {
                try { record.stop(); } catch (Exception ignored) {}
                try { record.release(); } catch (Exception ignored) {}
            }
        }, "PadDeskMic");
        s.micThread.start();
        sessions.put(s.id, s);
        NotifyHelper.show(context, NOTIFY_MIC, "PadDesk 麦克风", "模块 " + moduleId + " 正在使用麦克风");
        AuditService.record(context, moduleId, "media.microphone.start", new JSONObject().put("sessionId", s.id));
        JSONObject result = new JSONObject();
        result.put("sessionId", s.id);
        result.put("streamId", s.streamId);
        result.put("sampleRate", sampleRate);
        result.put("channels", channels);
        result.put("encoding", "pcm16");
        result.put("frameMs", frameMs);
        return ok(result);
    }

    public synchronized boolean hasActiveMicrophone() {
        return findActive("microphone") != null;
    }

    public JSONObject microphoneStop(String moduleId, JSONObject args) throws Exception {
        String sessionId = args.optString("sessionId", "");
        Session s = findSession(moduleId, sessionId);
        if (s == null || !"microphone".equals(s.kind)) return error("PAD-MED-005", "microphone session not found", false);
        stopSession(s);
        return ok(new JSONObject().put("stopped", true));
    }

    private int findCameraId(String facing) {
        int want = "back".equals(facing) ? Camera.CameraInfo.CAMERA_FACING_BACK : Camera.CameraInfo.CAMERA_FACING_FRONT;
        int count = Camera.getNumberOfCameras();
        for (int i = 0; i < count; i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            if (info.facing == want) return i;
        }
        return -1;
    }

    public JSONObject cameraOpen(String moduleId, JSONObject args) throws Exception {
        if (!hasAndroidPermission(Manifest.permission.CAMERA)) {
            return error("PAD-MED-001", "CAMERA permission not granted", false);
        }
        Session holder = findActive("camera");
        if (holder != null) return busy("camera", holder);
        String facing = args.optString("facing", "front");
        int cameraId = findCameraId(facing);
        if (cameraId < 0) return error("PAD-MED-004", "camera unavailable: " + facing, false);
        Camera camera;
        try {
            camera = Camera.open(cameraId);
        } catch (Exception e) {
            return error("PAD-MED-007", "camera open failed: " + e.getMessage(), true);
        }
        if (camera == null) return error("PAD-MED-004", "camera unavailable", false);
        final Session s = new Session();
        s.id = "media-" + (++seq);
        s.moduleId = moduleId;
        s.kind = "camera";
        JSONObject stream = streams.create(moduleId, "video", "jpeg");
        s.streamId = stream.getString("streamId");
        s.camera = camera;
        int reqW = args.optInt("width", 320);
        int reqH = args.optInt("height", 240);
        try {
            Camera.Parameters params = camera.getParameters();
            Camera.Size best = null;
            long bestDiff = Long.MAX_VALUE;
            for (Camera.Size size : params.getSupportedPreviewSizes()) {
                long diff = Math.abs(size.width - reqW) + Math.abs(size.height - reqH);
                if (diff < bestDiff) {
                    bestDiff = diff;
                    best = size;
                }
            }
            if (best != null) {
                params.setPreviewSize(best.width, best.height);
                s.cameraWidth = best.width;
                s.cameraHeight = best.height;
            } else {
                s.cameraWidth = params.getPreviewSize().width;
                s.cameraHeight = params.getPreviewSize().height;
            }
            params.setPreviewFormat(ImageFormat.NV21);
            camera.setParameters(params);
            s.previewTexture = new SurfaceTexture(0);
            camera.setPreviewTexture(s.previewTexture);
            camera.setPreviewCallback(new Camera.PreviewCallback() {
                @Override
                public void onPreviewFrame(byte[] data, Camera cam) {
                    if (!s.running || data == null) return;
                    long now = System.currentTimeMillis();
                    if (now - s.lastCameraFrame < 400) return;
                    s.lastCameraFrame = now;
                    try {
                        YuvImage yuv = new YuvImage(data, ImageFormat.NV21, s.cameraWidth, s.cameraHeight, null);
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        yuv.compressToJpeg(new Rect(0, 0, s.cameraWidth, s.cameraHeight), 60, out);
                        streams.push(s.streamId, out.toByteArray());
                    } catch (Exception ignored) {
                    }
                }
            });
            camera.startPreview();
        } catch (Exception e) {
            try { camera.release(); } catch (Exception ignored) {}
            streams.close(s.streamId);
            return error("PAD-MED-007", "camera preview failed: " + e.getMessage(), true);
        }
        s.running = true;
        sessions.put(s.id, s);
        NotifyHelper.show(context, NOTIFY_CAMERA, "PadDesk 摄像头", "模块 " + moduleId + " 正在使用摄像头");
        AuditService.record(context, moduleId, "media.camera.open", new JSONObject().put("sessionId", s.id));
        JSONObject result = new JSONObject();
        result.put("sessionId", s.id);
        result.put("streamId", s.streamId);
        result.put("facing", facing);
        result.put("width", s.cameraWidth);
        result.put("height", s.cameraHeight);
        result.put("fps", 2);
        result.put("format", "jpeg");
        return ok(result);
    }

    public JSONObject cameraSnapshot(String moduleId, JSONObject args) throws Exception {
        Session s = findSession(moduleId, args.optString("sessionId", ""));
        if (s == null || !"camera".equals(s.kind)) {
            Session active = null;
            synchronized (this) {
                for (Session x : sessions.values()) {
                    if ("camera".equals(x.kind) && moduleId.equals(x.moduleId) && x.running) { active = x; break; }
                }
            }
            s = active;
        }
        if (s == null) return error("PAD-MED-004", "camera session not open", false);
        final Session session = s;
        final CountDownLatch latch = new CountDownLatch(1);
        final byte[][] jpegHolder = {null};
        try {
            session.camera.takePicture(null, null, new Camera.PictureCallback() {
                @Override
                public void onPictureTaken(byte[] data, Camera camera) {
                    jpegHolder[0] = data;
                    latch.countDown();
                }
            });
        } catch (Exception e) {
            return error("PAD-MED-007", "snapshot failed: " + e.getMessage(), true);
        }
        boolean got = latch.await(5, TimeUnit.SECONDS);
        try {
            if (session.running) session.camera.startPreview();
        } catch (Exception ignored) {
        }
        if (!got || jpegHolder[0] == null) return error("PAD-MED-007", "snapshot timeout", true);
        JSONObject stream = streams.create(moduleId, "image", "jpeg");
        String streamId = stream.getString("streamId");
        streams.push(streamId, jpegHolder[0]);
        streams.close(streamId);
        JSONObject result = new JSONObject();
        result.put("streamId", streamId);
        result.put("format", "jpeg");
        result.put("width", session.cameraWidth);
        result.put("height", session.cameraHeight);
        result.put("byteLength", jpegHolder[0].length);
        return ok(result);
    }

    public JSONObject cameraClose(String moduleId, JSONObject args) throws Exception {
        String sessionId = args.optString("sessionId", "");
        Session s = findSession(moduleId, sessionId);
        if (s == null || !"camera".equals(s.kind)) return error("PAD-MED-004", "camera session not found", false);
        stopSession(s);
        return ok(new JSONObject().put("closed", true));
    }

    public JSONObject playbackStart(String moduleId, JSONObject args) throws Exception {
        String uri = args.optString("uri", "");
        String dataB64 = args.optString("dataBase64", "");
        if (uri.isEmpty() && dataB64.isEmpty()) return error("PAD-MED-003", "uri or dataBase64 is required", false);
        List<Session> previous = new ArrayList<>();
        synchronized (this) {
            for (Session x : sessions.values()) {
                if ("playback".equals(x.kind) && x.running) previous.add(x);
            }
        }
        for (Session x : previous) stopSession(x);
        final Session s = new Session();
        s.id = "media-" + (++seq);
        s.moduleId = moduleId;
        s.kind = "playback";
        try {
            if (!dataB64.isEmpty()) {
                byte[] bytes = Base64.decode(dataB64, Base64.DEFAULT);
                String ext = args.optString("extension", "mp3").replaceAll("[^a-zA-Z0-9]", "");
                if (ext.isEmpty()) ext = "mp3";
                File tmp = new File(context.getCacheDir(), "pdplay-" + s.id + "." + ext);
                FileOutputStream fos = new FileOutputStream(tmp);
                fos.write(bytes);
                fos.close();
                s.tempFile = tmp;
                uri = tmp.getAbsolutePath();
            }
            MediaPlayer mp = new MediaPlayer();
            mp.setDataSource(uri);
            mp.prepare();
            mp.setLooping(args.optBoolean("loop", false));
            float vol = (float) args.optDouble("volume", 1.0);
            if (vol < 0f) vol = 0f;
            if (vol > 1f) vol = 1f;
            mp.setVolume(vol, vol);
            mp.setOnCompletionListener(player -> {
                s.completed = true;
                try {
                    JSONObject payload = new JSONObject();
                    payload.put("sessionId", s.id);
                    events.publishTo(s.moduleId, "core", "core.media.playback.completed", payload);
                } catch (Exception ignored) {
                }
            });
            mp.start();
            s.player = mp;
        } catch (Exception e) {
            if (s.tempFile != null) { try { s.tempFile.delete(); } catch (Exception ignored) {} }
            return error("PAD-MED-007", "playback failed: " + e.getMessage(), true);
        }
        s.running = true;
        synchronized (this) {
            sessions.put(s.id, s);
        }
        AuditService.record(context, moduleId, "media.playback.start", new JSONObject().put("sessionId", s.id));
        JSONObject result = new JSONObject();
        result.put("sessionId", s.id);
        try { result.put("durationMs", s.player.getDuration()); } catch (Exception ignored) {}
        return ok(result);
    }

    public JSONObject playbackStop(String moduleId, JSONObject args) throws Exception {
        Session s = findSession(moduleId, args.optString("sessionId", ""));
        if (s == null || !"playback".equals(s.kind)) return error("PAD-MED-003", "playback session not found", false);
        stopSession(s);
        return ok(new JSONObject().put("stopped", true));
    }

    private JSONObject playbackState(Session s) throws Exception {
        JSONObject result = new JSONObject();
        result.put("sessionId", s.id);
        result.put("paused", s.paused);
        result.put("completed", s.completed);
        boolean playing = false;
        try { playing = s.player != null && s.player.isPlaying(); } catch (Exception ignored) {}
        result.put("playing", playing);
        try { result.put("positionMs", s.player != null ? s.player.getCurrentPosition() : 0); } catch (Exception ignored) {}
        try { result.put("durationMs", s.player != null ? s.player.getDuration() : -1); } catch (Exception ignored) {}
        return result;
    }

    public JSONObject playbackPause(String moduleId, JSONObject args) throws Exception {
        Session s = findSession(moduleId, args.optString("sessionId", ""));
        if (s == null || !"playback".equals(s.kind)) return error("PAD-MED-003", "playback session not found", false);
        try {
            if (s.player != null && s.player.isPlaying()) {
                s.player.pause();
                s.paused = true;
            }
        } catch (Exception e) {
            return error("PAD-MED-007", "pause failed: " + e.getMessage(), true);
        }
        return ok(playbackState(s));
    }

    public JSONObject playbackResume(String moduleId, JSONObject args) throws Exception {
        Session s = findSession(moduleId, args.optString("sessionId", ""));
        if (s == null || !"playback".equals(s.kind)) return error("PAD-MED-003", "playback session not found", false);
        try {
            if (s.player != null && s.paused) {
                s.player.start();
                s.paused = false;
            }
        } catch (Exception e) {
            return error("PAD-MED-007", "resume failed: " + e.getMessage(), true);
        }
        return ok(playbackState(s));
    }

    public JSONObject playbackStatus(String moduleId, JSONObject args) throws Exception {
        Session s = findSession(moduleId, args.optString("sessionId", ""));
        if (s == null || !"playback".equals(s.kind)) return error("PAD-MED-003", "playback session not found", false);
        return ok(playbackState(s));
    }

    private int audioStream(String name) {
        if ("ring".equals(name)) return AudioManager.STREAM_RING;
        if ("alarm".equals(name)) return AudioManager.STREAM_ALARM;
        if ("notification".equals(name)) return AudioManager.STREAM_NOTIFICATION;
        if ("call".equals(name)) return AudioManager.STREAM_VOICE_CALL;
        if ("system".equals(name)) return AudioManager.STREAM_SYSTEM;
        return AudioManager.STREAM_MUSIC;
    }

    private JSONObject volumeState(AudioManager am, int stream, String name) throws Exception {
        int max = Math.max(1, am.getStreamMaxVolume(stream));
        int level = am.getStreamVolume(stream);
        boolean muted;
        try { muted = am.isStreamMute(stream); } catch (Exception e) { muted = level == 0; }
        JSONObject result = new JSONObject();
        result.put("stream", name);
        result.put("level", level);
        result.put("max", max);
        result.put("percent", Math.round(level * 100f / max));
        result.put("muted", muted);
        return result;
    }

    public JSONObject volumeGet(JSONObject args) throws Exception {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return error("PAD-MED-007", "audio service unavailable", false);
        String name = args.optString("stream", "music");
        try {
            return ok(volumeState(am, audioStream(name), name));
        } catch (Exception e) {
            return error("PAD-MED-007", "volume get failed: " + e.getMessage(), false);
        }
    }

    public JSONObject volumeSet(JSONObject args) throws Exception {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return error("PAD-MED-007", "audio service unavailable", false);
        String name = args.optString("stream", "music");
        int stream = audioStream(name);
        try {
            int max = Math.max(1, am.getStreamMaxVolume(stream));
            if (args.has("muted")) {
                am.adjustStreamVolume(stream, args.optBoolean("muted", false) ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
            }
            if (args.has("level") || args.has("percent")) {
                int level;
                if (args.has("level")) {
                    level = args.optInt("level", am.getStreamVolume(stream));
                } else {
                    double pct = args.optDouble("percent", 50.0);
                    level = (int) Math.round(Math.max(0, Math.min(100, pct)) * max / 100.0);
                }
                level = Math.max(0, Math.min(max, level));
                am.setStreamVolume(stream, level, 0);
            }
            return ok(volumeState(am, stream, name));
        } catch (Exception e) {
            return error("PAD-MED-007", "volume set failed: " + e.getMessage(), false);
        }
    }

    private boolean ensureTts() {
        synchronized (ttsLock) {
            if (ttsReady) return true;
            if (ttsFailed) return false;
            final CountDownLatch latch = new CountDownLatch(1);
            try {
                tts = new TextToSpeech(context, status -> {
                    ttsReady = status == TextToSpeech.SUCCESS;
                    if (!ttsReady) ttsFailed = true;
                    latch.countDown();
                });
            } catch (Exception e) {
                ttsFailed = true;
                return false;
            }
            try { latch.await(3000, TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
            if (!ttsReady) {
                ttsFailed = true;
                try { if (tts != null) tts.shutdown(); } catch (Exception ignored) {}
                tts = null;
            }
            return ttsReady;
        }
    }

    public JSONObject ttsSpeak(JSONObject args) throws Exception {
        String text = args.optString("text", "").trim();
        if (text.isEmpty()) return error("PAD-RUN-004", "text is required", false);
        if (text.length() > 4000) text = text.substring(0, 4000);
        if (!ensureTts()) return error("PAD-CAP-003", "TTS engine unavailable", true);
        try {
            int lang = tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
            if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
                int fallback = tts.setLanguage(Locale.getDefault());
                if (fallback == TextToSpeech.LANG_MISSING_DATA || fallback == TextToSpeech.LANG_NOT_SUPPORTED) {
                    return error("PAD-MED-003", "TTS language not supported", false);
                }
            }
            float rate = (float) Math.max(0.3, Math.min(2.5, args.optDouble("rate", 1.0)));
            float pitch = (float) Math.max(0.5, Math.min(2.0, args.optDouble("pitch", 1.0)));
            tts.setSpeechRate(rate);
            tts.setPitch(pitch);
            int r = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "pd-" + System.currentTimeMillis());
            if (r != TextToSpeech.SUCCESS) return error("PAD-CAP-003", "TTS speak failed", true);
            return ok(new JSONObject().put("speaking", true));
        } catch (Exception e) {
            return error("PAD-MED-007", "TTS failed: " + e.getMessage(), true);
        }
    }

    public JSONObject ttsStop() throws Exception {
        try { if (tts != null) tts.stop(); } catch (Exception ignored) {}
        return ok(new JSONObject().put("stopped", true));
    }

    public JSONObject recordStart(String moduleId, JSONObject args) throws Exception {
        if (!hasAndroidPermission(Manifest.permission.RECORD_AUDIO)) {
            return error("PAD-MED-001", "RECORD_AUDIO permission not granted", false);
        }
        Session holder = findActive("record");
        if (holder != null) return busy("record", holder);
        String source = args.optString("source", "microphone");
        if (!"microphone".equals(source)) return error("PAD-MED-003", "only microphone recording supported", false);
        String path = args.optString("path", "");
        if (path.isEmpty()) {
            path = new File(ConfigStore.moduleDir(context, moduleId), "recording-" + System.currentTimeMillis() + ".m4a").getAbsolutePath();
        }
        if (path.contains("..")) return error("PAD-STO-001", "invalid path", false);
        Session s = new Session();
        s.id = "media-" + (++seq);
        s.moduleId = moduleId;
        s.kind = "record";
        s.path = path;
        try {
            MediaRecorder rec = new MediaRecorder();
            rec.setAudioSource(MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setOutputFile(path);
            rec.prepare();
            rec.start();
            s.recorder = rec;
            s.startedAt = System.currentTimeMillis();
        } catch (Exception e) {
            return error("PAD-MED-007", "record start failed: " + e.getMessage(), true);
        }
        s.running = true;
        sessions.put(s.id, s);
        NotifyHelper.show(context, NOTIFY_RECORD, "PadDesk 录音", "模块 " + moduleId + " 正在录音");
        AuditService.record(context, moduleId, "media.record.start", new JSONObject().put("sessionId", s.id));
        JSONObject result = new JSONObject();
        result.put("sessionId", s.id);
        result.put("path", path);
        return ok(result);
    }

    public JSONObject recordStop(String moduleId, JSONObject args) throws Exception {
        Session s = findSession(moduleId, args.optString("sessionId", ""));
        if (s == null || !"record".equals(s.kind)) return error("PAD-MED-003", "record session not found", false);
        long duration = System.currentTimeMillis() - s.startedAt;
        stopSession(s);
        JSONObject result = new JSONObject();
        result.put("sessionId", s.id);
        result.put("path", s.path);
        result.put("durationMs", duration);
        result.put("sizeBytes", s.path != null ? new File(s.path).length() : 0);
        return ok(result);
    }

    public JSONObject encodeInfo(JSONObject args) throws Exception {
        String kind = args.optString("kind", "video");
        JSONArray out = new JSONArray();
        try {
            MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            for (MediaCodecInfo info : infos) {
                if (info.isEncoder()) {
                    boolean match = false;
                    for (String type : info.getSupportedTypes()) {
                        if ("audio".equals(kind) && type.startsWith("audio/")) match = true;
                        if ("video".equals(kind) && type.startsWith("video/")) match = true;
                    }
                    if (match) out.put(new JSONObject().put("name", info.getName()));
                }
            }
        } catch (Exception ignored) {
        }
        return ok(new JSONObject().put("codecs", out));
    }

    private void stopSession(Session s) {
        s.running = false;
        if ("microphone".equals(s.kind)) {
            try { if (s.micThread != null) s.micThread.join(1000); } catch (Exception ignored) {}
            streams.close(s.streamId);
            NotifyHelper.cancel(context, NOTIFY_MIC);
            WakeWordService.resumeAfterMic();
        } else if ("camera".equals(s.kind)) {
            try { if (s.camera != null) { s.camera.setPreviewCallback(null); s.camera.stopPreview(); s.camera.release(); } } catch (Exception ignored) {}
            try { if (s.previewTexture != null) s.previewTexture.release(); } catch (Exception ignored) {}
            streams.close(s.streamId);
            NotifyHelper.cancel(context, NOTIFY_CAMERA);
        } else if ("playback".equals(s.kind)) {
            try { if (s.player != null) { s.player.stop(); s.player.release(); } } catch (Exception ignored) {}
            if (s.tempFile != null) { try { s.tempFile.delete(); } catch (Exception ignored) {} s.tempFile = null; }
        } else if ("record".equals(s.kind)) {
            try { if (s.recorder != null) { s.recorder.stop(); s.recorder.release(); } } catch (Exception ignored) {}
            NotifyHelper.cancel(context, NOTIFY_RECORD);
        }
        synchronized (this) {
            sessions.remove(s.id);
        }
        AuditService.record(context, s.moduleId, "media." + s.kind + ".stop", null);
    }

    public synchronized void closeModule(String moduleId) {
        List<Session> owned = new ArrayList<>();
        for (Session s : sessions.values()) if (moduleId.equals(s.moduleId)) owned.add(s);
        for (Session s : owned) stopSession(s);
    }

    public synchronized void closeAll() {
        List<Session> all = new ArrayList<>(sessions.values());
        for (Session s : all) stopSession(s);
        try { if (tts != null) tts.shutdown(); } catch (Exception ignored) {}
        tts = null;
        ttsReady = false;
        ttsFailed = false;
    }
}
