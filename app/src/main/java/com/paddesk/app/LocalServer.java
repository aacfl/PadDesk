package com.paddesk.app;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Core localhost-only HTTP server. Serves the shell, enforces a per-launch API token,
 * and never serves module files directly (web modules use isolated ModuleServer origins).
 */
public final class LocalServer {
    private static final String TAG = "PadDeskServer";
    private static final long STARTED_AT = System.currentTimeMillis();

    private final Context context;
    private final String token = randomToken();
    private final Map<String, ModuleServer> moduleServers = new HashMap<>();
    private final Map<String, LanWebProxy> webProxies = new HashMap<>();
    private final EventBus events = new EventBus();
    private final StreamService streams = new StreamService();
    private final SensorService sensors;
    private final DisplayService display;
    private final MediaService media;
    private final SystemService system;
    private final PluginManager plugins;
    private final NetworkService network;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running;

    public LocalServer(Context context) {
        this.context = context.getApplicationContext();
        this.sensors = new SensorService(this.context, events);
        this.display = new DisplayService(this.context, events, streams);
        this.media = new MediaService(this.context, events, streams);
        this.system = new SystemService(this.context);
        this.plugins = new PluginManager(this.context, events);
        this.network = new NetworkService(this.context, events);
        WakeWordService.setEventBus(events);
        WakeWordService.setMicBusyChecker(() -> media.hasActiveMicrophone());
    }

    public DisplayService getDisplayService() {
        return display;
    }

    public void start() throws Exception {
        plugins.refresh();
        network.startIfEnabled();
        // Prefer a stable loopback port so module pages keep a stable top-level site
        // (third-party storage partitioning keys on it, which keeps web-client logins).
        try {
            serverSocket = new ServerSocket(45890, 50, InetAddress.getByName("127.0.0.1"));
        } catch (Exception e) {
            serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        }
        running = true;
        acceptThread = new Thread(() -> {
            while (running) {
                try {
                    final Socket socket = serverSocket.accept();
                    Thread t = new Thread(() -> handle(socket), "PadDeskServer");
                    t.start();
                } catch (Exception e) {
                    if (running) LogService.w(TAG, "accept failed: " + e.getMessage());
                }
            }
        }, "PadDeskServer");
        acceptThread.start();
        LogService.i(TAG, "core server started on 127.0.0.1:" + getPort());
    }

    public int getPort() {
        return serverSocket != null ? serverSocket.getLocalPort() : 0;
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
        synchronized (moduleServers) {
            for (ModuleServer server : moduleServers.values()) server.stop();
            moduleServers.clear();
        }
        synchronized (webProxies) {
            for (LanWebProxy proxy : webProxies.values()) proxy.stop();
            webProxies.clear();
        }
        try { plugins.unbindAll(); } catch (Exception ignored) {}
        try { network.stop(); } catch (Exception ignored) {}
        try { sensors.stop(); } catch (Exception ignored) {}
        try { display.closeAll(); } catch (Exception ignored) {}
        try { media.closeAll(); } catch (Exception ignored) {}
        streams.closeAll();
        LogService.i(TAG, "core server stopped");
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(5000);
            InputStream in = s.getInputStream();
            String requestLine = readLine(in);
            if (requestLine == null) return;
            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(), line.substring(colon + 1).trim());
                }
            }
            int contentLength = 0;
            try {
                contentLength = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            } catch (Exception ignored) {
            }
            if (contentLength < 0 || contentLength > 256 * 1024) {
                sendError(s, 413, "PAD-RUN-004", "request body too large", false, null);
                return;
            }
            byte[] body = new byte[contentLength];
            int off = 0;
            while (off < contentLength) {
                int n = in.read(body, off, contentLength - off);
                if (n < 0) break;
                off += n;
            }

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                sendText(s, 400, "text/plain; charset=utf-8", "Bad Request");
                return;
            }
            String method = parts[0];
            String rawTarget = parts[1];
            String path = rawTarget;
            String query = "";
            int q = rawTarget.indexOf('?');
            if (q >= 0) {
                path = rawTarget.substring(0, q);
                query = rawTarget.substring(q + 1);
            }
            path = URLDecoder.decode(path, "UTF-8");

            if ("/".equals(path) || "/index.html".equals(path)) {
                serveAsset(s, "shell/index.html", "text/html; charset=utf-8", true);
                return;
            }
            if ("/shell/config.js".equals(path)) {
                JSONObject cfg = new JSONObject();
                cfg.put("token", token);
                cfg.put("frameworkVersion", ModuleStore.FRAMEWORK_VERSION);
                cfg.put("apiLevel", ModuleStore.API_LEVEL);
                cfg.put("manifestSchemaVersion", ModuleStore.MANIFEST_SCHEMA_VERSION);
                String js = "window.__PADDESK_CONFIG__ = " + cfg.toString() + ";\n";
                sendBytes(s, 200, "application/javascript; charset=utf-8",
                        js.getBytes(StandardCharsets.UTF_8), true);
                return;
            }
            if (path.startsWith("/shell/")) {
                serveAsset(s, path.substring(1), mime(path), false);
                return;
            }
            if (path.startsWith("/api/")) {
                if (!token.equals(headers.getOrDefault("x-paddesk-token", ""))) {
                    sendError(s, 403, "PAD-PRM-001", "invalid framework token", false, null);
                    return;
                }
                handleApi(s, method, path, query, body);
                return;
            }
            if (path.startsWith("/modules/")) {
                sendError(s, 403, "PAD-PRM-001", "module files are served only from isolated module origins", false, null);
                return;
            }
            sendText(s, 404, "text/plain; charset=utf-8", "Not Found");
        } catch (Exception e) {
            LogService.w(TAG, "request failed: " + e.getMessage());
        }
    }

    private void handleApi(Socket socket, String method, String path, String query, byte[] body) throws Exception {
        switch (path) {
            case "/api/modules":
                if (!"GET".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                sendJson(socket, 200, ModuleStore.list(context));
                return;
            case "/api/status":
                if (!"GET".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                sendJson(socket, 200, statusJson());
                return;
            case "/api/open":
                if (!"GET".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                handleOpen(socket, query);
                return;
            case "/api/launch":
                handleLaunch(socket, query);
                return;
            case "/api/permissions":
                if (!"GET".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                JSONObject permRes = new JSONObject();
                permRes.put("granted", PermissionManager.snapshot(context));
                permRes.put("known", new JSONArray(Permissions.KNOWN));
                sendJson(socket, 200, permRes);
                return;
            case "/api/permissions/grant":
            case "/api/permissions/revoke":
                if (!"POST".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                handlePermissionChange(socket, path.endsWith("/grant"), body);
                return;
            case "/api/links":
                if (!"GET".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                JSONObject linkRes = new JSONObject();
                linkRes.put("ok", true);
                linkRes.put("grants", LinkStore.list(context));
                sendJson(socket, 200, linkRes);
                return;
            case "/api/links/grant":
            case "/api/links/revoke":
                if (!"POST".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                handleLinkChange(socket, path.endsWith("/grant"), body);
                return;
            case "/api/bridge":
                if (!"POST".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                handleBridge(socket, body);
                return;
            case "/api/diagnostics":
                if (!"GET".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                sendJson(socket, 200, diagnosticsJson());
                return;
            case "/api/logs":
                if (!"GET".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                JSONObject logs = new JSONObject();
                logs.put("ok", true);
                logs.put("lines", LogService.recent(150));
                sendJson(socket, 200, logs);
                return;
            case "/api/plugins":
                if (!"GET".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                plugins.refresh();
                JSONObject pluginRes = new JSONObject();
                pluginRes.put("ok", true);
                pluginRes.put("plugins", plugins.list());
                pluginRes.put("capabilities", plugins.capabilities());
                sendJson(socket, 200, pluginRes);
                return;
            case "/api/plugins/ack":
                if (!"POST".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                handlePluginAck(socket, body);
                return;
            case "/api/plugins/permissions":
                if (!"POST".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                handlePluginPermissions(socket, body);
                return;
            case "/api/system/permissions":
                if (!"POST".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                handleSystemPermissions(socket, body);
                return;
            case "/api/audit":
                if (!"GET".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                JSONObject audit = new JSONObject();
                audit.put("ok", true);
                audit.put("entries", AuditService.recent(context, 200));
                sendJson(socket, 200, audit);
                return;
            case "/api/module/close":
                if (!"POST".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                handleModuleClose(socket, body);
                return;
            case "/api/display/settings": {
                if ("GET".equals(method)) {
                    sendJson(socket, 200, display.settingsGet());
                } else if ("POST".equals(method)) {
                    JSONObject req = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
                    sendJson(socket, 200, display.settingsSet(req));
                } else {
                    sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null);
                }
                return;
            }
            case "/api/display/write-settings":
                if (!"POST".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                sendJson(socket, 200, display.openWriteSettings());
                return;
            case "/api/display/idle":
                if (!"GET".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                sendJson(socket, 200, display.idleInfo());
                return;
            case "/api/network":
                if (!"GET".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                sendJson(socket, 200, network.status());
                return;
            case "/api/network/enable":
            case "/api/network/settings":
            case "/api/network/pair/window":
            case "/api/network/pair/confirm":
            case "/api/network/pair/start":
            case "/api/network/pair/prove":
            case "/api/network/peer/revoke":
            case "/api/network/peer/connect":
            case "/api/network/peer/disconnect":
            case "/api/network/rpc":
            case "/api/network/discover":
            case "/api/network/stream/open":
            case "/api/network/stream/send":
            case "/api/network/stream/read":
            case "/api/network/stream/close":
            case "/api/network/streams":
                if (!"POST".equals(method) && !"GET".equals(method)) { sendError(socket, 405, "PAD-RUN-004", "method not allowed", false, null); return; }
                handleNetworkApi(socket, path, body);
                return;
            default:
                sendError(socket, 404, "PAD-RUN-004", "unknown api: " + path, false, null);
        }
    }

    private JSONObject statusJson() throws Exception {
        JSONObject status = new JSONObject();
        status.put("name", "PadDesk");
        status.put("version", ModuleStore.FRAMEWORK_VERSION);
        status.put("frameworkVersion", ModuleStore.FRAMEWORK_VERSION);
        status.put("apiLevel", ModuleStore.API_LEVEL);
        status.put("manifestSchemaVersion", ModuleStore.MANIFEST_SCHEMA_VERSION);
        status.put("engine", "GeckoView 131");
        status.put("modulesDir", ModuleStore.modulesDir().getAbsolutePath());
        status.put("port", getPort());
        return status;
    }

    private JSONObject diagnosticsJson() throws Exception {
        JSONObject diag = statusJson();
        diag.put("uptimeMs", System.currentTimeMillis() - STARTED_AT);
        diag.put("permissions", PermissionManager.snapshot(context));
        JSONObject wake = WakeWordService.status();
        if (wake.has("result")) diag.put("wakeword", wake.optJSONObject("result"));
        android.app.ActivityManager am = (android.app.ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        Runtime rt = Runtime.getRuntime();
        JSONObject mem = new JSONObject();
        mem.put("totalMB", mi.totalMem / (1024 * 1024));
        mem.put("availMB", mi.availMem / (1024 * 1024));
        mem.put("heapUsedMB", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024));
        mem.put("heapMaxMB", rt.maxMemory() / (1024 * 1024));
        diag.put("memory", mem);
        JSONArray servers = new JSONArray();
        synchronized (moduleServers) {
            for (Map.Entry<String, ModuleServer> e : moduleServers.entrySet()) {
                JSONObject s = new JSONObject();
                s.put("id", e.getKey());
                s.put("origin", e.getValue().getOrigin());
                servers.put(s);
            }
        }
        diag.put("moduleServers", servers);
        diag.put("modules", ModuleStore.list(context));
        diag.put("plugins", plugins.list());
        diag.put("capabilities", plugins.capabilities());
        diag.put("sensors", sensors.availability(null).optJSONObject("result"));
        diag.put("network", network.status());
        diag.put("audit", AuditService.recent(context, 60));
        diag.put("logs", LogService.recent(80));
        return diag;
    }

    private void handlePluginAck(Socket socket, byte[] body) throws Exception {
        JSONObject req = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
        String pkg = req.optString("package", "");
        boolean allow = req.optBoolean("allow", false);
        JSONObject res = plugins.acknowledge(pkg, allow);
        if (res.has("error")) {
            JSONObject err = res.getJSONObject("error");
            sendError(socket, 404, err.optString("code", "PAD-PKG-001"), err.optString("message", "plugin error"),
                    err.optBoolean("retryable", false), err.optJSONObject("details"));
            return;
        }
        sendJson(socket, 200, res);
    }

    private void handlePluginPermissions(Socket socket, byte[] body) throws Exception {
        JSONObject req = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
        String pkg = req.optString("package", "");
        if (pkg.isEmpty()) {
            sendError(socket, 400, "PAD-PKG-001", "package is required", false, null);
            return;
        }
        sendJson(socket, 200, plugins.openPermissionSettings(pkg));
    }

    private void handleModuleClose(Socket socket, byte[] body) throws Exception {
        JSONObject req = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
        String moduleId = req.optString("moduleId", "");
        if (!moduleId.isEmpty()) {
            sensors.closeModule(moduleId);
            display.closeModule(moduleId);
            media.closeModule(moduleId);
            streams.closeModule(moduleId);
            events.clearModule(moduleId);
            AuditService.record(context, moduleId, "module.close", null);
        }
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("moduleId", moduleId);
        sendJson(socket, 200, res);
    }

    private void handleNetworkApi(Socket socket, String path, byte[] body) throws Exception {
        JSONObject req = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
        JSONObject res;
        switch (path) {
            case "/api/network/discover":
                res = network.discoverNow();
                break;
            case "/api/network/enable":
                res = network.setEnabled(req.optBoolean("enabled", true));
                break;
            case "/api/network/settings": {
                if (req.has("name")) {
                    JSONObject r = network.setDeviceName(req.optString("name", ""));
                    if (!r.optBoolean("ok", false)) { sendJson(socket, 200, r); return; }
                }
                if (req.has("compatPlaintext")) {
                    JSONObject r = network.setCompatPlaintext(req.optBoolean("compatPlaintext", false));
                    if (!r.optBoolean("ok", false)) { sendJson(socket, 200, r); return; }
                }
                res = new JSONObject();
                res.put("ok", true);
                res.put("result", network.status());
                break;
            }
            case "/api/network/pair/window": {
                String action = req.optString("action", "open");
                res = "close".equals(action) ? network.closePairingWindow()
                        : network.openPairingWindow(req.optLong("ms", NetworkService.PAIRING_WINDOW_MS));
                break;
            }
            case "/api/network/pair/confirm":
                res = network.confirmPair(req.optString("pairId", ""), req.optBoolean("allow", false));
                break;
            case "/api/network/pair/start":
                res = network.pairStart(req.optString("host", ""), req.optInt("port", 0));
                break;
            case "/api/network/pair/prove":
                res = network.pairProve(req.optString("pairId", ""), req.optString("pin", ""));
                break;
            case "/api/network/peer/revoke":
                res = network.revokePeer(req.optString("peerId", ""));
                break;
            case "/api/network/peer/connect":
                res = network.connectPeer(req.optString("peerId", ""));
                break;
            case "/api/network/peer/disconnect":
                res = network.disconnectPeer(req.optString("peerId", ""));
                break;
            case "/api/network/rpc":
                res = network.callPeer(req.optString("peerId", ""), req.optString("method", ""),
                        req.optJSONObject("params"), req.optLong("timeoutMs", 10000L));
                break;
            case "/api/network/stream/open":
                res = network.openStream(req.optString("peerId", ""), req.optString("kind", "file"),
                        req.optJSONObject("params"));
                break;
            case "/api/network/stream/send": {
                String b64 = req.optString("data", "");
                byte[] data = b64.isEmpty() ? new byte[0] : NetCrypto.unb64(b64);
                res = network.sendStreamFrame(req.optString("streamId", ""), data, req.optInt("flags", 0));
                break;
            }
            case "/api/network/stream/read":
                res = network.readStream(req.optString("streamId", ""));
                break;
            case "/api/network/stream/close":
                res = network.closeStream(req.optString("streamId", ""));
                break;
            case "/api/network/streams":
                res = network.streamStatus();
                break;
            default:
                res = new JSONObject();
                res.put("ok", false);
                res.put("error", errorObject("PAD-RUN-004", "unknown network api", false));
        }
        sendJson(socket, 200, res);
    }

    private void handleSystemPermissions(Socket socket, byte[] body) throws Exception {
        JSONObject req = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
        JSONArray names = req.optJSONArray("permissions");
        if (names == null) names = new JSONArray();
        Map<String, String[]> shortToAndroid = new LinkedHashMap<>();
        shortToAndroid.put("camera", new String[]{Manifest.permission.CAMERA});
        shortToAndroid.put("microphone", new String[]{Manifest.permission.RECORD_AUDIO});
        shortToAndroid.put("storage", new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE});
        shortToAndroid.put("location", new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION});
        Map<String, Boolean> status = new LinkedHashMap<>();
        List<String> missingOwner = new ArrayList<>();
        List<String> missingAndroid = new ArrayList<>();
        for (int i = 0; i < names.length(); i++) {
            String shortName = names.optString(i, "");
            String[] androidPerms = shortToAndroid.get(shortName);
            if (androidPerms == null) continue;
            boolean allGranted = true;
            for (String androidPerm : androidPerms) {
                boolean granted = android.os.Build.VERSION.SDK_INT < 23
                        || context.checkSelfPermission(androidPerm) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                if (!granted) {
                    allGranted = false;
                    missingOwner.add(shortName);
                    missingAndroid.add(androidPerm);
                }
            }
            status.put(shortName, allGranted);
        }
        if (!missingAndroid.isEmpty()) {
            MainActivity activity = DisplayService.getActivity();
            if (activity == null) {
                JSONObject res = new JSONObject();
                res.put("ok", false);
                JSONObject err = errorObject("PAD-SYS-002", "no foreground activity to request permissions", true);
                res.put("error", err);
                sendJson(socket, 200, res);
                return;
            }
            int[] results = activity.requestRuntimePermissionsBlocking(missingAndroid.toArray(new String[0]));
            Map<String, Boolean> requested = new LinkedHashMap<>();
            for (int i = 0; i < missingOwner.size(); i++) {
                boolean granted = i < results.length
                        && results[i] == android.content.pm.PackageManager.PERMISSION_GRANTED;
                String owner = missingOwner.get(i);
                Boolean prev = requested.get(owner);
                requested.put(owner, prev == null ? granted : (prev && granted));
            }
            for (Map.Entry<String, Boolean> e : requested.entrySet()) {
                status.put(e.getKey(), e.getValue());
                AuditService.record(context, "user", e.getValue() ? "system.permission.grant" : "system.permission.deny",
                        new JSONObject().put("permission", e.getKey()));
            }
        }
        JSONObject grantedMap = new JSONObject();
        for (Map.Entry<String, Boolean> e : status.entrySet()) grantedMap.put(e.getKey(), e.getValue());
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("granted", grantedMap);
        sendJson(socket, 200, res);
    }

    private void handleOpen(Socket socket, String query) throws Exception {
        String id = queryParam(query, "id");
        JSONObject item = ModuleStore.find(context, id);
        if (item == null) {
            sendError(socket, 404, "PAD-MOD-004", "module not found", false, null);
            return;
        }
        if (!item.optBoolean("compatible", true)) {
            sendError(socket, 400, "PAD-MOD-003", item.optString("reason", "incompatible module"), false, null);
            return;
        }
        if (!item.optBoolean("runtimeSupported", false) || !"web".equals(item.optString("type"))) {
            sendError(socket, 400, "PAD-MOD-009", "module type not enabled", false, null);
            return;
        }
        if (!item.optBoolean("installed", false)) {
            sendError(socket, 404, "PAD-MOD-004", "module entry missing", false, null);
            return;
        }
        String mode = queryParam(query, "mode");
        if (mode.isEmpty()) mode = "fullscreen";
        if (!"fullscreen".equals(mode) && !"widget".equals(mode) && !"service".equals(mode)) {
            sendError(socket, 400, "PAD-MOD-002", "invalid open mode: " + mode, false, null);
            return;
        }
        if ("widget".equals(mode)) {
            JSONObject ui = item.optJSONObject("ui");
            if (ui == null || !"widget".equals(ui.optString("defaultMode", ""))) {
                sendError(socket, 400, "PAD-MOD-010", "module does not declare widget mode", false, null);
                return;
            }
        }
        if ("service".equals(mode)) {
            JSONArray provides = item.optJSONArray("provides");
            if (provides == null || provides.length() == 0) {
                sendError(socket, 400, "PAD-MOD-002", "module does not provide services", false, null);
                return;
            }
        }
        String dir = item.optString("dir");
        String entry = item.optString("entry", "index.html");
        File root = new File(ModuleStore.modulesDir(), dir);
        ModuleServer server;
        synchronized (moduleServers) {
            server = moduleServers.get(dir);
            if (server == null) {
                server = new ModuleServer(context, root, entry);
                server.start();
                moduleServers.put(dir, server);
            }
        }
        LogService.i(TAG, "open module " + id + " mode=" + mode + " origin=" + server.getOrigin());
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("url", server.getEntryUrl());
        res.put("origin", server.getOrigin());
        res.put("moduleId", id);
        res.put("mode", mode);
        sendJson(socket, 200, res);
    }

    private void handleLaunch(Socket socket, String query) throws Exception {
        String pkg = queryParam(query, "pkg");
        String moduleId = queryParam(query, "moduleId");
        JSONObject item = ModuleStore.find(context, moduleId);
        if (item == null) {
            sendError(socket, 404, "PAD-MOD-004", "module not found", false, null);
            return;
        }
        if (!"app".equals(item.optString("type"))) {
            sendError(socket, 400, "PAD-MOD-009", "only app modules can launch packages", false, null);
            return;
        }
        if (pkg == null || !pkg.equals(item.optString("package"))) {
            sendError(socket, 403, "PAD-PRM-001", "package not declared by module", false, null);
            return;
        }
        JSONObject permErr = checkPermission(item, moduleId, "core.apps.launch");
        if (permErr != null) {
            sendError(socket, 403, permErr.optString("code"), permErr.optString("message"),
                    permErr.optBoolean("retryable", false), permErr.optJSONObject("details"));
            return;
        }
        final boolean[] ok = {false};
        final String[] err = {""};
        CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Intent intent = context.getPackageManager().getLaunchIntentForPackage(pkg);
                if (intent == null) {
                    err[0] = "not installed";
                } else {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(intent);
                    ok[0] = true;
                }
            } catch (Exception e) {
                err[0] = e.getMessage() == null ? "launch failed" : e.getMessage();
            } finally {
                latch.countDown();
            }
        });
        latch.await(3, TimeUnit.SECONDS);
        if (ok[0]) {
            LogService.i(TAG, "launch app " + pkg + " for " + moduleId);
            JSONObject res = new JSONObject();
            res.put("ok", true);
            sendJson(socket, 200, res);
        } else {
            sendError(socket, 500, "PAD-SYS-002", err[0].isEmpty() ? "launch timeout" : err[0], true, null);
        }
    }

    private void handlePermissionChange(Socket socket, boolean grant, byte[] body) throws Exception {
        JSONObject req = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
        String moduleId = req.optString("moduleId", "");
        String permission = req.optString("permission", "");
        JSONObject item = ModuleStore.find(context, moduleId);
        if (item == null) {
            sendError(socket, 404, "PAD-MOD-004", "module not found", false, null);
            return;
        }
        if (!Permissions.isKnown(permission)) {
            sendError(socket, 400, "PAD-PRM-004", "unknown permission: " + permission, false, null);
            return;
        }
        if (!manifestHasPermission(item, permission)) {
            sendError(socket, 403, "PAD-PRM-001", "module did not declare permission", false, null);
            return;
        }
        if (grant) PermissionManager.grant(context, moduleId, permission);
        else PermissionManager.revoke(context, moduleId, permission);
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("moduleId", moduleId);
        res.put("permission", permission);
        res.put("granted", grant);
        sendJson(socket, 200, res);
    }

    private void handleLinkChange(Socket socket, boolean grant, byte[] body) throws Exception {
        JSONObject req = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
        String callerId = req.optString("callerId", "");
        String providerId = req.optString("providerId", "");
        JSONObject caller = ModuleStore.find(context, callerId);
        JSONObject provider = ModuleStore.find(context, providerId);
        if (caller == null || provider == null) {
            sendError(socket, 404, "PAD-MOD-004", "module not found", false, null);
            return;
        }
        JSONObject res = new JSONObject();
        if (grant) {
            String method = req.optString("method", "manual");
            if (!"manual".equals(method) && !"voice".equals(method)) method = "manual";
            JSONObject g = LinkStore.grant(context, callerId, providerId, method);
            AuditService.record(context, "user", "module.link.grant", new JSONObject()
                    .put("caller", callerId).put("provider", providerId).put("method", method));
            res.put("ok", true);
            res.put("grant", g);
        } else {
            boolean removed = LinkStore.revoke(context, callerId, providerId);
            AuditService.record(context, "user", "module.link.revoke", new JSONObject()
                    .put("caller", callerId).put("provider", providerId).put("removed", removed));
            res.put("ok", true);
            res.put("removed", removed);
        }
        sendJson(socket, 200, res);
    }

    private JSONArray capabilityCatalog(String callerId) throws Exception {
        JSONArray out = new JSONArray();
        JSONArray modules = ModuleStore.list(context);
        for (int i = 0; i < modules.length(); i++) {
            JSONObject m = modules.optJSONObject(i);
            if (m == null) continue;
            if (!m.optBoolean("installed", false) || !m.optBoolean("compatible", true) || !m.optBoolean("runtimeSupported", false)) continue;
            if (!"web".equals(m.optString("type", ""))) continue;
            String mid = m.optString("id", "");
            if (mid.isEmpty() || mid.equals(callerId)) continue;
            JSONArray provides = m.optJSONArray("provides");
            if (provides == null) continue;
            for (int j = 0; j < provides.length(); j++) {
                JSONObject cap = provides.optJSONObject(j);
                if (cap == null || !cap.optBoolean("linkable", true)) continue;
                JSONObject mod = new JSONObject();
                mod.put("id", mid);
                mod.put("name", m.optString("name", mid));
                mod.put("version", m.optString("version", ""));
                mod.put("icon", m.optString("icon", ""));
                mod.put("accent", m.optString("accent", ""));
                JSONObject entry = new JSONObject();
                entry.put("module", mod);
                entry.put("capability", cap);
                entry.put("linked", LinkStore.has(context, callerId, mid));
                out.put(entry);
            }
        }
        return out;
    }

    private void handleBridge(Socket socket, byte[] body) throws Exception {
        JSONObject req = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
        String moduleId = req.optString("moduleId", "");
        String method = req.optString("method", "");
        JSONObject params = req.optJSONObject("params");
        if (params == null) params = new JSONObject();
        JSONObject item = ModuleStore.find(context, moduleId);
        if (item == null) {
            sendBridgeError(socket, "PAD-MOD-004", "module not found", false, null);
            return;
        }

        if ("module.info".equals(method)) {
            JSONObject info = new JSONObject();
            info.put("id", item.optString("id"));
            info.put("name", item.optString("name"));
            info.put("version", item.optString("version"));
            info.put("type", item.optString("type"));
            info.put("permissions", item.optJSONArray("permissions"));
            info.put("compatible", item.optBoolean("compatible", true));
            info.put("runtimeSupported", item.optBoolean("runtimeSupported", false));
            sendBridgeOk(socket, info);
            return;
        }

        if ("config.get".equals(method) || "storage.get".equals(method)) {
            String perm = "storage.get".equals(method) ? "core.storage.module" : "core.config.read";
            JSONObject err = checkPermission(item, moduleId, perm);
            if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
            JSONObject config = ConfigStore.getModuleConfig(context, moduleId);
            String key = params.optString("key", "");
            JSONObject res = new JSONObject();
            if (key.isEmpty()) {
                res.put("value", config);
            } else {
                res.put("key", key);
                res.put("value", config.has(key) ? config.get(key) : JSONObject.NULL);
            }
            sendBridgeOk(socket, res);
            return;
        }

        if ("config.set".equals(method) || "storage.set".equals(method)) {
            String perm = "storage.set".equals(method) ? "core.storage.module" : "core.config.write";
            JSONObject err = checkPermission(item, moduleId, perm);
            if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
            String key = params.optString("key", "");
            if (key.isEmpty()) {
                sendBridgeError(socket, "PAD-RUN-004", "key is required", false, null);
                return;
            }
            JSONObject config = ConfigStore.getModuleConfig(context, moduleId);
            Object value = params.has("value") ? params.opt("value") : JSONObject.NULL;
            config.put(key, value == null ? JSONObject.NULL : value);
            ConfigStore.setModuleConfig(context, moduleId, config);
            JSONObject res = new JSONObject();
            res.put("saved", true);
            res.put("key", key);
            sendBridgeOk(socket, res);
            return;
        }

        if ("capabilities.list".equals(method) || "capabilities.describe".equals(method)) {
            JSONObject err = checkPermission(item, moduleId, "core.module.link");
            if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
            JSONArray catalog = capabilityCatalog(moduleId);
            if ("capabilities.list".equals(method)) {
                sendBridgeOk(socket, catalog);
                return;
            }
            String capId = params.optString("id", "");
            if (capId.isEmpty()) {
                sendBridgeError(socket, "PAD-CAP-001", "capability id is required", false, null);
                return;
            }
            for (int i = 0; i < catalog.length(); i++) {
                JSONObject entry = catalog.optJSONObject(i);
                JSONObject cap = entry == null ? null : entry.optJSONObject("capability");
                if (cap != null && capId.equals(cap.optString("id", ""))) {
                    sendBridgeOk(socket, entry);
                    return;
                }
            }
            sendBridgeError(socket, "PAD-CAP-001", "capability not found: " + capId, false, null);
            return;
        }

        if ("capability.invoke".equals(method)) {
            String capability = params.optString("capability", "");
            JSONObject args = params.optJSONObject("args");
            if (args == null) args = new JSONObject();
            if ("core.diag.ping".equals(capability)) {
                JSONObject err = checkPermission(item, moduleId, "core.diag.read");
                if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
                JSONObject res = new JSONObject();
                res.put("pong", true);
                res.put("moduleId", moduleId);
                res.put("ts", System.currentTimeMillis());
                sendBridgeOk(socket, res);
                return;
            }
            if (capability.startsWith("sensors.")) {
                JSONObject err = checkPermission(item, moduleId, "core.sensors.device");
                if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
                JSONObject res;
                switch (capability) {
                    case "sensors.availability":
                        res = sensors.availability(args.optJSONArray("types"));
                        break;
                    case "sensors.subscribe":
                        res = sensors.subscribe(moduleId, args);
                        break;
                    case "sensors.unsubscribe":
                        res = sensors.unsubscribe(moduleId, args);
                        break;
                    case "sensors.read":
                        res = sensors.read(moduleId, args);
                        break;
                    default:
                        sendBridgeError(socket, "PAD-CAP-001", "unknown capability: " + capability, false, null);
                        return;
                }
                sendServiceResult(socket, moduleId, capability, res);
                return;
            }
            if (capability.startsWith("display.brightness.")) {
                JSONObject err = checkPermission(item, moduleId, "core.display.brightness");
                if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
                if ("display.brightness.get".equals(capability)) {
                    sendServiceResult(socket, moduleId, capability, display.brightnessGet(moduleId, args));
                    return;
                }
                if ("display.brightness.set".equals(capability)) {
                    if ("system".equals(args.optString("scope", "window"))) {
                        JSONObject err2 = checkPermission(item, moduleId, "core.system.settings");
                        if (err2 != null) { sendBridgeError(socket, err2.optString("code"), err2.optString("message"), err2.optBoolean("retryable"), err2.optJSONObject("details")); return; }
                    }
                    sendServiceResult(socket, moduleId, capability, display.brightnessSet(moduleId, args));
                    return;
                }
                sendBridgeError(socket, "PAD-CAP-001", "unknown capability: " + capability, false, null);
                return;
            }
            if ("display.capture.start".equals(capability) || "display.capture.stop".equals(capability)) {
                JSONObject err = checkPermission(item, moduleId, "core.display.capture");
                if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
                JSONObject res = "display.capture.start".equals(capability)
                        ? display.captureStart(moduleId, args) : display.captureStop(moduleId, args);
                sendServiceResult(socket, moduleId, capability, res);
                return;
            }
            if (capability.startsWith("media.")) {
                String perm = null;
                if (capability.startsWith("media.microphone.")) perm = "core.media.microphone";
                else if (capability.startsWith("media.camera.")) perm = "core.media.camera";
                else if (capability.startsWith("media.playback.")) perm = "core.media.playback";
                else if (capability.startsWith("media.record.")) perm = "core.media.record";
                else if (capability.startsWith("media.encode.")) perm = "core.media.encode";
                else if (capability.startsWith("media.volume.")) perm = "core.media.volume";
                else if (capability.startsWith("media.tts.")) perm = "core.media.playback";
                if (perm == null) {
                    sendBridgeError(socket, "PAD-CAP-001", "unknown capability: " + capability, false, null);
                    return;
                }
                JSONObject err = checkPermission(item, moduleId, perm);
                if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
                JSONObject res;
                switch (capability) {
                    case "media.microphone.start": res = media.microphoneStart(moduleId, args); break;
                    case "media.microphone.stop": res = media.microphoneStop(moduleId, args); break;
                    case "media.camera.open": res = media.cameraOpen(moduleId, args); break;
                    case "media.camera.close": res = media.cameraClose(moduleId, args); break;
                    case "media.camera.snapshot": res = media.cameraSnapshot(moduleId, args); break;
                    case "media.playback.start": res = media.playbackStart(moduleId, args); break;
                    case "media.playback.stop": res = media.playbackStop(moduleId, args); break;
                    case "media.playback.pause": res = media.playbackPause(moduleId, args); break;
                    case "media.playback.resume": res = media.playbackResume(moduleId, args); break;
                    case "media.playback.status": res = media.playbackStatus(moduleId, args); break;
                    case "media.volume.get": res = media.volumeGet(args); break;
                    case "media.volume.set": res = media.volumeSet(args); break;
                    case "media.tts.speak": res = media.ttsSpeak(args); break;
                    case "media.tts.stop": res = media.ttsStop(); break;
                    case "media.record.start": res = media.recordStart(moduleId, args); break;
                    case "media.record.stop": res = media.recordStop(moduleId, args); break;
                    case "media.encode.info": res = media.encodeInfo(args); break;
                    default:
                        sendBridgeError(socket, "PAD-CAP-001", "unknown capability: " + capability, false, null);
                        return;
                }
                sendServiceResult(socket, moduleId, capability, res);
                return;
            }
            if (capability.startsWith("network.")) {
                String perm = "core.net.lan";
                if ("network.discover".equals(capability)) perm = "core.net.discovery";
                else if (capability.startsWith("network.pair.")) perm = "core.net.pair";
                else if (capability.startsWith("network.stream.")) perm = "core.bridge.stream";
                else if ("network.rpc".equals(capability)) perm = "core.bridge.session";
                JSONObject err = checkPermission(item, moduleId, perm);
                if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
                if ("network.rpc".equals(capability)) {
                    JSONObject err2 = checkPermission(item, moduleId, "core.net.lan");
                    if (err2 != null) { sendBridgeError(socket, err2.optString("code"), err2.optString("message"), err2.optBoolean("retryable"), err2.optJSONObject("details")); return; }
                }
                JSONObject res;
                switch (capability) {
                    case "network.status":
                    case "network.peers": {
                        res = new JSONObject();
                        res.put("ok", true);
                        res.put("result", network.status());
                        break;
                    }
                    case "network.discover":
                        res = network.discoverNow();
                        break;
                    case "network.pair.start":
                        res = network.pairStart(args.optString("host", ""), args.optInt("port", 0));
                        break;
                    case "network.pair.prove":
                        res = network.pairProve(args.optString("pairId", ""), args.optString("pin", ""));
                        break;
                    case "network.rpc":
                        res = network.callPeer(args.optString("peerId", ""), args.optString("method", ""),
                                args.optJSONObject("params"), args.optLong("timeoutMs", 10000L));
                        break;
                    case "network.stream.open":
                        res = network.openStream(args.optString("peerId", ""), args.optString("kind", "file"),
                                args.optJSONObject("params"));
                        break;
                    case "network.stream.send": {
                        String b64 = args.optString("data", "");
                        byte[] data = b64.isEmpty() ? new byte[0] : NetCrypto.unb64(b64);
                        res = network.sendStreamFrame(args.optString("streamId", ""), data, args.optInt("flags", 0));
                        break;
                    }
                    case "network.stream.read":
                        res = network.readStream(args.optString("streamId", ""));
                        break;
                    case "network.stream.close":
                        res = network.closeStream(args.optString("streamId", ""));
                        break;
                    case "network.streams":
                        res = network.streamStatus();
                        break;
                    case "network.webproxy.open":
                        res = openWebProxy(item, moduleId, args.optString("url", ""));
                        break;
                    default:
                        sendBridgeError(socket, "PAD-CAP-001", "unknown capability: " + capability, false, null);
                        return;
                }
                sendServiceResult(socket, moduleId, capability, res);
                return;
            }
            if (capability.startsWith("system.")) {
                String perm;
                if (capability.startsWith("system.http.")) perm = "core.net.internet";
                else if (capability.startsWith("system.device.")) perm = "core.sensors.device";
                else if (capability.startsWith("system.browser.")) perm = "core.system.browser";
                else if (capability.startsWith("system.alarm.")) perm = "core.system.alarm";
                else if (capability.startsWith("system.location.")) perm = "core.sensors.location";
                else {
                    sendBridgeError(socket, "PAD-CAP-001", "unknown capability: " + capability, false, null);
                    return;
                }
                JSONObject err = checkPermission(item, moduleId, perm);
                if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
                JSONObject res;
                switch (capability) {
                    case "system.http.request": res = system.httpRequest(args); break;
                    case "system.device.status": res = system.deviceStatus(); break;
                    case "system.browser.open": res = system.browserOpen(args); break;
                    case "system.alarm.set": res = system.alarmSet(args); break;
                    case "system.alarm.cancel": res = system.alarmCancel(args); break;
                    case "system.alarm.list": res = system.alarmList(); break;
                    case "system.location.get": res = system.locationGet(args); break;
                    default:
                        sendBridgeError(socket, "PAD-CAP-001", "unknown capability: " + capability, false, null);
                        return;
                }
                sendServiceResult(socket, moduleId, capability, res);
                return;
            }
            if (capability.startsWith("voice.wakeword.")) {
                JSONObject err = checkPermission(item, moduleId, "core.voice.wakeword");
                if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
                JSONObject res;
                switch (capability) {
                    case "voice.wakeword.start":
                        res = WakeWordService.start(context, args);
                        break;
                    case "voice.wakeword.stop":
                        res = WakeWordService.stop(context);
                        break;
                    case "voice.wakeword.resume":
                        res = WakeWordService.resume();
                        break;
                    case "voice.wakeword.status":
                        res = WakeWordService.status();
                        break;
                    default:
                        sendBridgeError(socket, "PAD-CAP-001", "unknown capability: " + capability, false, null);
                        return;
                }
                sendServiceResult(socket, moduleId, capability, res);
                return;
            }
            if (plugins.hasCapability(capability)) {
                JSONArray required = plugins.requiredPermissions(capability);
                for (int i = 0; i < required.length(); i++) {
                    JSONObject err = checkPermission(item, moduleId, required.optString(i));
                    if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
                }
                JSONObject res = plugins.invoke(moduleId, capability, args);
                if (res.optBoolean("ok", false)) {
                    sendBridgeOk(socket, res.opt("result"));
                } else {
                    JSONObject err = res.optJSONObject("error");
                    sendBridgeError(socket, err != null ? err.optString("code", "PAD-CAP-003") : "PAD-CAP-003",
                            err != null ? err.optString("message", "plugin call failed") : "plugin call failed",
                            err != null && err.optBoolean("retryable", false),
                            err != null ? err.optJSONObject("details") : null);
                }
                return;
            }
            sendBridgeError(socket, "PAD-CAP-001", "capability not available: " + capability, false, null);
            return;
        }

        if ("events.subscribe".equals(method)) {
            JSONObject err = checkPermission(item, moduleId, "core.events.subscribe");
            if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
            String topic = params.optString("topic", "");
            if (topic.isEmpty()) { sendBridgeError(socket, "PAD-RUN-004", "topic is required", false, null); return; }
            events.subscribe(moduleId, topic);
            JSONObject res = new JSONObject();
            res.put("subscribed", true);
            res.put("topic", topic);
            sendBridgeOk(socket, res);
            return;
        }

        if ("events.unsubscribe".equals(method)) {
            JSONObject err = checkPermission(item, moduleId, "core.events.subscribe");
            if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
            String topic = params.optString("topic", "");
            events.unsubscribe(moduleId, topic);
            JSONObject res = new JSONObject();
            res.put("unsubscribed", true);
            res.put("topic", topic);
            sendBridgeOk(socket, res);
            return;
        }

        if ("events.poll".equals(method)) {
            JSONObject err = checkPermission(item, moduleId, "core.events.subscribe");
            if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
            JSONObject res = new JSONObject();
            res.put("events", events.poll(moduleId));
            sendBridgeOk(socket, res);
            return;
        }

        if ("events.publish".equals(method)) {
            JSONObject err = checkPermission(item, moduleId, "core.events.publish");
            if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
            String topic = params.optString("topic", "");
            if (topic.isEmpty()) { sendBridgeError(socket, "PAD-RUN-004", "topic is required", false, null); return; }
            JSONObject payload = params.optJSONObject("payload");
            events.publish(moduleId, topic, payload == null ? new JSONObject() : payload);
            LogService.i("EventBus", moduleId + " -> " + topic);
            JSONObject res = new JSONObject();
            res.put("published", true);
            res.put("topic", topic);
            sendBridgeOk(socket, res);
            return;
        }

        if ("stream.read".equals(method)) {
            JSONObject err = checkPermission(item, moduleId, "core.bridge.stream");
            if (err != null) { sendBridgeError(socket, err.optString("code"), err.optString("message"), err.optBoolean("retryable"), err.optJSONObject("details")); return; }
            String streamId = params.optString("streamId", "");
            JSONObject chunk = streams.read(moduleId, streamId);
            if (chunk == null) {
                sendBridgeError(socket, "PAD-CAP-001", "unknown stream: " + streamId, false, null);
                return;
            }
            sendBridgeOk(socket, chunk);
            return;
        }

        sendBridgeError(socket, "PAD-RUN-004", "unknown bridge method: " + method, false, null);
    }

    private void sendServiceResult(Socket socket, String moduleId, String capability, JSONObject res) throws Exception {
        if (res == null) {
            sendBridgeError(socket, "PAD-RUN-004", "empty service result", false, null);
            return;
        }
        if (res.optBoolean("ok", true)) {
            try {
                AuditService.record(context, moduleId, "capability.invoke", new JSONObject().put("capability", capability));
            } catch (Exception ignored) {
            }
            sendBridgeOk(socket, res.opt("result"));
        } else {
            JSONObject err = res.optJSONObject("error");
            sendBridgeError(socket,
                    err != null ? err.optString("code", "PAD-RUN-004") : "PAD-RUN-004",
                    err != null ? err.optString("message", "capability failed") : "capability failed",
                    err != null && err.optBoolean("retryable", false),
                    err != null ? err.optJSONObject("details") : null);
        }
    }


    private JSONObject openWebProxy(JSONObject item, String moduleId, String rawUrl) throws Exception {
        String host;
        int port;
        try {
            String u = rawUrl == null ? "" : rawUrl.trim();
            if (!u.contains("://")) u = "http://" + u;
            java.net.URL url = new java.net.URL(u);
            if (!"http".equalsIgnoreCase(url.getProtocol())) {
                JSONObject bad = new JSONObject();
                bad.put("ok", false);
                bad.put("error", errorObject("PAD-NET-006", "proxy only supports http upstream", false));
                return bad;
            }
            host = url.getHost();
            port = url.getPort() > 0 ? url.getPort() : 80;
        } catch (Exception e) {
            JSONObject bad = new JSONObject();
            bad.put("ok", false);
            bad.put("error", errorObject("PAD-NET-006", "invalid target url", false));
            return bad;
        }
        if (host == null || host.isEmpty() || !networkAllowed(item, host, port)) {
            JSONObject bad = new JSONObject();
            bad.put("ok", false);
            bad.put("error", errorObject("PAD-NET-006", "target not allowed by manifest network whitelist", false));
            return bad;
        }
        LanWebProxy proxy;
        synchronized (webProxies) {
            proxy = webProxies.get(moduleId);
            if (proxy == null) {
                proxy = new LanWebProxy(moduleId, host, port);
                proxy.start();
                webProxies.put(moduleId, proxy);
            } else {
                proxy.setTarget(host, port);
            }
        }
        JSONObject inner = new JSONObject();
        inner.put("url", proxy.getOrigin() + "/");
        inner.put("target", "http://" + host + ":" + port);
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("result", inner);
        AuditService.record(context, moduleId, "network.webproxy.open",
                new JSONObject().put("host", host).put("port", port));
        return out;
    }

    private static boolean networkAllowed(JSONObject item, String host, int port) {
        if (!manifestHasPermission(item, "core.net.lan")) return false;
        JSONObject net = item.optJSONObject("network");
        if (net == null || !net.optBoolean("allowLan", false)) return false;
        JSONArray hosts = net.optJSONArray("hosts");
        if (hosts != null && hosts.length() > 0) {
            boolean match = false;
            for (int i = 0; i < hosts.length(); i++) {
                String h = hosts.optString(i, "").trim();
                if ("*".equals(h) || h.equalsIgnoreCase(host)) { match = true; break; }
            }
            if (!match) return false;
        }
        JSONArray ports = net.optJSONArray("ports");
        if (ports != null && ports.length() > 0) {
            boolean match = false;
            for (int i = 0; i < ports.length(); i++) {
                if (ports.optInt(i, 0) == port) { match = true; break; }
            }
            if (!match) return false;
        }
        return true;
    }

    private JSONObject checkPermission(JSONObject item, String moduleId, String permission) throws Exception {
        if (!manifestHasPermission(item, permission)) {
            JSONObject err = errorObject("PAD-PRM-001", "module manifest did not declare permission: " + permission, false);
            JSONObject details = new JSONObject();
            details.put("permission", permission);
            details.put("moduleId", moduleId);
            err.put("details", details);
            return err;
        }
        if (!PermissionManager.isGranted(context, moduleId, permission)) {
            JSONObject err = errorObject("PAD-PRM-002", "permission requires user approval: " + permission, true);
            JSONObject details = new JSONObject();
            details.put("permission", permission);
            details.put("moduleId", moduleId);
            details.put("moduleName", item.optString("name", moduleId));
            err.put("details", details);
            return err;
        }
        return null;
    }

    private static boolean manifestHasPermission(JSONObject item, String permission) {
        JSONArray arr = item.optJSONArray("permissions");
        if (arr == null) return false;
        for (int i = 0; i < arr.length(); i++) {
            if (permission.equals(arr.optString(i))) return true;
        }
        return false;
    }

    private static JSONObject errorObject(String code, String message, boolean retryable) throws Exception {
        JSONObject err = new JSONObject();
        err.put("code", code);
        err.put("message", message);
        err.put("retryable", retryable);
        return err;
    }

    private void sendBridgeOk(Socket socket, Object result) throws Exception {
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("result", result == null ? JSONObject.NULL : result);
        sendJson(socket, 200, res);
    }

    private void sendBridgeError(Socket socket, String code, String message, boolean retryable, JSONObject details) throws Exception {
        JSONObject res = new JSONObject();
        res.put("ok", false);
        JSONObject err = errorObject(code, message, retryable);
        if (details != null) err.put("details", details);
        res.put("error", err);
        sendJson(socket, 200, res);
    }

    private void serveAsset(Socket socket, String assetPath, String contentType, boolean shellCsp) throws Exception {
        try (InputStream in = context.getAssets().open(assetPath)) {
            byte[] data = readAll(in);
            sendBytes(socket, 200, contentType, data, shellCsp);
        } catch (Exception e) {
            sendText(socket, 404, "text/plain; charset=utf-8", "Not Found");
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = stream.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static String queryParam(String query, String key) {
        if (query == null || query.isEmpty()) return "";
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && key.equals(pair.substring(0, eq))) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (Exception ignored) {
                    return "";
                }
            }
        }
        return "";
    }

    public static String mime(String path) {
        String p = path.toLowerCase();
        if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html; charset=utf-8";
        if (p.endsWith(".css")) return "text/css; charset=utf-8";
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (p.endsWith(".json")) return "application/json; charset=utf-8";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".gif")) return "image/gif";
        if (p.endsWith(".ico")) return "image/x-icon";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".woff")) return "font/woff";
        if (p.endsWith(".ttf")) return "font/ttf";
        if (p.endsWith(".mp3")) return "audio/mpeg";
        if (p.endsWith(".mp4")) return "video/mp4";
        if (p.endsWith(".wasm")) return "application/wasm";
        return "application/octet-stream";
    }

    private static void sendText(Socket socket, int code, String contentType, String text) throws Exception {
        sendBytes(socket, code, contentType, text.getBytes(StandardCharsets.UTF_8), false);
    }

    private static void sendJson(Socket socket, int code, Object json) throws Exception {
        sendBytes(socket, code, "application/json; charset=utf-8",
                json.toString().getBytes(StandardCharsets.UTF_8), false);
    }

    private static void sendError(Socket socket, int code, String errCode, String message, boolean retryable, JSONObject details) throws Exception {
        JSONObject res = new JSONObject();
        res.put("ok", false);
        JSONObject err = errorObject(errCode, message, retryable);
        if (details != null) err.put("details", details);
        res.put("error", err);
        sendJson(socket, code, res);
    }

    private static void sendBytes(Socket socket, int code, String contentType, byte[] data, boolean shellCsp) throws Exception {
        OutputStream out = socket.getOutputStream();
        String reason;
        switch (code) {
            case 200: reason = "OK"; break;
            case 400: reason = "Bad Request"; break;
            case 403: reason = "Forbidden"; break;
            case 404: reason = "Not Found"; break;
            case 405: reason = "Method Not Allowed"; break;
            case 413: reason = "Payload Too Large"; break;
            default: reason = "Error"; break;
        }
        StringBuilder headers = new StringBuilder();
        headers.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n")
                .append("Content-Length: ").append(data.length).append("\r\n")
                .append("Cache-Control: no-store\r\n")
                .append("X-Content-Type-Options: nosniff\r\n")
                .append("Referrer-Policy: no-referrer\r\n");
        if (shellCsp) {
            headers.append("Content-Security-Policy: default-src 'self' 'unsafe-inline' data: blob:; connect-src 'self'; frame-src http://127.0.0.1:*; object-src 'none'; base-uri 'self'\r\n");
        }
        headers.append("Connection: close\r\n\r\n");
        out.write(headers.toString().getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.flush();
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
        }
        if (b == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String randomToken() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
