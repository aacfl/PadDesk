package com.paddesk.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;

import com.paddesk.plugin.IPadDeskPlugin;
import com.paddesk.plugin.IPadDeskPluginCallback;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Discovers installed plugin APKs, reads their embedded manifest, handles permission
 * acknowledgement and binds plugins through the standard AIDL contract. */
public final class PluginManager {
    private static final String TAG = "PluginManager";
    private static final String ACTION_PLUGIN = "com.paddesk.action.PLUGIN";
    private static final String ACTION_REQUEST_PERMS = "com.paddesk.action.REQUEST_PERMISSIONS";
    private static final String MANIFEST_ASSET = "assets/paddesk/manifest.json";

    public static final class PluginInfo {
        public String packageName;
        public String serviceClass;
        public JSONObject manifest;
        public JSONArray capabilities = new JSONArray();
        public JSONArray permissions = new JSONArray();
        public JSONArray systemPermissions = new JSONArray();
        public boolean acknowledged;
        public boolean denied;
        public String reason = "";
        public boolean valid;
    }

    private static final class Connection {
        IPadDeskPlugin binder;
        ServiceConnection conn;
        boolean bound;
        IBinder.DeathRecipient death;
    }

    private final Context context;
    private final EventBus events;
    private final Map<String, PluginInfo> plugins = new HashMap<>();
    private final Map<String, Connection> connections = new HashMap<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public PluginManager(Context context, EventBus events) {
        this.context = context.getApplicationContext();
        this.events = events;
    }

    private File ackFile() {
        return new File(ConfigStore.frameworkDir(context), "plugins.json");
    }

    public synchronized void refresh() {
        plugins.clear();
        try {
            Intent query = new Intent(ACTION_PLUGIN);
            List<ResolveInfo> list = context.getPackageManager().queryIntentServices(query, 0);
            if (list == null) list = new ArrayList<>();
            JSONObject ackStore = ConfigStore.readJson(ackFile());
            for (ResolveInfo ri : list) {
                ServiceInfo si = ri.serviceInfo;
                if (si == null || si.packageName == null) continue;
                if (context.getPackageName().equals(si.packageName)) continue;
                if (plugins.containsKey(si.packageName)) continue;
                PluginInfo info = loadPlugin(si.packageName, si.name);
                if (info != null) {
                    JSONObject ack = ackStore.optJSONObject(si.packageName);
                    if (ack != null) {
                        info.acknowledged = ack.optBoolean("acknowledged", false);
                        info.denied = ack.optBoolean("denied", false);
                    }
                    plugins.put(si.packageName, info);
                }
            }
        } catch (Exception e) {
            LogService.w(TAG, "refresh failed: " + e.getMessage());
        }
    }

    private PluginInfo loadPlugin(String packageName, String serviceClass) {
        PluginInfo info = new PluginInfo();
        info.packageName = packageName;
        info.serviceClass = serviceClass;
        try {
            PackageManager pm = context.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS);
            String sourceDir = pi.applicationInfo != null ? pi.applicationInfo.sourceDir : null;
            if (sourceDir == null) {
                info.reason = "missing APK path";
                return info;
            }
            String text = null;
            try (ZipFile zip = new ZipFile(sourceDir)) {
                ZipEntry entry = zip.getEntry(MANIFEST_ASSET);
                if (entry == null) {
                    info.reason = "APK missing assets/paddesk/manifest.json";
                    return info;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                    text = new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                }
            }
            JSONObject manifest = new JSONObject(text);
            info.manifest = manifest;
            String type = manifest.optString("type", "");
            if (!"plugin".equals(type) && !"bridge".equals(type)) {
                info.reason = "manifest type is not plugin/bridge";
                return info;
            }
            if (!packageName.equals(manifest.optString("package", ""))) {
                info.reason = "manifest package mismatch";
                return info;
            }
            JSONObject provider = manifest.optJSONObject("provider");
            if (provider == null) {
                info.reason = "manifest missing provider";
                return info;
            }
            String declaredService = provider.optString("service", "");
            if (!declaredService.equals(serviceClass) && !declaredService.equals(shortServiceName(packageName, serviceClass))) {
                info.reason = "provider.service mismatch";
                return info;
            }
            JSONArray perms = manifest.optJSONArray("permissions");
            if (perms != null) {
                for (int i = 0; i < perms.length(); i++) {
                    String p = perms.optString(i, "");
                    if (!Permissions.isKnown(p)) {
                        info.reason = "unknown framework permission: " + p;
                        return info;
                    }
                    info.permissions.put(p);
                }
            }
            JSONArray caps = provider.optJSONArray("capabilities");
            if (caps != null) info.capabilities = caps;
            if (pi.requestedPermissions != null) {
                for (String p : pi.requestedPermissions) info.systemPermissions.put(p);
            }
            info.valid = true;
            info.reason = "";
        } catch (Exception e) {
            info.reason = "load failed: " + e.getMessage();
        }
        return info;
    }

    private static String shortServiceName(String pkg, String full) {
        if (full != null && full.startsWith(pkg + ".")) return "." + full.substring(pkg.length() + 1);
        return full;
    }

    public synchronized JSONArray list() {
        JSONArray arr = new JSONArray();
        for (PluginInfo info : plugins.values()) {
            try {
                JSONObject o = new JSONObject();
                o.put("id", info.manifest != null ? info.manifest.optString("id", info.packageName) : info.packageName);
                o.put("name", info.manifest != null ? info.manifest.optString("name", info.packageName) : info.packageName);
                o.put("version", info.manifest != null ? info.manifest.optString("version", "0.0.0") : "0.0.0");
                o.put("description", info.manifest != null ? info.manifest.optString("description", "") : "");
                o.put("package", info.packageName);
                o.put("service", info.serviceClass);
                o.put("capabilities", info.capabilities);
                o.put("permissions", info.permissions);
                o.put("systemPermissions", info.systemPermissions);
                o.put("acknowledged", info.acknowledged);
                o.put("denied", info.denied);
                o.put("valid", info.valid);
                o.put("reason", info.reason);
                o.put("bound", connections.containsKey(info.packageName) && connections.get(info.packageName).binder != null);
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    public synchronized JSONObject acknowledge(String packageName, boolean allow) throws Exception {
        PluginInfo info = plugins.get(packageName);
        if (info == null) {
            JSONObject err = new JSONObject();
            err.put("code", "PAD-PKG-001");
            err.put("message", "plugin not found: " + packageName);
            err.put("retryable", false);
            return err;
        }
        JSONObject store = ConfigStore.readJson(ackFile());
        JSONObject entry = new JSONObject();
        entry.put("acknowledged", allow);
        entry.put("denied", !allow);
        entry.put("ackAt", System.currentTimeMillis());
        store.put(packageName, entry);
        ConfigStore.writeJsonAtomic(ackFile(), store);
        info.acknowledged = allow;
        info.denied = !allow;
        if (!allow) unbind(packageName);
        JSONObject detail = new JSONObject();
        detail.put("plugin", packageName);
        detail.put("allow", allow);
        AuditService.record(context, "user", allow ? "plugin.ack" : "plugin.deny", detail);
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("package", packageName);
        res.put("acknowledged", allow);
        return res;
    }

    public JSONArray requiredPermissions(String capabilityId) {
        JSONArray out = new JSONArray();
        PluginInfo info = findPluginForCapability(capabilityId);
        if (info == null) return out;
        for (int i = 0; i < info.permissions.length(); i++) out.put(info.permissions.optString(i));
        return out;
    }

    private synchronized PluginInfo findPluginForCapability(String capabilityId) {
        for (PluginInfo info : plugins.values()) {
            if (!info.valid) continue;
            for (int i = 0; i < info.capabilities.length(); i++) {
                JSONObject cap = info.capabilities.optJSONObject(i);
                if (cap != null && capabilityId.equals(cap.optString("id"))) return info;
            }
        }
        return null;
    }

    public JSONArray capabilities() {
        JSONArray arr = new JSONArray();
        synchronized (this) {
            for (PluginInfo info : plugins.values()) {
                if (!info.valid) continue;
                for (int i = 0; i < info.capabilities.length(); i++) {
                    JSONObject cap = info.capabilities.optJSONObject(i);
                    if (cap == null) continue;
                    try {
                        JSONObject o = new JSONObject(cap.toString());
                        o.put("provider", "plugin:" + info.packageName);
                        arr.put(o);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return arr;
    }

    public synchronized boolean hasCapability(String capabilityId) {
        return findPluginForCapability(capabilityId) != null;
    }

    public JSONObject invoke(String moduleId, String capabilityId, JSONObject args) throws Exception {
        PluginInfo info = findPluginForCapability(capabilityId);
        if (info == null) return error("PAD-CAP-001", "plugin capability not found: " + capabilityId, false);
        if (!info.acknowledged) {
            JSONObject res = error("PAD-PRM-001", "plugin permissions not acknowledged: " + info.packageName, false);
            JSONObject details = new JSONObject();
            details.put("plugin", info.packageName);
            details.put("pluginName", info.manifest != null ? info.manifest.optString("name", info.packageName) : info.packageName);
            details.put("capability", capabilityId);
            res.getJSONObject("error").put("details", details);
            return res;
        }
        IPadDeskPlugin binder = ensureBound(info);
        if (binder == null) return error("PAD-CAP-003", "plugin service unavailable: " + info.packageName, true);
        try {
            AuditService.record(context, moduleId, "capability.invoke", new JSONObject()
                    .put("capability", capabilityId).put("plugin", info.packageName));
            String open = binder.openSession(capabilityId, args == null ? "{}" : args.toString());
            JSONObject openObj = open == null ? new JSONObject() : new JSONObject(open);
            if (!openObj.optBoolean("ok", false)) {
                return openObj;
            }
            String method = args != null ? args.optString("method", "") : "";
            if (!method.isEmpty()) {
                JSONObject callArgs = args.optJSONObject("params");
                JSONObject result = openObj.optJSONObject("result");
                String sessionId = result != null ? result.optString("sessionId", "") : "";
                String invoked = binder.invoke(sessionId, method, callArgs == null ? "{}" : callArgs.toString());
                JSONObject invObj = invoked == null ? new JSONObject() : new JSONObject(invoked);
                if (invObj.optBoolean("ok", false) && !sessionId.isEmpty()) {
                    try { binder.closeSession(sessionId); } catch (Exception ignored) {}
                }
                return invObj;
            }
            return openObj;
        } catch (Exception e) {
            LogService.w(TAG, "invoke failed " + capabilityId + ": " + e.getMessage());
            AuditService.record(context, moduleId, "capability.error", new JSONObject().put("capability", capabilityId).put("error", String.valueOf(e.getMessage())));
            return error("PAD-CAP-003", "plugin call failed: " + e.getMessage(), true);
        }
    }

    private IPadDeskPlugin ensureBound(PluginInfo info) {
        synchronized (this) {
            Connection existing = connections.get(info.packageName);
            if (existing != null && existing.binder != null && existing.binder.asBinder().isBinderAlive()) {
                return existing.binder;
            }
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final Connection conn = new Connection();
        final IPadDeskPlugin[] holder = {null};
        conn.conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                conn.binder = IPadDeskPlugin.Stub.asInterface(service);
                holder[0] = conn.binder;
                try {
                    conn.death = new IBinder.DeathRecipient() {
                        @Override
                        public void binderDied() {
                            synchronized (PluginManager.this) {
                                connections.remove(info.packageName);
                            }
                            LogService.w(TAG, "plugin died: " + info.packageName);
                            try {
                                AuditService.record(context, info.packageName, "plugin.died", null);
                            } catch (Exception ignored) {
                            }
                        }
                    };
                    service.linkToDeath(conn.death, 0);
                } catch (Exception ignored) {
                }
                latch.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                conn.binder = null;
                synchronized (PluginManager.this) {
                    connections.remove(info.packageName);
                }
            }
        };
        Intent intent = new Intent(ACTION_PLUGIN);
        intent.setClassName(info.packageName, info.serviceClass);
        final boolean[] ok = {false};
        mainHandler.post(() -> {
            try {
                ok[0] = context.bindService(intent, conn.conn, Context.BIND_AUTO_CREATE);
            } catch (Exception e) {
                LogService.w(TAG, "bind failed: " + e.getMessage());
                ok[0] = false;
            }
            if (!ok[0]) latch.countDown();
        });
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        if (holder[0] == null) {
            if (ok[0]) {
                try { context.unbindService(conn.conn); } catch (Exception ignored) {}
            }
            return null;
        }
        synchronized (this) {
            connections.put(info.packageName, conn);
        }
        return holder[0];
    }

    private void unbind(String packageName) {
        Connection conn;
        synchronized (this) {
            conn = connections.remove(packageName);
        }
        if (conn != null) {
            try {
                if (conn.binder != null) conn.binder.shutdown();
            } catch (Exception ignored) {
            }
            try {
                context.unbindService(conn.conn);
            } catch (Exception ignored) {
            }
        }
    }

    public void unbindAll() {
        List<String> pkgs;
        synchronized (this) {
            pkgs = new ArrayList<>(connections.keySet());
        }
        for (String p : pkgs) unbind(p);
    }

    /** Open the plugin's permission-request activity if present, otherwise app details settings. */
    public JSONObject openPermissionSettings(String packageName) throws Exception {
        Intent launch = new Intent(ACTION_REQUEST_PERMS);
        launch.setPackage(packageName);
        ResolveInfo ri = context.getPackageManager().resolveActivity(launch, 0);
        if (ri != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        } else {
            launch = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            launch.setData(Uri.parse("package:" + packageName));
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        final Intent toStart = launch;
        mainHandler.post(() -> {
            try { context.startActivity(toStart); } catch (Exception ignored) {}
        });
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("package", packageName);
        return res;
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
}
