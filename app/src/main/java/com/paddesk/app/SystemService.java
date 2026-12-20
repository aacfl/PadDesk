package com.paddesk.app;

import android.Manifest;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Looper;
import android.os.PowerManager;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.Base64;
import android.util.DisplayMetrics;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** General system capabilities: HTTP proxy, device status, browser launch, location, alarms. */
public final class SystemService {
    private final Context context;
    private final AlarmService alarms;

    public SystemService(Context context) {
        this.context = context.getApplicationContext();
        this.alarms = new AlarmService(this.context);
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

    private boolean hasAndroidPermission(String permission) {
        return Build.VERSION.SDK_INT < 23
                || context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    public JSONObject alarmSet(JSONObject args) throws Exception {
        return alarms.set(args);
    }

    public JSONObject alarmCancel(JSONObject args) throws Exception {
        return alarms.cancel(args);
    }

    public JSONObject alarmList() throws Exception {
        return alarms.list();
    }

    public JSONObject httpRequest(JSONObject args) throws Exception {
        String rawUrl = args.optString("url", "").trim();
        if (rawUrl.isEmpty()) return error("PAD-RUN-004", "url is required", false);
        URL url;
        try {
            url = new URL(rawUrl);
        } catch (Exception e) {
            return error("PAD-RUN-004", "invalid url", false);
        }
        String scheme = url.getProtocol().toLowerCase();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return error("PAD-RUN-004", "only http/https supported", false);
        }
        String method = args.optString("method", "GET").toUpperCase();
        int timeoutMs = Math.max(1000, Math.min(60000, args.optInt("timeoutMs", 15000)));
        int maxBytes = Math.max(64, Math.min(4 * 1024 * 1024, args.optInt("maxBytes", 1024 * 1024)));
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(args.optBoolean("followRedirects", true));
            conn.setRequestProperty("User-Agent", "PadDesk/0.7");
            conn.setRequestProperty("Accept-Encoding", "identity");
            JSONObject headers = args.optJSONObject("headers");
            if (headers != null) {
                Iterator<String> it = headers.keys();
                while (it.hasNext()) {
                    String key = it.next();
                    String value = headers.optString(key, "");
                    try {
                        conn.setRequestProperty(key, value);
                    } catch (Exception ignored) {
                    }
                }
            }
            byte[] body = null;
            if (args.has("bodyBase64")) {
                body = Base64.decode(args.optString("bodyBase64", ""), Base64.DEFAULT);
            } else if (args.has("body")) {
                body = args.optString("body", "").getBytes(StandardCharsets.UTF_8);
            }
            if (body != null && !"GET".equals(method) && !"HEAD".equals(method)) {
                conn.setDoOutput(true);
                if (conn.getRequestProperty("Content-Type") == null) {
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                }
                OutputStream os = conn.getOutputStream();
                os.write(body);
                os.flush();
                os.close();
            }
            int status = conn.getResponseCode();
            JSONObject headerOut = new JSONObject();
            JSONArray setCookies = new JSONArray();
            Map<String, java.util.List<String>> rawHeaders = conn.getHeaderFields();
            if (rawHeaders != null) {
                for (Map.Entry<String, java.util.List<String>> e : rawHeaders.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null || e.getValue().isEmpty()) continue;
                    headerOut.put(e.getKey().toLowerCase(), e.getValue().get(0));
                    if ("set-cookie".equalsIgnoreCase(e.getKey())) {
                        for (String value : e.getValue()) {
                            if (value != null && !value.isEmpty()) setCookies.put(value);
                        }
                    }
                }
            }
            String contentType = String.valueOf(conn.getContentType() == null ? "" : conn.getContentType()).toLowerCase();
            InputStream in = null;
            try {
                in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            } catch (Exception ignored) {
            }
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            boolean truncated = false;
            if (in != null) {
                byte[] tmp = new byte[8192];
                int n;
                while ((n = in.read(tmp)) != -1) {
                    int room = maxBytes - buf.size();
                    if (n > room) {
                        buf.write(tmp, 0, Math.max(0, room));
                        truncated = true;
                        break;
                    }
                    buf.write(tmp, 0, n);
                }
                try { in.close(); } catch (Exception ignored) {}
            }
            byte[] data = buf.toByteArray();
            boolean text = contentType.isEmpty() || contentType.startsWith("text/")
                    || contentType.contains("json") || contentType.contains("xml")
                    || contentType.contains("javascript") || contentType.contains("x-www-form-urlencoded");
            JSONObject result = new JSONObject();
            result.put("status", status);
            result.put("finalUrl", conn.getURL().toString());
            result.put("headers", headerOut);
            result.put("setCookie", setCookies);
            result.put("contentType", contentType);
            result.put("byteLength", data.length);
            result.put("truncated", truncated);
            if (text) {
                result.put("body", new String(data, StandardCharsets.UTF_8));
            } else {
                result.put("bodyBase64", Base64.encodeToString(data, Base64.NO_WRAP));
            }
            return ok(result);
        } catch (Exception e) {
            return error("PAD-NET-001", "http request failed: " + e.getMessage(), true);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public JSONObject deviceStatus() throws Exception {
        JSONObject result = new JSONObject();
        try {
            Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int level = battery != null ? battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) : -1;
            int scale = battery != null ? battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100) : 100;
            int percent = (level >= 0 && scale > 0) ? Math.round(level * 100f / scale) : -1;
            if (percent < 0) {
                BatteryManager bm = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
                if (bm != null) percent = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            }
            int status = battery != null ? battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1) : -1;
            int plugged = battery != null ? battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) : 0;
            int tempTenths = battery != null ? battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) : 0;
            JSONObject batteryOut = new JSONObject();
            batteryOut.put("percent", percent);
            batteryOut.put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || plugged != 0);
            batteryOut.put("full", status == BatteryManager.BATTERY_STATUS_FULL);
            batteryOut.put("plugged", plugged == BatteryManager.BATTERY_PLUGGED_AC ? "ac"
                    : plugged == BatteryManager.BATTERY_PLUGGED_USB ? "usb" : plugged == 0 ? "none" : "other");
            batteryOut.put("temperatureC", tempTenths / 10.0);
            result.put("battery", batteryOut);
        } catch (Exception ignored) {
        }

        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            result.put("screenOn", pm != null && pm.isInteractive());
        } catch (Exception ignored) {
        }

        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkInfo ni = cm != null ? cm.getActiveNetworkInfo() : null;
            JSONObject net = new JSONObject();
            net.put("connected", ni != null && ni.isConnected());
            net.put("type", ni != null ? String.valueOf(ni.getTypeName()) : "none");
            net.put("wifi", ni != null && ni.getType() == ConnectivityManager.TYPE_WIFI);
            net.put("mobile", ni != null && ni.getType() == ConnectivityManager.TYPE_MOBILE);
            result.put("network", net);
        } catch (Exception ignored) {
        }

        try {
            StatFs data = new StatFs(Environment.getDataDirectory().getPath());
            long total = data.getBlockCountLong() * data.getBlockSizeLong();
            long free = data.getAvailableBlocksLong() * data.getBlockSizeLong();
            JSONObject storage = new JSONObject();
            storage.put("totalMB", total / (1024 * 1024));
            storage.put("freeMB", free / (1024 * 1024));
            result.put("storage", storage);
        } catch (Exception ignored) {
        }

        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            if (am != null) am.getMemoryInfo(mi);
            JSONObject mem = new JSONObject();
            mem.put("totalMB", mi.totalMem / (1024 * 1024));
            mem.put("availMB", mi.availMem / (1024 * 1024));
            result.put("memory", mem);
        } catch (Exception ignored) {
        }

        JSONObject device = new JSONObject();
        device.put("manufacturer", Build.MANUFACTURER);
        device.put("model", Build.MODEL);
        device.put("android", Build.VERSION.RELEASE);
        device.put("sdk", Build.VERSION.SDK_INT);
        try {
            DisplayMetrics dm = context.getResources().getDisplayMetrics();
            device.put("widthPx", dm.widthPixels);
            device.put("heightPx", dm.heightPixels);
            device.put("density", dm.density);
        } catch (Exception ignored) {
        }
        result.put("device", device);
        result.put("uptimeSec", SystemClock.elapsedRealtime() / 1000);
        result.put("time", System.currentTimeMillis());
        result.put("timezone", TimeZone.getDefault().getID());
        return ok(result);
    }

    public JSONObject browserOpen(JSONObject args) throws Exception {
        String rawUrl = args.optString("url", "").trim();
        if (rawUrl.isEmpty()) return error("PAD-RUN-004", "url is required", false);
        if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) {
            return error("PAD-RUN-004", "only http/https url supported", false);
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(rawUrl));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (intent.resolveActivity(context.getPackageManager()) == null) {
                return error("PAD-SYS-003", "no browser available", false);
            }
            context.startActivity(intent);
            return ok(new JSONObject().put("opened", true).put("url", rawUrl));
        } catch (Exception e) {
            return error("PAD-SYS-003", "open browser failed: " + e.getMessage(), false);
        }
    }

    public JSONObject locationGet(JSONObject args) throws Exception {
        boolean fine = hasAndroidPermission(Manifest.permission.ACCESS_FINE_LOCATION);
        boolean coarse = hasAndroidPermission(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (!fine && !coarse) {
            return error("PAD-SYS-001", "location permission not granted", false);
        }
        LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return error("PAD-SEN-001", "location service unavailable", false);
        Location best = null;
        try {
            for (String provider : lm.getProviders(true)) {
                Location loc = lm.getLastKnownLocation(provider);
                if (loc != null && (best == null || loc.getTime() > best.getTime())) best = loc;
            }
        } catch (Exception ignored) {
        }
        if (best == null && args.optBoolean("fresh", false)) {
            final CountDownLatch latch = new CountDownLatch(1);
            final Location[] holder = {null};
            LocationListener listener = new LocationListener() {
                @Override public void onLocationChanged(Location location) {
                    holder[0] = location;
                    latch.countDown();
                }
                @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
                @Override public void onProviderEnabled(String provider) {}
                @Override public void onProviderDisabled(String provider) {}
            };
            try {
                Criteria criteria = new Criteria();
                criteria.setAccuracy(Criteria.ACCURACY_COARSE);
                criteria.setCostAllowed(false);
                String provider = lm.getBestProvider(criteria, true);
                if (provider == null) provider = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ? LocationManager.NETWORK_PROVIDER
                        : lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ? LocationManager.GPS_PROVIDER : null;
                if (provider != null) {
                    lm.requestSingleUpdate(provider, listener, Looper.getMainLooper());
                    latch.await(5000, TimeUnit.MILLISECONDS);
                    lm.removeUpdates(listener);
                    best = holder[0];
                }
            } catch (Exception ignored) {
            }
        }
        if (best == null) {
            return error("PAD-SEN-001", "no location available", false);
        }
        JSONObject result = new JSONObject();
        result.put("available", true);
        result.put("latitude", best.getLatitude());
        result.put("longitude", best.getLongitude());
        result.put("accuracy", best.getAccuracy());
        result.put("provider", best.getProvider());
        result.put("time", best.getTime());
        result.put("ageMs", Math.max(0, System.currentTimeMillis() - best.getTime()));
        return ok(result);
    }
}
