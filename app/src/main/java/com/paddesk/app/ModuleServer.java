package com.paddesk.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * Isolated localhost server for one web module. Each module gets its own port/origin,
 * a random access token, restrictive CSP, and only serves files under its own directory.
 */
public final class ModuleServer {
    private final Context context;
    private final File rootDir;
    private final String entry;
    private final String token;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running;

    public ModuleServer(Context context, File rootDir, String entry) {
        this.context = context.getApplicationContext();
        this.rootDir = rootDir;
        this.entry = entry == null || entry.isEmpty() ? "index.html" : entry;
        this.token = randomToken();
    }

    public void start() throws Exception {
        serverSocket = new ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"));
        running = true;
        acceptThread = new Thread(() -> {
            while (running) {
                try {
                    final Socket socket = serverSocket.accept();
                    Thread t = new Thread(() -> handle(socket), "ModuleServer");
                    t.start();
                } catch (Exception e) {
                    if (running) LogService.w("ModuleServer", "accept failed: " + e.getMessage());
                }
            }
        }, "ModuleServerAccept");
        acceptThread.start();
    }

    public int getPort() {
        return serverSocket != null ? serverSocket.getLocalPort() : 0;
    }

    public String getOrigin() {
        return "http://127.0.0.1:" + getPort();
    }

    public String getEntryUrl() {
        return getOrigin() + "/" + encodePath(entry) + "?t=" + token;
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(5000);
            InputStream in = s.getInputStream();
            String requestLine = readLine(in);
            if (requestLine == null) return;
            String cookie = "";
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim();
                    if ("Cookie".equalsIgnoreCase(name)) cookie = line.substring(colon + 1).trim();
                }
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                send(s, 400, "text/plain; charset=utf-8", "Bad Request".getBytes(StandardCharsets.UTF_8), null);
                return;
            }
            String method = parts[0];
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                send(s, 405, "text/plain; charset=utf-8", "Method Not Allowed".getBytes(StandardCharsets.UTF_8), null);
                return;
            }
            String rawTarget = parts[1];
            String path = rawTarget;
            String query = "";
            int q = rawTarget.indexOf('?');
            if (q >= 0) {
                path = rawTarget.substring(0, q);
                query = rawTarget.substring(q + 1);
            }
            path = URLDecoder.decode(path, "UTF-8");

            if ("/__paddesk/bridge.js".equals(path)) {
                send(s, 200, "application/javascript; charset=utf-8",
                        BRIDGE_JS.getBytes(StandardCharsets.UTF_8), null);
                return;
            }

            String cookieName = "paddesk_mod_token_" + getPort();
            boolean tokenValid = token.equals(queryParam(query, "t")) || cookie.contains(cookieName + "=" + token);
            if (!tokenValid) {
                send(s, 403, "text/plain; charset=utf-8", "Forbidden".getBytes(StandardCharsets.UTF_8), null);
                return;
            }
            String setCookie = token.equals(queryParam(query, "t"))
                    ? cookieName + "=" + token + "; Path=/; HttpOnly; SameSite=Lax" : null;

            String rel = "/".equals(path) ? entry : (path.startsWith("/") ? path.substring(1) : path);
            if (rel.isEmpty() || rel.contains("..") || rel.startsWith("/")) {
                send(s, 403, "text/plain; charset=utf-8", "Forbidden".getBytes(StandardCharsets.UTF_8), null);
                return;
            }
            File file = new File(rootDir, rel);
            String base = rootDir.getCanonicalPath();
            String canonical = file.getCanonicalPath();
            if (!canonical.startsWith(base + File.separator) || !file.isFile()) {
                send(s, 404, "text/plain; charset=utf-8", "Not Found".getBytes(StandardCharsets.UTF_8), null);
                return;
            }
            byte[] data = readAll(new FileInputStream(file));
            String mime = LocalServer.mime(rel);
            if (mime.startsWith("text/html")) {
                data = injectBridge(new String(data, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
            }
            send(s, 200, mime, data, setCookie);
        } catch (Exception e) {
            LogService.w("ModuleServer", "request failed: " + e.getMessage());
        }
    }

    private static String injectBridge(String html) {
        if (html.contains("/__paddesk/bridge.js")) return html;
        String tag = "<script src=\"/__paddesk/bridge.js\"></script>";
        int idx = html.toLowerCase().indexOf("</head>");
        if (idx >= 0) return html.substring(0, idx) + tag + html.substring(idx);
        idx = html.toLowerCase().indexOf("</body>");
        if (idx >= 0) return html.substring(0, idx) + tag + html.substring(idx);
        return tag + html;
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

    private void send(Socket socket, int code, String contentType, byte[] data, String setCookie) throws Exception {
        OutputStream out = socket.getOutputStream();
        String reason;
        switch (code) {
            case 200: reason = "OK"; break;
            case 400: reason = "Bad Request"; break;
            case 403: reason = "Forbidden"; break;
            case 404: reason = "Not Found"; break;
            case 405: reason = "Method Not Allowed"; break;
            default: reason = "Error"; break;
        }
        StringBuilder headers = new StringBuilder();
        headers.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n")
                .append("Content-Length: ").append(data.length).append("\r\n")
                .append("Cache-Control: no-store\r\n")
                .append("X-Content-Type-Options: nosniff\r\n")
                .append("Referrer-Policy: no-referrer\r\n")
                .append("Content-Security-Policy: ").append(buildCsp()).append("\r\n");
        if (setCookie != null) headers.append("Set-Cookie: ").append(setCookie).append("\r\n");
        headers.append("Connection: close\r\n\r\n");
        out.write(headers.toString().getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.flush();
    }


    /**
     * Builds the module CSP. Declared network hosts become allowed frame/connect sources only
     * after the module has been granted core.net.lan (spec 10.2: CSP follows permission + whitelist).
     */
    private String buildCsp() {
        StringBuilder frameSrc = new StringBuilder("'self'");
        StringBuilder connectSrc = new StringBuilder("'self'");
        try {
            File manifestFile = new File(rootDir, "manifest.json");
            if (manifestFile.isFile()) {
                JSONObject manifest = new JSONObject(new String(readAll(new FileInputStream(manifestFile)), StandardCharsets.UTF_8));
                String moduleId = manifest.optString("id", "");
                JSONObject network = manifest.optJSONObject("network");
                if (network != null && !moduleId.isEmpty()
                        && PermissionManager.isGranted(context, moduleId, "core.net.lan")) {
                    JSONArray hosts = network.optJSONArray("hosts");
                    JSONArray ports = network.optJSONArray("ports");
                    JSONArray protocols = network.optJSONArray("protocols");
                    boolean httpAllowed = protocols == null || protocols.length() == 0 || contains(protocols, "http");
                    boolean httpsAllowed = protocols != null && contains(protocols, "https");
                    boolean wsAllowed = protocols != null && contains(protocols, "ws");
                    boolean wssAllowed = protocols != null && contains(protocols, "wss");
                    if (hosts != null) {
                        for (int i = 0; i < hosts.length(); i++) {
                            String host = hosts.optString(i, "").trim();
                            if (host.isEmpty()) continue;
                            if ("*".equals(host)) {
                                if (httpAllowed) { frameSrc.append(" http:"); connectSrc.append(" http:"); }
                                if (httpsAllowed) { frameSrc.append(" https:"); connectSrc.append(" https:"); }
                                if (wsAllowed) connectSrc.append(" ws:");
                                if (wssAllowed) connectSrc.append(" wss:");
                                continue;
                            }
                            if (ports != null && ports.length() > 0) {
                                for (int p = 0; p < ports.length(); p++) {
                                    int port = ports.optInt(p, 0);
                                    if (port <= 0) continue;
                                    if (httpAllowed) { frameSrc.append(" http://").append(host).append(':').append(port); connectSrc.append(" http://").append(host).append(':').append(port); }
                                    if (httpsAllowed) { frameSrc.append(" https://").append(host).append(':').append(port); connectSrc.append(" https://").append(host).append(':').append(port); }
                                    if (wsAllowed) connectSrc.append(" ws://").append(host).append(':').append(port);
                                    if (wssAllowed) connectSrc.append(" wss://").append(host).append(':').append(port);
                                }
                            } else {
                                if (httpAllowed) { frameSrc.append(" http://").append(host).append(":*"); connectSrc.append(" http://").append(host).append(":*"); }
                                if (httpsAllowed) { frameSrc.append(" https://").append(host).append(":*"); connectSrc.append(" https://").append(host).append(":*"); }
                                if (wsAllowed) connectSrc.append(" ws://").append(host).append(":*");
                                if (wssAllowed) connectSrc.append(" wss://").append(host).append(":*");
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            LogService.w("ModuleServer", "csp network calc failed: " + e.getMessage());
        }
        return "default-src 'self' 'unsafe-inline' data: blob:; img-src 'self' data: blob:; media-src 'self' blob:; connect-src "
                + connectSrc + " http://127.0.0.1:* ws://127.0.0.1:*; frame-src " + frameSrc
                + " http://127.0.0.1:*; object-src 'none'; base-uri 'self'";
    }

    private static boolean contains(JSONArray arr, String value) {
        for (int i = 0; i < arr.length(); i++) {
            if (value.equals(arr.optString(i, ""))) return true;
        }
        return false;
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

    private static byte[] readAll(InputStream in) throws Exception {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = stream.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static String encodePath(String path) {
        StringBuilder sb = new StringBuilder();
        String[] parts = path.split("/");
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            try {
                sb.append(URLEncoder.encode(parts[i], "UTF-8").replace("+", "%20"));
            } catch (Exception e) {
                sb.append(parts[i]);
            }
        }
        return sb.toString();
    }

    private static String randomToken() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static final String BRIDGE_JS =
            "(function(){\n" +
            "  if (window.PadDesk) return;\n" +
            "  var pending = new Map();\n" +
            "  var seq = 0;\n" +
            "  var listeners = {};\n" +
            "  var subscribed = {};\n" +
            "  var pollTimer = null;\n" +
            "  var polling = false;\n" +
            "  var visible = true;\n" +
            "  var visListeners = [];\n" +
            "  var serviceHandlers = {};\n" +
            "  function call(method, params){\n" +
            "    return new Promise(function(resolve, reject){\n" +
            "      var id = 'rpc-' + (++seq);\n" +
            "      var timer = setTimeout(function(){\n" +
            "        if (pending.has(id)) { pending.delete(id); reject({code:'PAD-CAP-004', message:'timeout', retryable:true}); }\n" +
            "      }, 120000);\n" +
            "      pending.set(id, {\n" +
            "        resolve: function(v){ clearTimeout(timer); resolve(v); },\n" +
            "        reject: function(e){ clearTimeout(timer); reject(e); }\n" +
            "      });\n" +
            "      window.parent.postMessage({type:'paddesk-rpc', id:id, method:method, params:params || {}}, '*');\n" +
            "    });\n" +
            "  }\n" +
            "  window.addEventListener('message', function(ev){\n" +
            "    var d = ev.data;\n" +
            "    if (d && d.type === 'paddesk-visibility') {\n" +
            "      visible = !!d.visible;\n" +
            "      visListeners.slice().forEach(function(fn){ try { fn(visible); } catch (e) {} });\n" +
            "      return;\n" +
            "    }\n" +
            "    if (d && d.type === 'paddesk-service-call') {\n" +
            "      var fn = serviceHandlers[d.capability];\n" +
            "      var reply = function(ok, val){\n" +
            "        if (ok) window.parent.postMessage({type:'paddesk-service-result', id:d.id, ok:true, result: val === undefined ? null : val}, '*');\n" +
            "        else window.parent.postMessage({type:'paddesk-service-result', id:d.id, ok:false, error: val || {code:'PAD-RUN-004', message:'service failed', retryable:false}}, '*');\n" +
            "      };\n" +
            "      if (typeof fn !== 'function') { reply(false, {code:'PAD-CAP-001', message:'service not registered: ' + d.capability, retryable:false}); return; }\n" +
            "      try {\n" +
            "        Promise.resolve(fn(d.args || {})).then(function(v){ reply(true, v); }, function(e){\n" +
            "          var err = e || {};\n" +
            "          reply(false, {code: err.code || 'PAD-RUN-004', message: err.message || String(e), retryable: !!err.retryable});\n" +
            "        });\n" +
            "      } catch (e) {\n" +
            "        reply(false, {code: (e && e.code) || 'PAD-RUN-004', message: (e && e.message) || String(e), retryable: false});\n" +
            "      }\n" +
            "      return;\n" +
            "    }\n" +
            "    if (!d || d.type !== 'paddesk-rpc-result') return;\n" +
            "    var p = pending.get(d.id);\n" +
            "    if (!p) return;\n" +
            "    pending.delete(d.id);\n" +
            "    if (d.ok) p.resolve(d.result);\n" +
            "    else p.reject(d.error || {code:'PAD-RUN-004', message:'RPC failed', retryable:false});\n" +
            "  });\n" +
            "  function matchTopic(pattern, topic){\n" +
            "    if (pattern === '*' || pattern === topic) return true;\n" +
            "    if (pattern.slice(-2) === '.*') return topic.indexOf(pattern.slice(0, -1)) === 0;\n" +
            "    return false;\n" +
            "  }\n" +
            "  function dispatch(ev){\n" +
            "    if (!ev || !ev.topic) return;\n" +
            "    Object.keys(listeners).forEach(function(pattern){\n" +
            "      if (!matchTopic(pattern, ev.topic)) return;\n" +
            "      (listeners[pattern] || []).slice().forEach(function(fn){\n" +
            "        try { fn(ev.payload, ev); } catch (e) {}\n" +
            "      });\n" +
            "    });\n" +
            "  }\n" +
            "  function ensurePolling(){\n" +
            "    if (pollTimer) return;\n" +
            "    pollTimer = setInterval(function(){\n" +
            "      if (polling || !Object.keys(listeners).length) return;\n" +
            "      polling = true;\n" +
            "      call('events.poll', {}).then(function(r){\n" +
            "        polling = false;\n" +
            "        if (r && Array.isArray(r.events)) r.events.forEach(dispatch);\n" +
            "      }).catch(function(){ polling = false; });\n" +
            "    }, 400);\n" +
            "  }\n" +
            "  function on(topic, handler){\n" +
            "    if (!topic || typeof handler !== 'function') return function(){};\n" +
            "    if (!listeners[topic]) listeners[topic] = [];\n" +
            "    listeners[topic].push(handler);\n" +
            "    if (!subscribed[topic]) {\n" +
            "      subscribed[topic] = true;\n" +
            "      call('events.subscribe', {topic: topic}).catch(function(){ subscribed[topic] = false; });\n" +
            "    }\n" +
            "    ensurePolling();\n" +
            "    return function(){ off(topic, handler); };\n" +
            "  }\n" +
            "  function off(topic, handler){\n" +
            "    var arr = listeners[topic];\n" +
            "    if (!arr) return;\n" +
            "    if (!handler) { delete listeners[topic]; }\n" +
            "    else {\n" +
            "      var i = arr.indexOf(handler);\n" +
            "      if (i >= 0) arr.splice(i, 1);\n" +
            "      if (!arr.length) delete listeners[topic];\n" +
            "    }\n" +
            "    if (!listeners[topic] && subscribed[topic]) {\n" +
            "      subscribed[topic] = false;\n" +
            "      call('events.unsubscribe', {topic: topic}).catch(function(){});\n" +
            "    }\n" +
            "  }\n" +
            "  function provide(capability, handler){\n" +
            "    if (!capability || typeof handler !== 'function') return function(){};\n" +
            "    serviceHandlers[capability] = handler;\n" +
            "    try { window.parent.postMessage({type:'paddesk-service-register', capability: capability}, '*'); } catch (e) {}\n" +
            "    return function(){ if (serviceHandlers[capability] === handler) delete serviceHandlers[capability]; };\n" +
            "  }\n" +
            "  function invoke(capability, args){\n" +
            "    return new Promise(function(resolve, reject){\n" +
            "      var id = 'svc-' + (++seq);\n" +
            "      var timer = setTimeout(function(){\n" +
            "        if (pending.has(id)) { pending.delete(id); reject({code:'PAD-CAP-004', message:'timeout', retryable:true}); }\n" +
            "      }, 90000);\n" +
            "      pending.set(id, {\n" +
            "        resolve: function(v){ clearTimeout(timer); resolve(v); },\n" +
            "        reject: function(e){ clearTimeout(timer); reject(e); }\n" +
            "      });\n" +
            "      window.parent.postMessage({type:'paddesk-service-request', id:id, capability:capability, args:args || {}}, '*');\n" +
            "    });\n" +
            "  }\n" +
            "  window.PadDesk = {\n" +
            "    call: call,\n" +
            "    invoke: invoke,\n" +
            "    provide: provide,\n" +
            "    home: function(){ window.parent.postMessage({type:'paddesk-home'}, '*'); },\n" +
            "    info: function(){ return call('module.info', {}); },\n" +
            "    config: {\n" +
            "      get: function(key){ return call('config.get', {key:key}); },\n" +
            "      set: function(key, value){ return call('config.set', {key:key, value:value}); }\n" +
            "    },\n" +
            "    capability: {\n" +
            "      invoke: function(capability, args){ return call('capability.invoke', {capability:capability, args:args || {}}); }\n" +
            "    },\n" +
            "    capabilities: {\n" +
            "      list: function(){ return call('capabilities.list', {}); },\n" +
            "      describe: function(id){ return call('capabilities.describe', {id:id}); }\n" +
            "    },\n" +
            "    events: {\n" +
            "      on: on,\n" +
            "      off: off,\n" +
            "      publish: function(topic, payload){ return call('events.publish', {topic:topic, payload:payload || {}}); }\n" +
            "    },\n" +
            "    on: on,\n" +
            "    off: off,\n" +
            "    stream: {\n" +
            "      read: function(streamId){ return call('stream.read', {streamId: streamId}); }\n" +
            "    },\n" +
            "    visibility: {\n" +
            "      isVisible: function(){ return visible; },\n" +
            "      on: function(handler){\n" +
            "        if (typeof handler !== 'function') return function(){};\n" +
            "        visListeners.push(handler);\n" +
            "        return function(){ var i = visListeners.indexOf(handler); if (i >= 0) visListeners.splice(i, 1); };\n" +
            "      }\n" +
            "    }\n" +
            "  };\n" +
            "})();\n";
}
