package com.paddesk.app;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Standard sensor service: availability, subscriptions, one-shot reads and throttling. */
public final class SensorService {
    private static final int MAX_SUBS_PER_MODULE = 4;
    private static final int MAX_SUBS_TOTAL = 8;

    private static final Map<String, Integer> TYPES = new HashMap<>();
    static {
        TYPES.put("accelerometer", Sensor.TYPE_ACCELEROMETER);
        TYPES.put("gyroscope", Sensor.TYPE_GYROSCOPE);
        TYPES.put("magnetometer", Sensor.TYPE_MAGNETIC_FIELD);
        TYPES.put("light", Sensor.TYPE_LIGHT);
        TYPES.put("proximity", Sensor.TYPE_PROXIMITY);
        TYPES.put("gravity", Sensor.TYPE_GRAVITY);
        TYPES.put("linear_acceleration", Sensor.TYPE_LINEAR_ACCELERATION);
        TYPES.put("rotation_vector", Sensor.TYPE_ROTATION_VECTOR);
        TYPES.put("step_counter", Sensor.TYPE_STEP_COUNTER);
        TYPES.put("step_detector", Sensor.TYPE_STEP_DETECTOR);
        TYPES.put("pressure", Sensor.TYPE_PRESSURE);
        TYPES.put("ambient_temperature", Sensor.TYPE_AMBIENT_TEMPERATURE);
        TYPES.put("relative_humidity", Sensor.TYPE_RELATIVE_HUMIDITY);
    }

    private static final class Subscription {
        String id;
        String moduleId;
        int rateHz;
        final Map<String, Long> lastEmit = new HashMap<>();
        final List<Sensor> registered = new ArrayList<>();
        final List<SensorEventListener> listeners = new ArrayList<>();
    }

    private final Context context;
    private final EventBus events;
    private final SensorManager sensorManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Map<String, Subscription> subscriptions = new HashMap<>();
    private int seq = 0;

    public SensorService(Context context, EventBus events) {
        this.context = context.getApplicationContext();
        this.events = events;
        this.sensorManager = (SensorManager) this.context.getSystemService(Context.SENSOR_SERVICE);
    }

    private static String typeName(int androidType) {
        for (Map.Entry<String, Integer> e : TYPES.entrySet()) {
            if (e.getValue() == androidType) return e.getKey();
        }
        return "unknown";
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

    public JSONObject availability(JSONArray requested) throws Exception {
        JSONArray out = new JSONArray();
        List<String> names = new ArrayList<>();
        if (requested != null && requested.length() > 0) {
            for (int i = 0; i < requested.length(); i++) names.add(requested.optString(i));
        } else {
            names.addAll(TYPES.keySet());
        }
        for (String name : names) {
            JSONObject o = new JSONObject();
            o.put("type", name);
            Integer androidType = TYPES.get(name);
            Sensor s = androidType != null && sensorManager != null ? sensorManager.getDefaultSensor(androidType) : null;
            o.put("present", s != null);
            if (s != null) {
                o.put("maxRateHz", Math.round(1000000f / Math.max(1, s.getMinDelay())));
                o.put("minDelayUs", s.getMinDelay());
                o.put("wakeUp", s.isWakeUpSensor());
            }
            out.put(o);
        }
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("result", new JSONObject().put("sensors", out));
        return res;
    }

    public synchronized JSONObject subscribe(String moduleId, JSONObject args) throws Exception {
        if (sensorManager == null) return error("PAD-SEN-001", "sensor service unavailable", false);
        JSONArray types = args.optJSONArray("types");
        if (types == null || types.length() == 0) return error("PAD-SEN-002", "types is required", false);
        int rateHz = args.optInt("rateHz", 15);
        if (rateHz < 1) rateHz = 1;
        if (rateHz > 50) rateHz = 50;
        int moduleCount = 0;
        for (Subscription s : subscriptions.values()) if (moduleId.equals(s.moduleId)) moduleCount++;
        if (moduleCount >= MAX_SUBS_PER_MODULE || subscriptions.size() >= MAX_SUBS_TOTAL) {
            return error("PAD-SEN-003", "sensor subscription limit exceeded", false);
        }
        Subscription sub = new Subscription();
        sub.id = "sub-" + (++seq);
        sub.moduleId = moduleId;
        sub.rateHz = rateHz;
        JSONArray actual = new JSONArray();
        for (int i = 0; i < types.length(); i++) {
            String name = types.optString(i);
            Integer androidType = TYPES.get(name);
            if (androidType == null) {
                cleanup(sub);
                return error("PAD-SEN-002", "unknown sensor type: " + name, false);
            }
            Sensor sensor = sensorManager.getDefaultSensor(androidType);
            if (sensor == null) {
                cleanup(sub);
                return error("PAD-SEN-001", "sensor unavailable: " + name, false);
            }
            int maxHz = Math.max(1, Math.round(1000000f / Math.max(1, sensor.getMinDelay())));
            int actualHz = Math.min(rateHz, maxHz);
            int periodUs = Math.max(sensor.getMinDelay(), 1000000 / actualHz);
            SensorEventListener listener = new SensorEventListener() {
                @Override
                public void onSensorChanged(SensorEvent event) {
                    try {
                        String t = typeName(event.sensor.getType());
                        long now = System.currentTimeMillis();
                        Long last = sub.lastEmit.get(t);
                        long interval = Math.max(1, 1000 / sub.rateHz);
                        if (last != null && now - last < interval) return;
                        sub.lastEmit.put(t, now);
                        JSONObject payload = new JSONObject();
                        payload.put("subscriptionId", sub.id);
                        payload.put("type", t);
                        payload.put("timestampNs", event.timestamp);
                        payload.put("accuracy", event.accuracy);
                        JSONArray vals = new JSONArray();
                        if ("rotation_vector".equals(t) && event.values.length == 3) {
                            float x = event.values[0], y = event.values[1], z = event.values[2];
                            float w = (float) Math.sqrt(Math.max(0, 1 - x * x - y * y - z * z));
                            vals.put(x); vals.put(y); vals.put(z); vals.put(w);
                        } else {
                            for (float v : event.values) vals.put(v);
                        }
                        payload.put("values", vals);
                        events.publishTo(moduleId, "core.sensors", "core.sensors.data", payload);
                    } catch (Exception ignored) {
                    }
                }

                @Override
                public void onAccuracyChanged(Sensor sensor, int accuracy) {
                }
            };
            boolean ok = sensorManager.registerListener(listener, sensor, periodUs, mainHandler);
            if (!ok) {
                cleanup(sub);
                return error("PAD-SEN-002", "register sensor failed: " + name, false);
            }
            sub.registered.add(sensor);
            sub.listeners.add(listener);
            actual.put(new JSONObject().put("type", name).put("rateHz", actualHz));
        }
        subscriptions.put(sub.id, sub);
        JSONObject result = new JSONObject();
        result.put("subscriptionId", sub.id);
        result.put("sensors", actual);
        result.put("eventTopic", "core.sensors.data");
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("result", result);
        return res;
    }

    private void cleanup(Subscription sub) {
        if (sensorManager != null) {
            for (SensorEventListener l : sub.listeners) sensorManager.unregisterListener(l);
        }
        sub.listeners.clear();
        sub.registered.clear();
    }

    public synchronized JSONObject unsubscribe(String moduleId, JSONObject args) throws Exception {
        String id = args.optString("subscriptionId", "");
        Subscription sub = subscriptions.get(id);
        if (sub == null || !sub.moduleId.equals(moduleId)) {
            return error("PAD-SEN-002", "unknown subscription", false);
        }
        cleanup(sub);
        subscriptions.remove(id);
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("result", new JSONObject().put("ok", true));
        return res;
    }

    public JSONObject read(String moduleId, JSONObject args) throws Exception {
        String name = args.optString("type", "");
        Integer androidType = TYPES.get(name);
        if (androidType == null) return error("PAD-SEN-002", "unknown sensor type: " + name, false);
        if (sensorManager == null) return error("PAD-SEN-001", "sensor service unavailable", false);
        Sensor sensor = sensorManager.getDefaultSensor(androidType);
        if (sensor == null) return error("PAD-SEN-001", "sensor unavailable: " + name, false);
        int timeoutMs = Math.max(100, Math.min(5000, args.optInt("timeoutMs", 1500)));
        final CountDownLatch latch = new CountDownLatch(1);
        final SensorEvent[] holder = {null};
        final SensorEventListener listener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {
                if (holder[0] == null) {
                    holder[0] = event;
                    latch.countDown();
                }
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {
            }
        };
        sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, mainHandler);
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } finally {
            sensorManager.unregisterListener(listener);
        }
        if (holder[0] == null) return error("PAD-CAP-004", "sensor read timeout", true);
        JSONObject result = new JSONObject();
        result.put("type", name);
        result.put("timestampNs", holder[0].timestamp);
        result.put("accuracy", holder[0].accuracy);
        JSONArray vals = new JSONArray();
        for (float v : holder[0].values) vals.put(v);
        result.put("values", vals);
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("result", result);
        return res;
    }

    public synchronized void closeModule(String moduleId) {
        List<String> ids = new ArrayList<>();
        for (Map.Entry<String, Subscription> e : subscriptions.entrySet()) {
            if (moduleId.equals(e.getValue().moduleId)) ids.add(e.getKey());
        }
        for (String id : ids) {
            Subscription sub = subscriptions.remove(id);
            if (sub != null) cleanup(sub);
        }
    }

    public synchronized void stop() {
        for (Subscription sub : subscriptions.values()) cleanup(sub);
        subscriptions.clear();
    }
}
