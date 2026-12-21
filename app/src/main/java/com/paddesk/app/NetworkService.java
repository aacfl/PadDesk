package com.paddesk.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * P3 LAN runtime: NetworkService + PeerManager + LAN Protocol v1.
 * Listens only while the user has enabled LAN mode; discovery via UDP 45892 and NSD
 * (_paddesk._tcp.), TLS 1.2 control channel, PIN pairing, trust store, sessions,
 * heartbeat/reconnect and framed stream channel.
 */
public final class NetworkService {
    private static final String TAG = "NetworkService";
    public static final int DISCOVERY_PORT = 45892;
    public static final String SERVICE_TYPE = "_paddesk._tcp.";
    public static final long PAIRING_WINDOW_MS = 120000L;
    public static final long FAIL_LOCK_MS = 5 * 60 * 1000L;
    private static final long SESSION_TIMEOUT_MS = 15000L;
    private static final long PING_INTERVAL_MS = 5000L;
    private static final int MAX_PEER_SESSIONS = 4;
    private static final int MAX_STREAMS_PER_PEER = 4;
    private static final int RPC_RATE_LIMIT = 20;
    private static final int MAX_QUEUE_FRAMES = 8;

    private final Context context;
    private final EventBus events;
    private final TrustStore trust;
    private final ModuleInstaller moduleInstaller;
    private final File settingsFile;
    private final Object lock = new Object();

    private final Map<String, DiscoveredPeer> discovered = new LinkedHashMap<>();
    private final Map<String, PendingPair> hostPairs = new LinkedHashMap<>();
    private final Map<String, ClientPair> clientPairs = new LinkedHashMap<>();
    private final Map<String, FailureState> failures = new HashMap<>();
    private final Map<String, Long> authBackoff = new HashMap<>();
    private final Map<String, Session> sessions = new LinkedHashMap<>();
    private final Map<String, Session> sessionByPeer = new HashMap<>();
    private final Map<String, StreamReceiver> streams = new LinkedHashMap<>();
    private final Map<String, PendingStream> pendingStreams = new HashMap<>();
    private final Map<String, ClientStream> clientStreams = new HashMap<>();
    private final Map<String, ReconnectState> reconnects = new HashMap<>();
    private final Set<String> activeAddresses = new HashSet<>();

    private boolean enabled = false;
    private boolean compatPlaintext = false;
    private String deviceName = "PadDesk";
    private volatile long pairingWindowUntil = 0L;
    private volatile boolean running = false;
    private volatile int controlPort = 0;
    private volatile long generation = 0L;
    private volatile String lastError = "";
    private int streamCounter = 1000;

    private ServerSocket serverSocket;
    private SSLContext serverSsl;
    private SSLContext clientSsl;
    private Thread acceptThread;
    private Thread discoveryThread;
    private Thread schedulerThread;
    private DatagramSocket discoverySocket;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener regListener;
    private NsdManager.DiscoveryListener discListener;
    private ConnectivityManager.NetworkCallback networkCallback;

    public NetworkService(Context context, EventBus events) {
        this.context = context.getApplicationContext();
        this.events = events;
        this.trust = new TrustStore(this.context);
        this.moduleInstaller = new ModuleInstaller(this.context);
        this.settingsFile = new File(ConfigStore.frameworkDir(this.context), "network.json");
        loadSettings();
    }

    private void loadSettings() {
        JSONObject o = ConfigStore.readJson(settingsFile);
        enabled = o.optBoolean("enabled", false);
        compatPlaintext = o.optBoolean("compatPlaintext", false);
        String n = o.optString("deviceName", "");
        if (n.trim().isEmpty()) {
            String id = trust.identity().deviceId.replace("-", "");
            n = "PadDesk-" + (id.length() > 4 ? id.substring(id.length() - 4) : id);
        }
        deviceName = n;
    }

    private void saveSettings() {
        try {
            JSONObject o = new JSONObject();
            o.put("version", 1);
            o.put("enabled", enabled);
            o.put("compatPlaintext", compatPlaintext);
            o.put("deviceName", deviceName);
            ConfigStore.writeJsonAtomic(settingsFile, o);
        } catch (Exception e) {
            LogService.w(TAG, "save settings failed: " + e.getMessage());
        }
    }

    public JSONObject discoverNow() {
        if (running) sendAnnounce();
        return okResult(status());
    }

    public void startIfEnabled() {
        if (enabled) startListening();
    }

    public void stop() {
        enabled = false;
        stopListening();
    }

    // ---- public control API ----

    public JSONObject status() {
        JSONObject o = new JSONObject();
        synchronized (lock) {
            long now = System.currentTimeMillis();
            try {
                o.put("ok", true);
                o.put("enabled", enabled);
                o.put("running", running);
                o.put("state", !enabled ? "offline" : (running ? "ready" : "error"));
                o.put("compatPlaintext", compatPlaintext);
                o.put("deviceId", trust.identity().deviceId);
                o.put("name", deviceName);
                o.put("fingerprint", trust.identity().fingerprint);
                o.put("controlPort", controlPort);
                o.put("tls", !compatPlaintext);
                o.put("discoveryPort", DISCOVERY_PORT);
                o.put("addresses", localAddresses());
                o.put("pairingActive", pairingWindowUntil > now);
                o.put("pairingRemainingMs", Math.max(0L, pairingWindowUntil - now));
                o.put("lastError", lastError);
                o.put("discovered", discoveredJson(now));
                o.put("peers", peersJson(now));
                o.put("sessions", sessionsJson());
                o.put("streams", streamsJson());
                o.put("pairingRequests", pairingRequestsJson(now));
                o.put("clientPairing", clientPairingJson());
                o.put("capabilities", localCapabilities());
            } catch (Exception e) {
                try { o.put("error", e.getMessage()); } catch (Exception ignored) {}
            }
        }
        return o;
    }

    public JSONObject setEnabled(boolean on) {
        synchronized (lock) {
            if (enabled == on) return okResult(status());
            enabled = on;
            saveSettings();
            if (on) {
                startListening();
                AuditService.record(context, "user", "net.enable", null);
            } else {
                stopListening();
                AuditService.record(context, "user", "net.disable", null);
            }
            return okResult(status());
        }
    }

    public JSONObject setDeviceName(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty() || n.length() > 64) return okError("PAD-NET-004", "invalid device name", false);
        synchronized (lock) {
            deviceName = n;
            saveSettings();
            if (running) { stopNsd(); startNsd(); sendAnnounce(); }
        }
        return okResult(status());
    }

    public JSONObject setCompatPlaintext(boolean on) {
        synchronized (lock) {
            if (compatPlaintext == on) return okResult(status());
            compatPlaintext = on;
            saveSettings();
            AuditService.record(context, "user", on ? "net.compat.enable" : "net.compat.disable", null);
            if (running) {
                stopListening();
                enabled = true;
                startListening();
            }
            return okResult(status());
        }
    }

    public JSONObject openPairingWindow(long ms) {
        if (ms <= 0) ms = PAIRING_WINDOW_MS;
        synchronized (lock) {
            pairingWindowUntil = System.currentTimeMillis() + ms;
            if (running) { stopNsd(); startNsd(); sendAnnounce(); }
        }
        AuditService.record(context, "user", "net.pair.window", null);
        return okResult(status());
    }

    public JSONObject closePairingWindow() {
        synchronized (lock) {
            pairingWindowUntil = 0L;
            if (running) { stopNsd(); startNsd(); sendAnnounce(); }
        }
        return okResult(status());
    }

    public JSONObject confirmPair(String pairId, boolean allow) {
        PendingPair pending;
        synchronized (lock) {
            pending = hostPairs.get(pairId);
        }
        if (pending == null) return okError("PAD-NET-007", "pairing request not found or expired", true);
        synchronized (pending) {
            if (pending.decision != null || pending.expired) return okError("PAD-NET-007", "pairing request already finished", true);
            pending.decision = allow;
            pending.latch.countDown();
        }
        AuditService.record(context, "user", allow ? "net.pair.confirm" : "net.pair.reject",
                kv("pairId", pairId, "peerId", pending.peerId));
        emit(allow ? "core.net.pair.confirmed" : "core.net.pair.rejected",
                kv("pairId", pairId, "deviceId", pending.peerId));
        return okResult(kv("pairId", pairId, "allow", allow));
    }

    public JSONObject revokePeer(String peerId) {
        if (peerId == null || peerId.isEmpty()) return okError("PAD-NET-006", "peerId is required", false);
        try {
            JSONObject peer = trust.revokePeer(peerId);
            List<Session> toClose = new ArrayList<>();
            synchronized (lock) {
                for (Session s : sessions.values()) if (peerId.equals(s.peerId)) toClose.add(s);
                ReconnectState rs = reconnects.get(peerId);
                if (rs != null) rs.wantConnected = false;
                activeAddresses.remove(peerId);
            }
            for (Session s : toClose) closeSession(s, "revoked", "PAD-NET-009");
            emit("core.net.peer.revoked", new JSONObject().put("peerId", peerId));
            AuditService.record(context, "user", "net.peer.revoked", new JSONObject().put("peerId", peerId));
            if (peer == null) return okError("PAD-NET-006", "peer not found", false);
            return okResult(new JSONObject().put("peerId", peerId).put("revoked", true));
        } catch (Exception e) {
            return okError("PAD-RUN-004", "revoke failed: " + e.getMessage(), true);
        }
    }

    public JSONObject connectPeer(String peerId) {
        JSONObject peer = trust.findPeer(peerId);
        if (peer == null) return okError("PAD-NET-006", "peer not found", false);
        if (!peer.isNull("revokedAt")) return okError("PAD-NET-009", "peer trust revoked", false);
        if (!enabled) return okError("PAD-NET-001", "LAN mode is disabled", true);
        ReconnectState rs;
        synchronized (lock) {
            rs = reconnects.get(peerId);
            if (rs == null) { rs = new ReconnectState(); reconnects.put(peerId, rs); }
            rs.wantConnected = true;
            rs.attempts = 0;
            rs.nextAttemptAt = 0L;
        }
        Thread t = new Thread(() -> attemptConnect(peerId), "PadDeskNetConnect");
        t.start();
        return okResult(kv("peerId", peerId, "connecting", true));
    }

    public JSONObject disconnectPeer(String peerId) {
        ReconnectState rs;
        synchronized (lock) { rs = reconnects.get(peerId); }
        if (rs != null) rs.wantConnected = false;
        Session s = null;
        synchronized (lock) { s = sessionByPeer.get(peerId); }
        if (s != null) closeSession(s, "user disconnect", null);
        return okResult(kv("peerId", peerId, "disconnected", true));
    }

    public JSONObject callPeer(String peerId, String method, JSONObject params, long timeoutMs) {
        if (timeoutMs <= 0) timeoutMs = 10000;
        if (timeoutMs > 60000) timeoutMs = 60000;
        Session s;
        synchronized (lock) { s = sessionByPeer.get(peerId); }
        if (s == null || s.closed) {
            JSONObject peer = trust.findPeer(peerId);
            if (peer == null) return okError("PAD-NET-006", "peer not found", false);
            if (!peer.isNull("revokedAt")) return okError("PAD-NET-009", "peer trust revoked", false);
            if (!enabled) return okError("PAD-NET-001", "LAN mode is disabled", true);
            attemptConnect(peerId);
            synchronized (lock) { s = sessionByPeer.get(peerId); }
        }
        if (s == null || s.closed) return okError("PAD-NET-002", "peer not connected", true);
        String id = "msg-" + NetCrypto.randomHex(6);
        PendingRpc pending = new PendingRpc();
        synchronized (s.pendingRpcs) { s.pendingRpcs.put(id, pending); }
        try {
            JSONObject req = NetProtocol.message("rpc.request");
            req.put("id", id);
            req.put("sessionId", s.sessionId);
            req.put("method", method);
            req.put("payload", params == null ? new JSONObject() : params);
            req.put("timeoutMs", timeoutMs);
            send(s, req);
            boolean done = pending.latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            if (!done) return okError("PAD-CAP-004", "RPC timeout", true);
            if (pending.response == null) return okError("PAD-NET-002", "connection closed", true);
            if (pending.response.optBoolean("ok", false)) {
                Object result = pending.response.opt("result");
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("result", result == null ? JSONObject.NULL : result);
                return res;
            }
            JSONObject err = pending.response.optJSONObject("error");
            return okError(err != null ? err.optString("code", "PAD-NET-002") : "PAD-NET-002",
                    err != null ? err.optString("message", "RPC failed") : "RPC failed",
                    err != null && err.optBoolean("retryable", false));
        } catch (Exception e) {
            return okError("PAD-NET-002", "RPC failed: " + e.getMessage(), true);
        } finally {
            synchronized (s.pendingRpcs) { s.pendingRpcs.remove(id); }
        }
    }

    // ---- client pairing (PadDesk as peer) ----

    public JSONObject pairStart(String host, int port) {
        if (!enabled) return okError("PAD-NET-001", "LAN mode is disabled", true);
        if (host == null || host.trim().isEmpty() || port <= 0 || port > 65535) {
            return okError("PAD-NET-006", "invalid host or port", false);
        }
        Socket socket = null;
        try {
            socket = openClientSocket(host.trim(), port, 8000);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            String pairId = "pair-" + NetCrypto.randomHex(6);
            byte[] nonceP = NetCrypto.randomBytes(32);
            JSONObject req = NetProtocol.message("pair.request");
            req.put("protoVersion", NetProtocol.PROTO_VERSION);
            req.put("pairId", pairId);
            req.put("deviceId", trust.identity().deviceId);
            req.put("name", deviceName);
            JSONArray roles = new JSONArray();
            roles.put("peer");
            roles.put("display");
            roles.put("input");
            req.put("role", roles);
            req.put("capabilities", localCapabilities());
            req.put("publicKey", NetCrypto.b64(trust.identity().publicKeyDer));
            req.put("nonce", NetCrypto.b64(nonceP));
            req.put("method", "pin");
            NetProtocol.write(out, req);
            socket.setSoTimeout(10000);
            JSONObject ch = NetProtocol.read(in);
            if (ch == null) throw new IOException("connection closed");
            if (!"pair.challenge".equals(ch.optString("type", ""))) {
                JSONObject err = ch.optJSONObject("error");
                String code = err != null ? err.optString("code", "PAD-NET-003") : "PAD-NET-003";
                String msg = err != null ? err.optString("message", "pairing rejected") : "pairing rejected";
                closeQuietly(socket);
                return okError(code, msg, false);
            }
            if (ch.optInt("protoVersion", 0) != NetProtocol.PROTO_VERSION) {
                closeQuietly(socket);
                return okError("PAD-NET-004", "protocol version mismatch", false);
            }
            if (!pairId.equals(ch.optString("pairId", ""))) {
                closeQuietly(socket);
                return okError("PAD-NET-003", "pairId mismatch", false);
            }
            byte[] hostPub = NetCrypto.unb64(ch.optString("hostPublicKey", ""));
            try {
                NetCrypto.decodePublicKey(hostPub);
            } catch (Exception e) {
                closeQuietly(socket);
                return okError("PAD-NET-003", "invalid host public key", false);
            }
            byte[] nonceH = NetCrypto.unb64(ch.optString("nonce", ""));
            if (nonceH.length != 32) {
                closeQuietly(socket);
                return okError("PAD-NET-003", "invalid host nonce", false);
            }
            boolean tls = socket instanceof SSLSocket;
            if (tls) {
                byte[] certPub = NetCrypto.peerCertPublicKeyDer((SSLSocket) socket);
                if (certPub == null || !NetCrypto.constantTimeEquals(certPub, hostPub)) {
                    closeQuietly(socket);
                    return okError("PAD-NET-003", "host certificate does not match pairing key", false);
                }
            }
            ClientPair cp = new ClientPair();
            cp.pairId = pairId;
            cp.host = host.trim();
            cp.port = port;
            cp.hostDeviceId = ch.optString("hostDeviceId", "");
            cp.hostName = ch.optString("hostName", "Peer");
            cp.hostFingerprint = NetCrypto.fingerprint(hostPub);
            cp.hostPublicKey = hostPub;
            cp.noncePeer = nonceP;
            cp.nonceHost = nonceH;
            cp.expiresAt = System.currentTimeMillis() + ch.optLong("expiresInMs", PAIRING_WINDOW_MS);
            cp.tls = tls;
            cp.socket = socket;
            cp.in = in;
            cp.out = out;
            synchronized (lock) { clientPairs.put(pairId, cp); }
            JSONObject result = new JSONObject();
            result.put("pairId", pairId);
            result.put("hostDeviceId", cp.hostDeviceId);
            result.put("hostName", cp.hostName);
            result.put("hostFingerprint", cp.hostFingerprint);
            result.put("expiresInMs", Math.max(0L, cp.expiresAt - System.currentTimeMillis()));
            AuditService.record(context, "user", "net.pair.client.start",
                    new JSONObject().put("host", cp.host).put("port", port).put("hostDeviceId", cp.hostDeviceId));
            return okResult(result);
        } catch (Exception e) {
            closeQuietly(socket);
            return okError("PAD-NET-001", "cannot connect to peer: " + e.getMessage(), true);
        }
    }

    public JSONObject pairProve(String pairId, String pin) {
        ClientPair cp;
        synchronized (lock) { cp = clientPairs.get(pairId); }
        if (cp == null) return okError("PAD-NET-007", "pairing session not found or expired", true);
        if (pin == null || !pin.matches("\\d{6}")) return okError("PAD-NET-003", "PIN must be 6 digits", false);
        try {
            long remaining = cp.expiresAt - System.currentTimeMillis();
            if (remaining <= 0) {
                cleanupClientPair(cp);
                return okError("PAD-NET-007", "pairing window expired", true);
            }
            byte[] proof = NetCrypto.hmacSha256(pin.getBytes(StandardCharsets.UTF_8), NetCrypto.canonical(
                    trust.identity().deviceId.getBytes(StandardCharsets.UTF_8),
                    cp.hostDeviceId.getBytes(StandardCharsets.UTF_8),
                    cp.noncePeer, cp.nonceHost, trust.identity().publicKeyDer, cp.hostPublicKey));
            JSONObject prove = NetProtocol.message("pair.prove");
            prove.put("pairId", pairId);
            prove.put("deviceId", trust.identity().deviceId);
            prove.put("proof", NetCrypto.b64(proof));
            NetProtocol.write(cp.out, prove);
            cp.socket.setSoTimeout((int) Math.min(remaining + 2000, 125000));
            JSONObject resp = NetProtocol.read(cp.in);
            if (resp == null) {
                cleanupClientPair(cp);
                return okError("PAD-NET-002", "connection closed", true);
            }
            if (!"pair.response".equals(resp.optString("type", ""))) {
                cleanupClientPair(cp);
                return okError("PAD-NET-003", "unexpected pairing response", false);
            }
            if (!resp.optBoolean("ok", false)) {
                JSONObject err = resp.optJSONObject("error");
                String code = err != null ? err.optString("code", "PAD-NET-003") : "PAD-NET-003";
                String msg = err != null ? err.optString("message", "pairing failed") : "pairing failed";
                AuditService.record(context, "net", "net.pair.client.fail",
                        new JSONObject().put("pairId", pairId).put("hostDeviceId", cp.hostDeviceId).put("code", code));
                cleanupClientPair(cp);
                return okError(code, msg, err != null && err.optBoolean("retryable", false));
            }
            byte[] token = NetCrypto.unb64(resp.optString("token", ""));
            if (token.length != 32) {
                cleanupClientPair(cp);
                return okError("PAD-NET-003", "invalid token from host", false);
            }
            JSONArray caps = new JSONArray();
            JSONObject scope = resp.optJSONObject("scope");
            if (scope != null && scope.optJSONArray("capabilities") != null) caps = scope.optJSONArray("capabilities");
            JSONObject peer = trust.upsertPeer(cp.hostDeviceId, cp.hostName, cp.hostFingerprint,
                    new JSONArray().put("peer").put("host"), caps, TrustStore.defaultPermissions(caps), System.currentTimeMillis());
            trust.setSecret(cp.hostDeviceId, token);
            trust.updatePeerAddress(cp.hostDeviceId, cp.host, cp.port);
            cleanupClientPair(cp);
            JSONObject detail = new JSONObject();
            detail.put("peerId", cp.hostDeviceId);
            detail.put("fingerprint", cp.hostFingerprint);
            detail.put("tokenPrefix", NetCrypto.tokenHashPrefix(token));
            AuditService.record(context, "net", "net.peer.paired", detail);
            emit("core.net.peer.paired", new JSONObject().put("peerId", cp.hostDeviceId).put("name", cp.hostName));
            JSONObject result = new JSONObject();
            result.put("peerId", peer.optString("peerId"));
            result.put("name", peer.optString("name"));
            result.put("fingerprint", peer.optString("fingerprint"));
            result.put("tokenPrefix", NetCrypto.tokenHashPrefix(token));
            return okResult(result);
        } catch (Exception e) {
            cleanupClientPair(cp);
            return okError("PAD-NET-002", "pairing failed: " + e.getMessage(), true);
        }
    }

    private void cleanupClientPair(ClientPair cp) {
        if (cp == null) return;
        synchronized (lock) { clientPairs.remove(cp.pairId); }
        closeQuietly(cp.socket);
    }

    // ---- listener lifecycle ----

    private void startListening() {
        if (running) return;
        lastError = "";
        try {
            serverSsl = NetCrypto.serverSslContext(trust.identity().keyPair, trust.identity().certificate);
            clientSsl = NetCrypto.clientSslContext(trust.identity().keyPair, trust.identity().certificate);
            InetAddress bindAddr = InetAddress.getByName("0.0.0.0");
            if (compatPlaintext) {
                serverSocket = new ServerSocket(0, 50, bindAddr);
            } else {
                SSLServerSocket ss = (SSLServerSocket) serverSsl.getServerSocketFactory()
                        .createServerSocket(0, 50, bindAddr);
                ss.setEnabledProtocols(new String[]{"TLSv1.2"});
                // 请求对端出示设备证书用于公钥指纹固定；未出示时仍由 HMAC token 认证
                ss.setWantClientAuth(true);
                serverSocket = ss;
            }
            controlPort = serverSocket.getLocalPort();
            running = true;
        } catch (Exception e) {
            lastError = e.getMessage() == null ? "listen failed" : e.getMessage();
            LogService.e(TAG, "start listening failed: " + lastError);
            running = false;
            controlPort = 0;
            closeQuietly(serverSocket);
            serverSocket = null;
            emitState("error");
            return;
        }
        final long gen = ++generation;
        acceptThread = new Thread(() -> acceptLoop(gen), "PadDeskNetAccept");
        acceptThread.start();
        startDiscovery(gen);
        startNsd();
        startScheduler(gen);
        registerConnectivity();
        LogService.i(TAG, "LAN listening on port " + controlPort + " tls=" + !compatPlaintext
                + " device=" + trust.identity().deviceId);
        emitState("ready");
    }

    private void stopListening() {
        boolean wasRunning = running;
        running = false;
        generation++;
        closeQuietly(serverSocket);
        serverSocket = null;
        stopDiscovery();
        stopNsd();
        unregisterConnectivity();
        Thread st = schedulerThread;
        schedulerThread = null;
        if (st != null) st.interrupt();
        controlPort = 0;
        pairingWindowUntil = 0L;
        List<Session> toClose = new ArrayList<>();
        List<PendingPair> pairs;
        List<ClientPair> cpairs;
        synchronized (lock) {
            toClose.addAll(sessions.values());
            pairs = new ArrayList<>(hostPairs.values());
            cpairs = new ArrayList<>(clientPairs.values());
            hostPairs.clear();
            clientPairs.clear();
            pendingStreams.clear();
            clientStreams.clear();
        }
        for (Session s : toClose) closeSession(s, "lan disabled", null);
        for (PendingPair p : pairs) {
            synchronized (p) { p.expired = true; p.latch.countDown(); }
            closeQuietly(p.socket);
        }
        for (ClientPair cp : cpairs) closeQuietly(cp.socket);
        moduleInstaller.abortAll();
        synchronized (lock) {
            discovered.clear();
            streams.clear();
            activeAddresses.clear();
        }
        if (wasRunning) emitState("offline");
    }

    private void emitState(String state) {
        try {
            emit("core.net.state.changed", new JSONObject().put("state", state));
        } catch (Exception ignored) {
        }
    }

    private void acceptLoop(long gen) {
        ServerSocket ss = serverSocket;
        while (running && gen == generation && ss != null) {
            try {
                Socket socket = ss.accept();
                Thread t = new Thread(() -> handleConnection(socket), "PadDeskNetConn");
                t.start();
            } catch (Exception e) {
                if (running && gen == generation) LogService.w(TAG, "accept failed: " + e.getMessage());
                else break;
            }
        }
    }

    // ---- discovery ----

    private void startDiscovery(long gen) {
        try {
            discoverySocket = new DatagramSocket(null);
            discoverySocket.setReuseAddress(true);
            discoverySocket.bind(new InetSocketAddress(DISCOVERY_PORT));
            discoverySocket.setBroadcast(true);
            discoverySocket.setSoTimeout(1000);
        } catch (Exception e) {
            LogService.w(TAG, "discovery socket unavailable: " + e.getMessage());
            closeQuietly(discoverySocket);
            discoverySocket = null;
        }
        if (discoverySocket != null) {
            discoveryThread = new Thread(() -> discoveryLoop(gen), "PadDeskDiscovery");
            discoveryThread.start();
        }
        sendAnnounce();
    }

    private void stopDiscovery() {
        closeQuietly(discoverySocket);
        discoverySocket = null;
    }

    private void discoveryLoop(long gen) {
        byte[] buf = new byte[1500];
        DatagramSocket sock = discoverySocket;
        while (running && gen == generation && sock != null) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                sock.receive(packet);
                String text = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
                JSONObject o = new JSONObject(text);
                String type = o.optString("type", "announce");
                if ("discover".equals(type)) {
                    sendAnnounceTo(packet.getAddress(), packet.getPort());
                    continue;
                }
                if (!"announce".equals(type)) continue;
                if (o.optInt("proto", 1) != NetProtocol.PROTO_VERSION) continue;
                String peerId = o.optString("deviceId", "");
                if (peerId.isEmpty() || peerId.equals(trust.identity().deviceId)) continue;
                int port = o.optInt("port", 0);
                if (port <= 0 || port > 65535) continue;
                onDiscovered(peerId, o.optString("name", "Peer"), packet.getAddress().getHostAddress(), port,
                        parseCaps(o.optString("caps", "")), o.optInt("pairing", 0) == 1, false);
            } catch (SocketTimeoutException ignored) {
            } catch (Exception e) {
                if (running && gen == generation) LogService.w(TAG, "discovery recv: " + e.getMessage());
                else break;
            }
        }
    }

    private void sendAnnounce() {
        if (!running || controlPort == 0) return;
        try {
            JSONObject pkt = announcePacket();
            byte[] data = pkt.toString().getBytes(StandardCharsets.UTF_8);
            if (data.length > 1200) {
                LogService.w(TAG, "announce packet too large: " + data.length);
                return;
            }
            DatagramSocket sock = discoverySocket;
            boolean temp = false;
            if (sock == null) {
                sock = new DatagramSocket();
                sock.setBroadcast(true);
                temp = true;
            }
            Set<String> sent = new HashSet<>();
            try {
                DatagramPacket p = new DatagramPacket(data, data.length, InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT);
                sock.send(p);
                sent.add("255.255.255.255");
            } catch (Exception ignored) {
            }
            for (String bcast : broadcastAddresses()) {
                if (sent.contains(bcast)) continue;
                try {
                    DatagramPacket p = new DatagramPacket(data, data.length, InetAddress.getByName(bcast), DISCOVERY_PORT);
                    sock.send(p);
                    sent.add(bcast);
                } catch (Exception ignored) {
                }
            }
            if (temp) sock.close();
        } catch (Exception e) {
            LogService.w(TAG, "announce failed: " + e.getMessage());
        }
    }

    private void sendAnnounceTo(InetAddress addr, int port) {
        if (!running || controlPort == 0 || addr == null) return;
        try {
            byte[] data = announcePacket().toString().getBytes(StandardCharsets.UTF_8);
            DatagramSocket sock = discoverySocket;
            boolean temp = false;
            if (sock == null) { sock = new DatagramSocket(); temp = true; }
            sock.send(new DatagramPacket(data, data.length, addr, port));
            if (temp) sock.close();
        } catch (Exception ignored) {
        }
    }

    private JSONObject announcePacket() throws Exception {
        JSONObject o = new JSONObject();
        o.put("v", 1);
        o.put("type", "announce");
        o.put("proto", NetProtocol.PROTO_VERSION);
        o.put("deviceId", trust.identity().deviceId);
        String name = deviceName.length() > 48 ? deviceName.substring(0, 48) : deviceName;
        o.put("name", name);
        o.put("roles", "host,display,input");
        o.put("caps", capsString());
        o.put("pairing", pairingWindowUntil > System.currentTimeMillis() ? 1 : 0);
        o.put("port", controlPort);
        return o;
    }

    private String capsString() {
        StringBuilder sb = new StringBuilder();
        JSONArray caps = localCapabilities();
        for (int i = 0; i < caps.length(); i++) {
            JSONObject c = caps.optJSONObject(i);
            if (c == null) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(c.optString("id")).append('@').append(c.optString("version", "1.0.0"));
        }
        return sb.toString();
    }

    private static JSONArray parseCaps(String text) {
        JSONArray arr = new JSONArray();
        if (text == null || text.isEmpty()) return arr;
        for (String part : text.split(",")) {
            String item = part.trim();
            if (item.isEmpty()) continue;
            JSONObject c = new JSONObject();
            int at = item.indexOf('@');
            try {
                if (at > 0) {
                    c.put("id", item.substring(0, at));
                    c.put("version", item.substring(at + 1));
                } else {
                    c.put("id", item);
                    c.put("version", "1.0.0");
                }
                arr.put(c);
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    private void onDiscovered(String peerId, String name, String host, int port, JSONArray caps, boolean pairing, boolean viaNsd) {
        DiscoveredPeer dp;
        boolean notify = false;
        synchronized (lock) {
            dp = discovered.get(peerId);
            long now = System.currentTimeMillis();
            if (dp == null) {
                dp = new DiscoveredPeer();
                dp.peerId = peerId;
                discovered.put(peerId, dp);
                notify = true;
            } else if (!dp.online(now)) {
                notify = true;
            }
            if (!pairing && dp.pairing) notify = true;
            dp.name = name;
            dp.host = host;
            dp.port = port;
            dp.capabilities = caps;
            dp.pairing = pairing;
            dp.lastSeen = now;
            dp.viaNsd = viaNsd;
            JSONObject peer = trust.findPeer(peerId);
            if (peer != null && peer.isNull("revokedAt")) {
                trust.updatePeerAddress(peerId, host, port);
                ReconnectState rs = reconnects.get(peerId);
                if (rs != null && rs.wantConnected && !sessionByPeer.containsKey(peerId)) {
                    rs.nextAttemptAt = 0L;
                }
            }
        }
        if (notify) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("peerId", peerId);
                payload.put("name", name);
                payload.put("host", host);
                payload.put("port", port);
                payload.put("pairing", pairing);
                emit("core.net.peer.discovered", payload);
            } catch (Exception ignored) {
            }
        }
    }

    private static List<String> broadcastAddresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress b = ia.getBroadcast();
                    if (b != null) out.add(b.getHostAddress());
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    // ---- NSD ----

    private void startNsd() {
        try {
            nsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) return;
            NsdServiceInfo info = new NsdServiceInfo();
            String clean = trust.identity().deviceId.replace("-", "");
            info.setServiceName("PadDesk-" + (clean.length() > 4 ? clean.substring(clean.length() - 4) : clean));
            info.setServiceType(SERVICE_TYPE);
            info.setPort(controlPort);
            info.setAttribute("proto", "1");
            info.setAttribute("deviceId", trust.identity().deviceId);
            String nm = deviceName.length() > 48 ? deviceName.substring(0, 48) : deviceName;
            info.setAttribute("name", nm);
            info.setAttribute("roles", "host,display,input");
            info.setAttribute("caps", capsString());
            info.setAttribute("pairing", pairingWindowUntil > System.currentTimeMillis() ? "1" : "0");
            regListener = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo s) { LogService.i(TAG, "NSD registered: " + s.getServiceName()); }
                @Override public void onRegistrationFailed(NsdServiceInfo s, int code) { LogService.w(TAG, "NSD registration failed: " + code); }
                @Override public void onServiceUnregistered(NsdServiceInfo s) {}
                @Override public void onUnregistrationFailed(NsdServiceInfo s, int code) {}
            };
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener);
        } catch (Exception e) {
            LogService.w(TAG, "NSD register unavailable: " + e.getMessage());
        }
        try {
            if (nsdManager == null) return;
            discListener = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String serviceType) {}
                @Override public void onServiceFound(NsdServiceInfo serviceInfo) {
                    try {
                        nsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                            @Override public void onResolveFailed(NsdServiceInfo s, int errorCode) {}
                            @Override public void onServiceResolved(NsdServiceInfo s) {
                                try {
                                    if (s.getHost() == null || s.getPort() <= 0) return;
                                    Map<String, byte[]> attrs = s.getAttributes();
                                    String peerId = nsdAttr(attrs, "deviceId");
                                    if (peerId.isEmpty() || peerId.equals(trust.identity().deviceId)) return;
                                    onDiscovered(peerId, nsdAttr(attrs, "name"), s.getHost().getHostAddress(), s.getPort(),
                                            parseCaps(nsdAttr(attrs, "caps")), "1".equals(nsdAttr(attrs, "pairing")), true);
                                } catch (Exception ignored) {
                                }
                            }
                        });
                    } catch (Exception ignored) {
                    }
                }
                @Override public void onServiceLost(NsdServiceInfo serviceInfo) {}
                @Override public void onDiscoveryStopped(String serviceType) {}
                @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {}
                @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
            };
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener);
        } catch (Exception e) {
            LogService.w(TAG, "NSD discovery unavailable: " + e.getMessage());
        }
    }

    private static String nsdAttr(Map<String, byte[]> attrs, String key) {
        if (attrs == null) return "";
        byte[] v = attrs.get(key);
        return v == null ? "" : new String(v, StandardCharsets.UTF_8);
    }

    private void stopNsd() {
        try {
            if (nsdManager != null && regListener != null) nsdManager.unregisterService(regListener);
        } catch (Exception ignored) {
        }
        try {
            if (nsdManager != null && discListener != null) nsdManager.stopServiceDiscovery(discListener);
        } catch (Exception ignored) {
        }
        regListener = null;
        discListener = null;
        nsdManager = null;
    }

    private void registerConnectivity() {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    LogService.i(TAG, "network available, re-announcing");
                    sendAnnounce();
                    synchronized (lock) {
                        for (ReconnectState rs : reconnects.values()) {
                            if (rs.wantConnected) rs.nextAttemptAt = 0L;
                        }
                    }
                }
                @Override public void onLost(Network network) {
                    LogService.w(TAG, "network lost");
                }
            };
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception e) {
            LogService.w(TAG, "connectivity callback unavailable: " + e.getMessage());
            networkCallback = null;
        }
    }

    private void unregisterConnectivity() {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && networkCallback != null) cm.unregisterNetworkCallback(networkCallback);
        } catch (Exception ignored) {
        }
        networkCallback = null;
    }

    // ---- scheduler: heartbeat, expiry, reconnect, announce ----

    private void startScheduler(long gen) {
        if (schedulerThread != null && schedulerThread.isAlive()) return;
        schedulerThread = new Thread(() -> {
            long lastAnnounce = 0L;
            while (running && gen == generation) {
                try { Thread.sleep(500L); } catch (InterruptedException e) { break; }
                if (!running || gen != generation) break;
                long now = System.currentTimeMillis();
                try {
                    tickScheduler(now, lastAnnounce);
                    lastAnnounce = now;
                } catch (Exception e) {
                    LogService.w(TAG, "scheduler: " + e.getMessage());
                }
            }
        }, "PadDeskNetSched");
        schedulerThread.start();
    }

    private void tickScheduler(long now, long lastAnnounce) {
        List<Session> list = new ArrayList<>();
        synchronized (lock) { list.addAll(sessions.values()); }
        for (Session s : list) {
            if (s.closed) continue;
            if (now - s.lastActivity > SESSION_TIMEOUT_MS) {
                closeSession(s, "heartbeat timeout", "PAD-NET-002");
                continue;
            }
            if (now - s.lastPing >= PING_INTERVAL_MS) {
                s.lastPing = now;
                try {
                    JSONObject ping = NetProtocol.message("ping");
                    ping.put("sessionId", s.sessionId);
                    send(s, ping);
                } catch (Exception ignored) {
                }
            }
        }
        // pairing request expiry
        List<PendingPair> expired = new ArrayList<>();
        synchronized (lock) {
            for (PendingPair p : hostPairs.values()) {
                if (p.expiresAt <= now && !p.expired && p.decision == null) {
                    synchronized (p) { p.expired = true; p.latch.countDown(); }
                    expired.add(p);
                }
            }
            for (Iterator<Map.Entry<String, ClientPair>> it = clientPairs.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, ClientPair> e = it.next();
                if (e.getValue().expiresAt + 5000L < now) {
                    closeQuietly(e.getValue().socket);
                    it.remove();
                }
            }
            for (Iterator<Map.Entry<String, DiscoveredPeer>> it = discovered.entrySet().iterator(); it.hasNext(); ) {
                if (now - it.next().getValue().lastSeen > 60000L) it.remove();
            }
            for (Iterator<Map.Entry<String, PendingStream>> it = pendingStreams.entrySet().iterator(); it.hasNext(); ) {
                if (now - it.next().getValue().createdAt > 30000L) it.remove();
            }
        }
        for (PendingPair p : expired) {
            emit("core.net.pair.expired", kv("pairId", p.pairId, "deviceId", p.peerId));
            AuditService.record(context, "net", "net.pair.expire", kv("pairId", p.pairId));
        }
        // reconnect attempts
        List<String> retryPeers = new ArrayList<>();
        synchronized (lock) {
            for (Map.Entry<String, ReconnectState> e : reconnects.entrySet()) {
                ReconnectState rs = e.getValue();
                if (!rs.wantConnected || !enabled) continue;
                if (sessionByPeer.containsKey(e.getKey())) continue;
                if (now < rs.nextAttemptAt) continue;
                long[] backoff = {1000L, 2000L, 5000L, 15000L, 30000L};
                int idx = Math.min(rs.attempts, backoff.length - 1);
                rs.attempts++;
                rs.nextAttemptAt = now + backoff[idx];
                retryPeers.add(e.getKey());
            }
        }
        for (String peerId : retryPeers) {
            Thread t = new Thread(() -> attemptConnect(peerId), "PadDeskNetReconnect");
            t.start();
        }
        if (now - lastAnnounce >= 5000L) sendAnnounce();
    }

    // ---- incoming connections ----

    private void handleConnection(Socket raw) {
        Socket socket = raw;
        try {
            socket.setSoTimeout(130000);
            byte[] certPub = null;
            if (socket instanceof SSLSocket) {
                SSLSocket ssl = (SSLSocket) socket;
                ssl.setEnabledProtocols(new String[]{"TLSv1.2"});
                ssl.startHandshake();
                certPub = NetCrypto.peerCertPublicKeyDer(ssl);
            }
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            JSONObject first = NetProtocol.read(in);
            if (first == null) { closeQuietly(socket); return; }
            String type = first.optString("type", "");
            if ("pair.request".equals(type)) {
                handleHostPair(socket, in, out, first, certPub);
            } else if ("hello".equals(type)) {
                handleHostSession(socket, in, out, first, certPub);
            } else if ("stream.attach".equals(type)) {
                handleStreamAttach(socket, in, out, first);
            } else {
                NetProtocol.writeError(out, "error", first.optString("id", ""), null,
                        "PAD-NET-004", "unknown message type", false);
                closeQuietly(socket);
            }
        } catch (Exception e) {
            LogService.w(TAG, "connection failed: " + e.getMessage());
            closeQuietly(socket);
        }
    }

    private void handleHostPair(Socket socket, BufferedInputStream in, OutputStream out, JSONObject req, byte[] certPub) throws Exception {
        String remoteIp = socket.getInetAddress() == null ? "?" : socket.getInetAddress().getHostAddress();
        long now = System.currentTimeMillis();
        String pairId = req.optString("pairId", "");
        String peerId = req.optString("deviceId", "");
        String peerName = req.optString("name", "Peer");
        if (req.optInt("protoVersion", 0) != NetProtocol.PROTO_VERSION) {
            sendPairResponse(out, pairId, false, "PAD-NET-004", "protocol version not supported");
            return;
        }
        byte[] peerPub = NetCrypto.unb64(req.optString("publicKey", ""));
        byte[] nonceP = NetCrypto.unb64(req.optString("nonce", ""));
        if (pairId.isEmpty() || pairId.length() > 64 || peerId.isEmpty() || peerId.length() > 64
                || peerName.length() > 64 || peerPub.length == 0 || peerPub.length > 512 || nonceP.length != 32) {
            sendPairResponse(out, pairId, false, "PAD-NET-003", "invalid pairing request");
            return;
        }
        try {
            NetCrypto.decodePublicKey(peerPub);
        } catch (Exception e) {
            sendPairResponse(out, pairId, false, "PAD-NET-003", "invalid public key");
            return;
        }
        if (certPub != null && !NetCrypto.constantTimeEquals(certPub, peerPub)) {
            sendPairResponse(out, pairId, false, "PAD-NET-003", "public key does not match TLS certificate");
            AuditService.record(context, "net", "net.pair.fail", new JSONObject().put("peerId", peerId).put("reason", "cert_mismatch"));
            return;
        }
        if (now > pairingWindowUntil) {
            sendPairResponse(out, pairId, false, "PAD-NET-007", "pairing window is not open");
            AuditService.record(context, "net", "net.pair.reject", new JSONObject().put("peerId", peerId).put("reason", "window_closed"));
            return;
        }
        if (isPairLocked(peerId, remoteIp, now)) {
            sendPairResponse(out, pairId, false, "PAD-NET-008", "too many failed attempts, temporarily locked");
            AuditService.record(context, "net", "net.pair.locked", new JSONObject().put("peerId", peerId));
            return;
        }
        JSONArray roles = req.optJSONArray("role");
        if (roles == null) roles = new JSONArray();
        JSONArray capabilities = req.optJSONArray("capabilities");
        if (capabilities == null) capabilities = new JSONArray();
        if (capabilities.length() > 32) capabilities = new JSONArray();

        String pin = String.format("%06d", new java.security.SecureRandom().nextInt(1000000));
        byte[] nonceH = NetCrypto.randomBytes(32);
        PendingPair pending = new PendingPair();
        pending.pairId = pairId;
        pending.peerId = peerId;
        pending.peerName = peerName;
        pending.peerFingerprint = NetCrypto.fingerprint(peerPub);
        pending.roles = roles;
        pending.capabilities = capabilities;
        pending.peerPublicKey = peerPub;
        pending.noncePeer = nonceP;
        pending.nonceHost = nonceH;
        pending.pin = pin;
        pending.state = "challenge_sent";
        pending.createdAt = now;
        pending.expiresAt = Math.min(now + PAIRING_WINDOW_MS, pairingWindowUntil);
        pending.remoteIp = remoteIp;
        pending.socket = socket;
        synchronized (lock) { hostPairs.put(pairId, pending); }

        JSONObject challenge = NetProtocol.message("pair.challenge");
        challenge.put("pairId", pairId);
        challenge.put("protoVersion", NetProtocol.PROTO_VERSION);
        challenge.put("hostDeviceId", trust.identity().deviceId);
        challenge.put("hostName", deviceName);
        challenge.put("hostPublicKey", NetCrypto.b64(trust.identity().publicKeyDer));
        challenge.put("nonce", NetCrypto.b64(nonceH));
        challenge.put("method", "pin");
        challenge.put("expiresInMs", Math.max(0L, pending.expiresAt - now));
        NetProtocol.write(out, challenge);

        JSONObject ev = new JSONObject();
        ev.put("pairId", pairId);
        ev.put("deviceId", peerId);
        ev.put("name", peerName);
        ev.put("fingerprint", pending.peerFingerprint);
        ev.put("pin", pin);
        ev.put("capabilities", capabilities);
        ev.put("expiresInMs", Math.max(0L, pending.expiresAt - now));
        emit("core.net.pair.requested", ev);
        AuditService.record(context, "net", "net.pair.request",
                new JSONObject().put("pairId", pairId).put("peerId", peerId).put("name", peerName)
                        .put("fingerprint", pending.peerFingerprint));

        try {
            long remaining = pending.expiresAt - System.currentTimeMillis();
            if (remaining <= 0) throw new SocketTimeoutException("expired");
            socket.setSoTimeout((int) Math.min(remaining + 1000, 125000));
            JSONObject prove;
            boolean proofOk = false;
            while (true) {
                prove = NetProtocol.read(in);
                if (prove == null) break;
                String t = prove.optString("type", "");
                if ("pair.prove".equals(t)) {
                    if (!pairId.equals(prove.optString("pairId", "")) || !peerId.equals(prove.optString("deviceId", ""))) {
                        proofOk = false;
                        break;
                    }
                    byte[] expected = NetCrypto.hmacSha256(pin.getBytes(StandardCharsets.UTF_8), NetCrypto.canonical(
                            peerId.getBytes(StandardCharsets.UTF_8),
                            trust.identity().deviceId.getBytes(StandardCharsets.UTF_8),
                            nonceP, nonceH, peerPub, trust.identity().publicKeyDer));
                    byte[] got = NetCrypto.unb64(prove.optString("proof", ""));
                    proofOk = NetCrypto.constantTimeEquals(expected, got);
                    break;
                }
                // ignore unrelated control messages until proof
            }
            if (!proofOk) {
                recordPairFailure(peerId, remoteIp);
                sendPairResponse(out, pairId, false, "PAD-NET-003", "invalid pairing proof");
                emit("core.net.pair.rejected", new JSONObject().put("pairId", pairId).put("deviceId", peerId));
                AuditService.record(context, "net", "net.pair.fail",
                        new JSONObject().put("pairId", pairId).put("peerId", peerId).put("reason", "bad_proof"));
                return;
            }
            synchronized (pending) { pending.state = "user_confirm"; }
            remaining = pending.expiresAt - System.currentTimeMillis();
            boolean decided = remaining > 0 && pending.latch.await(remaining, TimeUnit.MILLISECONDS);
            Boolean decision;
            boolean expiredFlag;
            synchronized (pending) {
                decision = pending.decision;
                expiredFlag = pending.expired;
            }
            if (expiredFlag || !decided) {
                sendPairResponse(out, pairId, false, "PAD-NET-007", "pairing window expired");
                emit("core.net.pair.expired", new JSONObject().put("pairId", pairId).put("deviceId", peerId));
                AuditService.record(context, "net", "net.pair.expire", new JSONObject().put("pairId", pairId));
                return;
            }
            if (decision == null || !decision) {
                sendPairResponse(out, pairId, false, "PAD-NET-003", "pairing rejected by user");
                emit("core.net.pair.rejected", new JSONObject().put("pairId", pairId).put("deviceId", peerId));
                AuditService.record(context, "net", "net.pair.reject", new JSONObject().put("pairId", pairId).put("peerId", peerId));
                return;
            }
            byte[] token = NetCrypto.randomBytes(32);
            JSONObject perms = TrustStore.defaultPermissions(capabilities);
            trust.upsertPeer(peerId, peerName, pending.peerFingerprint, roles, capabilities, perms, System.currentTimeMillis());
            trust.setSecret(peerId, token);
            trust.updatePeerAddress(peerId, remoteIp, 0);
            JSONArray scopeCaps = new JSONArray();
            for (int i = 0; i < capabilities.length(); i++) {
                Object item = capabilities.opt(i);
                String cap = item instanceof JSONObject ? ((JSONObject) item).optString("id", "") : String.valueOf(item);
                if (!cap.isEmpty()) scopeCaps.put(cap);
            }
            JSONObject resp = NetProtocol.message("pair.response");
            resp.put("pairId", pairId);
            resp.put("ok", true);
            resp.put("hostDeviceId", trust.identity().deviceId);
            resp.put("token", NetCrypto.b64(token));
            JSONObject scope = new JSONObject();
            scope.put("capabilities", scopeCaps);
            scope.put("expiresAt", JSONObject.NULL);
            resp.put("scope", scope);
            JSONObject sessionInfo = new JSONObject();
            sessionInfo.put("controlPort", controlPort);
            sessionInfo.put("tls", !compatPlaintext);
            resp.put("session", sessionInfo);
            NetProtocol.write(out, resp);
            JSONObject detail = new JSONObject();
            detail.put("peerId", peerId);
            detail.put("fingerprint", pending.peerFingerprint);
            detail.put("tokenPrefix", NetCrypto.tokenHashPrefix(token));
            AuditService.record(context, "net", "net.peer.paired", detail);
            emit("core.net.peer.paired", new JSONObject().put("peerId", peerId).put("name", peerName));
            synchronized (pending) { pending.state = "paired"; }
        } finally {
            synchronized (lock) { hostPairs.remove(pairId); }
        }
    }

    private void sendPairResponse(OutputStream out, String pairId, boolean ok, String code, String message) {
        try {
            JSONObject resp = NetProtocol.message("pair.response");
            resp.put("pairId", pairId == null ? "" : pairId);
            resp.put("ok", ok);
            resp.put("hostDeviceId", trust.identity().deviceId);
            if (!ok) resp.put("error", NetProtocol.errorObject(code, message, false));
            NetProtocol.write(out, resp);
        } catch (Exception ignored) {
        }
    }

    private boolean isPairLocked(String peerId, String ip, long now) {
        synchronized (lock) {
            FailureState a = failures.get("peer:" + peerId);
            FailureState b = failures.get("ip:" + ip);
            return (a != null && a.lockUntil > now) || (b != null && b.lockUntil > now);
        }
    }

    private void recordPairFailure(String peerId, String ip) {
        synchronized (lock) {
            bumpFailure("peer:" + peerId);
            bumpFailure("ip:" + ip);
        }
    }

    private void bumpFailure(String key) {
        FailureState f = failures.get(key);
        if (f == null) { f = new FailureState(); failures.put(key, f); }
        f.count++;
        if (f.count >= 5) {
            f.lockUntil = System.currentTimeMillis() + FAIL_LOCK_MS;
            f.count = 0;
        }
    }

    // ---- host session ----

    private void sendWelcomeError(OutputStream out, String code, String message) {
        NetProtocol.writeError(out, "welcome", "", null, code, message, false);
    }

    private void handleHostSession(Socket socket, BufferedInputStream in, OutputStream out, JSONObject first, byte[] certPub) throws Exception {
        String remoteIp = socket.getInetAddress() == null ? "?" : socket.getInetAddress().getHostAddress();
        long now = System.currentTimeMillis();
        synchronized (lock) {
            Long until = authBackoff.get(remoteIp);
            if (until != null && until > now) {
                sendWelcomeError(out, "PAD-NET-002", "temporarily blocked after auth failures");
                closeQuietly(socket);
                return;
            }
        }
        if (first.optInt("protoVersion", 0) != NetProtocol.PROTO_VERSION) {
            sendWelcomeError(out, "PAD-NET-004", "protocol version not supported");
            closeQuietly(socket);
            return;
        }
        String peerId = first.optString("deviceId", "");
        byte[] nonceP = NetCrypto.unb64(first.optString("sessionNonce", ""));
        if (peerId.isEmpty() || nonceP.length != 32) {
            sendWelcomeError(out, "PAD-NET-003", "invalid hello");
            closeQuietly(socket);
            return;
        }
        JSONObject peer = trust.findPeer(peerId);
        if (peer == null) {
            sendWelcomeError(out, "PAD-NET-003", "peer is not paired");
            closeQuietly(socket);
            return;
        }
        if (!peer.isNull("revokedAt")) {
            sendWelcomeError(out, "PAD-NET-009", "peer trust revoked");
            closeQuietly(socket);
            return;
        }
        if (certPub != null) {
            String fp = NetCrypto.fingerprint(certPub);
            if (!fp.equals(peer.optString("fingerprint", ""))) {
                sendWelcomeError(out, "PAD-NET-003", "peer certificate fingerprint changed");
                AuditService.record(context, "net", "net.session.auth_fail",
                        new JSONObject().put("peerId", peerId).put("reason", "fingerprint_changed"));
                closeQuietly(socket);
                return;
            }
        }
        if (!first.optString("auth", "").isEmpty()) {
            sendWelcomeError(out, "PAD-NET-003", "two-step hello challenge required");
            closeQuietly(socket);
            return;
        }
        byte[] nonceH = NetCrypto.randomBytes(32);
        JSONObject welcome1 = NetProtocol.message("welcome");
        welcome1.put("ok", true);
        welcome1.put("challenge", true);
        welcome1.put("hostDeviceId", trust.identity().deviceId);
        welcome1.put("hostName", deviceName);
        welcome1.put("sessionNonce", NetCrypto.b64(nonceH));
        welcome1.put("protoVersion", NetProtocol.PROTO_VERSION);
        welcome1.put("capabilities", localCapabilities());
        welcome1.put("heartbeatMs", PING_INTERVAL_MS);
        NetProtocol.write(out, welcome1);

        JSONObject second = NetProtocol.read(in);
        if (second == null || !"hello".equals(second.optString("type", ""))) {
            closeQuietly(socket);
            return;
        }
        if (second.optInt("protoVersion", 0) != NetProtocol.PROTO_VERSION) {
            sendWelcomeError(out, "PAD-NET-004", "protocol version not supported");
            closeQuietly(socket);
            return;
        }
        if (!peerId.equals(second.optString("deviceId", ""))) {
            sendWelcomeError(out, "PAD-NET-003", "device mismatch");
            closeQuietly(socket);
            return;
        }
        byte[] token = trust.getSecret(peerId);
        if (token == null) {
            sendWelcomeError(out, "PAD-NET-003", "peer secret missing");
            closeQuietly(socket);
            return;
        }
        byte[] expected = NetCrypto.hmacSha256(token, NetCrypto.canonical(
                peerId.getBytes(StandardCharsets.UTF_8),
                trust.identity().deviceId.getBytes(StandardCharsets.UTF_8),
                nonceP, nonceH, NetCrypto.intBytes(NetProtocol.PROTO_VERSION)));
        byte[] got = NetCrypto.unb64(second.optString("auth", ""));
        if (!NetCrypto.constantTimeEquals(expected, got)) {
            recordAuthFailure(remoteIp);
            sendWelcomeError(out, "PAD-NET-003", "authentication failed");
            AuditService.record(context, "net", "net.session.auth_fail",
                    new JSONObject().put("peerId", peerId).put("ip", remoteIp));
            emit("core.net.session.error", new JSONObject().put("peerId", peerId).put("code", "PAD-NET-003"));
            closeQuietly(socket);
            return;
        }
        synchronized (lock) {
            int count = 0;
            for (Session existing : sessions.values()) if (peerId.equals(existing.peerId)) count++;
            if (count >= MAX_PEER_SESSIONS) {
                sendWelcomeError(out, "PAD-NET-005", "too many concurrent sessions");
                closeQuietly(socket);
                return;
            }
        }
        String sessionId = "sess-" + NetCrypto.randomHex(8);
        Session s = new Session(sessionId, peerId, socket, in, out, false);
        s.tls = !compatPlaintext;
        s.host = remoteIp;
        s.port = socket.getPort();
        s.capabilities = second.optJSONArray("capabilities") == null ? new JSONArray() : second.optJSONArray("capabilities");
        s.lastActivity = System.currentTimeMillis();
        s.lastPing = s.lastActivity;
        synchronized (lock) {
            sessions.put(sessionId, s);
            sessionByPeer.put(peerId, s);
        }
        JSONObject welcome2 = NetProtocol.message("welcome");
        welcome2.put("ok", true);
        welcome2.put("sessionId", sessionId);
        welcome2.put("hostDeviceId", trust.identity().deviceId);
        welcome2.put("protoVersion", NetProtocol.PROTO_VERSION);
        JSONArray caps = new JSONArray();
        JSONArray local = localCapabilities();
        for (int i = 0; i < local.length(); i++) {
            JSONObject c = local.optJSONObject(i);
            if (c != null) caps.put(c.optString("id"));
        }
        welcome2.put("capabilities", caps);
        welcome2.put("heartbeatMs", PING_INTERVAL_MS);
        NetProtocol.write(out, welcome2);
        trust.touchPeer(peerId);
        emit("core.net.session.opened", new JSONObject().put("sessionId", sessionId).put("peerId", peerId));
        emit("core.net.peer.connected", new JSONObject().put("sessionId", sessionId).put("peerId", peerId));
        AuditService.record(context, "net", "net.session.open", new JSONObject().put("peerId", peerId).put("sessionId", sessionId));
        socket.setSoTimeout((int) SESSION_TIMEOUT_MS + 5000);
        sessionLoop(s);
    }

    private void recordAuthFailure(String ip) {
        synchronized (lock) {
            int count = 0;
            FailureState f = failures.get("auth:" + ip);
            if (f == null) { f = new FailureState(); failures.put("auth:" + ip, f); }
            f.count++;
            count = f.count;
            if (count >= 3) {
                authBackoff.put(ip, System.currentTimeMillis() + 30000L);
                f.count = 0;
            }
        }
    }

    private void sessionLoop(Session s) {
        try {
            while (running && !s.closed) {
                JSONObject msg = NetProtocol.read(s.in);
                if (msg == null) break;
                s.lastActivity = System.currentTimeMillis();
                String type = msg.optString("type", "");
                if ("ping".equals(type)) {
                    JSONObject pong = NetProtocol.message("pong");
                    pong.put("id", msg.optString("id", ""));
                    pong.put("sessionId", s.sessionId);
                    send(s, pong);
                } else if ("pong".equals(type)) {
                    s.lastPong = System.currentTimeMillis();
                } else if ("bye".equals(type)) {
                    break;
                } else if ("rpc.request".equals(type)) {
                    handleRemoteRpc(s, msg);
                } else if ("stream.open".equals(type)) {
                    handleStreamOpen(s, msg);
                } else if ("stream.pause".equals(type) || "stream.resume".equals(type) || "stream.close".equals(type)) {
                    // control acknowledgements from peer for host-initiated streams
                } else if ("stream.accept".equals(type) || "stream.reject".equals(type)) {
                    handleStreamOpenResponse(s, msg);
                } else if ("rpc.response".equals(type) || "rpc.error".equals(type)) {
                    handleRpcResponse(s, msg);
                } else if ("event".equals(type)) {
                    // peer-published event; forward to local event bus
                    try {
                        events.publish("peer:" + s.peerId, "core.net.peer.event", msg.optJSONObject("payload"));
                    } catch (Exception ignored) {
                    }
                } else if (msg.has("id")) {
                    NetProtocol.writeError(s.out, "rpc.error", msg.optString("id", ""), s.sessionId,
                            "PAD-CAP-001", "unknown message type: " + type, false);
                }
            }
        } catch (Exception e) {
            if (!s.closed && running) LogService.w(TAG, "session " + s.sessionId + " ended: " + e.getMessage());
        } finally {
            closeSession(s, "closed", null);
        }
    }

    private static void send(Session s, JSONObject msg) {
        if (s == null || s.closed) return;
        synchronized (s.outLock) {
            try {
                NetProtocol.write(s.out, msg);
            } catch (Exception e) {
                s.closed = true;
                closeQuietly(s.socket);
            }
        }
    }

    private void closeSession(Session s, String reason, String errorCode) {
        if (s == null) return;
        boolean first;
        synchronized (s) {
            first = !s.closed;
            s.closed = true;
        }
        if (!first) return;
        synchronized (lock) {
            sessions.remove(s.sessionId);
            if (s.peerId != null && sessionByPeer.get(s.peerId) == s) sessionByPeer.remove(s.peerId);
            List<String> removeStreams = new ArrayList<>();
            for (StreamReceiver r : streams.values()) {
                if (r.session == s) removeStreams.add(r.streamId);
            }
            for (String id : removeStreams) streams.remove(id);
            for (Iterator<Map.Entry<String, PendingStream>> it = pendingStreams.entrySet().iterator(); it.hasNext(); ) {
                if (it.next().getValue().session == s) it.remove();
            }
        }
        closeQuietly(s.socket);
        synchronized (s.pendingRpcs) {
            for (PendingRpc p : s.pendingRpcs.values()) {
                p.response = null;
                p.latch.countDown();
            }
            s.pendingRpcs.clear();
        }
        synchronized (s.pendingStreamOpens) {
            for (PendingStreamOpen p : s.pendingStreamOpens.values()) {
                p.response = null;
                p.latch.countDown();
            }
            s.pendingStreamOpens.clear();
        }
        try {
            JSONObject payload = new JSONObject();
            payload.put("sessionId", s.sessionId);
            payload.put("peerId", s.peerId);
            payload.put("reason", reason == null ? "" : reason);
            emit("core.net.session.closed", payload);
            emit("core.net.peer.disconnected", payload);
            if (errorCode != null) {
                JSONObject err = new JSONObject();
                err.put("peerId", s.peerId);
                err.put("sessionId", s.sessionId);
                err.put("code", errorCode);
                emit("core.net.session.error", err);
            }
        } catch (Exception ignored) {
        }
        AuditService.record(context, "net", "net.session.close",
                kv("peerId", s.peerId, "sessionId", s.sessionId, "reason", reason == null ? "" : reason));
        if (s.client) {
            synchronized (lock) {
                ReconnectState rs = reconnects.get(s.peerId);
                if (rs != null && rs.wantConnected && enabled) {
                    rs.nextAttemptAt = System.currentTimeMillis() + 1000L;
                }
            }
        }
    }

    // ---- remote RPC ----

    private void handleRemoteRpc(Session s, JSONObject msg) {
        String id = msg.optString("id", "");
        String method = msg.optString("method", "");
        JSONObject payload = msg.optJSONObject("payload");
        if (payload == null) payload = new JSONObject();
        long now = System.currentTimeMillis();
        synchronized (s.rpcCache) {
            CachedRpc cached = s.rpcCache.get(id);
            if (cached != null && now - cached.ts < 30000L) {
                send(s, cached.response);
                return;
            }
            if (s.rpcCache.size() > 64) {
                Iterator<Map.Entry<String, CachedRpc>> it = s.rpcCache.entrySet().iterator();
                while (it.hasNext()) { it.next(); it.remove(); break; }
            }
        }
        synchronized (s.rateWindow) {
            while (!s.rateWindow.isEmpty() && now - s.rateWindow.peekFirst() > 1000L) s.rateWindow.pollFirst();
            if (s.rateWindow.size() >= RPC_RATE_LIMIT) {
                JSONObject err = NetProtocol.errorMessage("rpc.error", id, s.sessionId, "PAD-NET-005", "RPC rate limit exceeded", true);
                send(s, err);
                return;
            }
            s.rateWindow.addLast(now);
        }
        JSONObject response;
        try {
            JSONObject peer = trust.findPeer(s.peerId);
            if (peer == null) {
                response = NetProtocol.errorMessage("rpc.error", id, s.sessionId, "PAD-NET-009", "peer not trusted", false);
            } else if (!peer.isNull("revokedAt")) {
                response = NetProtocol.errorMessage("rpc.error", id, s.sessionId, "PAD-NET-009", "peer trust revoked", false);
            } else if ("device.info".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("deviceId", trust.identity().deviceId);
                result.put("name", deviceName);
                result.put("version", ModuleStore.FRAMEWORK_VERSION);
                result.put("fingerprint", trust.identity().fingerprint);
                result.put("capabilities", localCapabilities());
                response = NetProtocol.message("rpc.response");
                response.put("id", id);
                response.put("sessionId", s.sessionId);
                response.put("ok", true);
                response.put("result", result);
            } else if ("net.echo".equals(method)) {
                JSONObject result = new JSONObject();
                result.put("echo", payload);
                result.put("peerId", s.peerId);
                response = NetProtocol.message("rpc.response");
                response.put("id", id);
                response.put("sessionId", s.sessionId);
                response.put("ok", true);
                response.put("result", result);
            } else if (method.startsWith("module.")) {
                response = handleModuleRpc(s, peer, id, method, payload);
            } else if ("display.brightness.get".equals(method)) {
                if (!TrustStore.isPeerCapabilityGranted(peer, "display.brightness")) {
                    response = NetProtocol.errorMessage("rpc.error", id, s.sessionId, "PAD-PRM-001", "peer capability not granted: display.brightness", false);
                } else {
                    response = NetProtocol.errorMessage("rpc.error", id, s.sessionId, "PAD-CAP-001", "capability not available", false);
                }
            } else {
                response = NetProtocol.errorMessage("rpc.error", id, s.sessionId, "PAD-CAP-001", "capability not available: " + method, false);
            }
        } catch (Exception e) {
            response = NetProtocol.errorMessage("rpc.error", id, s.sessionId, "PAD-RUN-004", "rpc failed: " + e.getMessage(), true);
        }
        synchronized (s.rpcCache) { s.rpcCache.put(id, new CachedRpc(response, now)); }
        send(s, response);
        try {
            AuditService.record(context, s.peerId, "net.rpc",
                    new JSONObject().put("method", method).put("ok", response.optBoolean("ok", false)));
        } catch (Exception ignored) {
        }
    }

    private JSONObject handleModuleRpc(Session s, JSONObject peer, String id, String method, JSONObject payload) throws Exception {
        String requiredCap;
        if ("module.list".equals(method) || "module.logs".equals(method)) {
            requiredCap = "module.inspect";
        } else if ("module.deploy.begin".equals(method) || "module.deploy.commit".equals(method)
                || "module.deploy.abort".equals(method) || "module.remove".equals(method)) {
            requiredCap = "module.deploy";
        } else {
            return NetProtocol.errorMessage("rpc.error", id, s.sessionId, "PAD-CAP-001",
                    "capability not available: " + method, false);
        }
        if (!TrustStore.isPeerCapabilityGranted(peer, requiredCap)) {
            return NetProtocol.errorMessage("rpc.error", id, s.sessionId, "PAD-PRM-001",
                    "peer capability not granted: " + requiredCap, false);
        }
        try {
            JSONObject result;
            if ("module.list".equals(method)) result = moduleInstaller.list();
            else if ("module.logs".equals(method)) result = moduleInstaller.logs(payload);
            else if ("module.deploy.begin".equals(method)) result = moduleInstaller.begin(s.peerId, payload);
            else if ("module.deploy.commit".equals(method)) result = moduleInstaller.commit(s.peerId, payload);
            else if ("module.deploy.abort".equals(method)) {
                moduleInstaller.abort(payload.optString("uploadId", ""));
                result = new JSONObject().put("aborted", true);
            } else {
                result = moduleInstaller.remove(s.peerId, payload);
            }
            JSONObject resp = NetProtocol.message("rpc.response");
            resp.put("id", id);
            resp.put("sessionId", s.sessionId);
            resp.put("ok", true);
            resp.put("result", result);
            return resp;
        } catch (ModuleInstaller.DeployException e) {
            return NetProtocol.errorMessage("rpc.error", id, s.sessionId, e.code, e.getMessage(), e.retryable);
        } catch (Exception e) {
            return NetProtocol.errorMessage("rpc.error", id, s.sessionId, "PAD-RUN-004",
                    "module rpc failed: " + e.getMessage(), true);
        }
    }

    private void handleRpcResponse(Session s, JSONObject msg) {
        String id = msg.optString("id", "");
        PendingRpc p;
        synchronized (s.pendingRpcs) { p = s.pendingRpcs.get(id); }
        if (p == null) return;
        p.response = msg;
        p.latch.countDown();
    }

    // ---- streams ----

    private void handleStreamOpen(Session s, JSONObject msg) {
        String id = msg.optString("id", "");
        String kind = msg.optString("kind", "file");
        JSONObject params = msg.optJSONObject("params");
        JSONObject peer = trust.findPeer(s.peerId);
        boolean allowed;
        if ("module.package".equals(kind)) {
            allowed = TrustStore.isPeerCapabilityGranted(peer, "module.deploy");
            if (allowed) {
                String uploadId = params == null ? "" : params.optString("uploadId", "");
                if (!moduleInstaller.canAttach(uploadId, s.peerId)) {
                    send(s, NetProtocol.errorMessage("stream.reject", id, s.sessionId,
                            "PAD-PKG-001", "unknown or already used uploadId", false));
                    return;
                }
            }
        } else {
            allowed = TrustStore.isPeerCapabilityGranted(peer, "display.capture")
                    || TrustStore.isPeerCapabilityGranted(peer, "display.present")
                    || TrustStore.isPeerCapabilityGranted(peer, "bridge.stream");
        }
        if (!allowed) {
            send(s, NetProtocol.errorMessage("stream.reject", id, s.sessionId, "PAD-PRM-001", "peer not granted stream capability", false));
            return;
        }
        synchronized (lock) {
            int count = 0;
            for (StreamReceiver r : streams.values()) if (r.session == s && !r.closed) count++;
            for (PendingStream p : pendingStreams.values()) if (p.session == s) count++;
            if (count >= MAX_STREAMS_PER_PEER) {
                send(s, NetProtocol.errorMessage("stream.reject", id, s.sessionId, "PAD-NET-005", "too many streams", true));
                return;
            }
        }
        int num = ++streamCounter;
        String streamId = String.valueOf(num);
        String token = NetCrypto.randomHex(16);
        PendingStream ps = new PendingStream();
        ps.streamId = streamId;
        ps.streamNum = num;
        ps.token = token;
        ps.session = s;
        ps.peerId = s.peerId;
        ps.kind = msg.optString("kind", "file");
        ps.params = msg.optJSONObject("params");
        ps.createdAt = System.currentTimeMillis();
        synchronized (lock) { pendingStreams.put(streamId, ps); }
        try {
            JSONObject accept = NetProtocol.message("stream.accept");
            accept.put("id", id);
            accept.put("sessionId", s.sessionId);
            accept.put("streamId", streamId);
            accept.put("token", token);
            accept.put("controlPort", controlPort);
            accept.put("tls", !compatPlaintext);
            accept.put("headerBytes", NetProtocol.STREAM_HEADER_BYTES);
            accept.put("maxFrameBytes", NetProtocol.STREAM_MAX_FRAME);
            send(s, accept);
            AuditService.record(context, s.peerId, "net.stream.open",
                    new JSONObject().put("streamId", streamId).put("kind", ps.kind));
        } catch (Exception ignored) {
        }
    }

    private void handleStreamAttach(Socket socket, BufferedInputStream in, OutputStream out, JSONObject first) throws Exception {
        String streamId = first.optString("streamId", "");
        String token = first.optString("token", "");
        PendingStream ps;
        synchronized (lock) {
            ps = pendingStreams.get(streamId);
            if (ps != null && (System.currentTimeMillis() - ps.createdAt > 30000L || !NetCrypto.constantTimeEquals(
                    token.getBytes(StandardCharsets.UTF_8), ps.token.getBytes(StandardCharsets.UTF_8)))) {
                ps = null;
            }
            if (ps != null) pendingStreams.remove(streamId);
        }
        if (ps == null) {
            NetProtocol.writeError(out, "stream.reject", "", null, "PAD-NET-003", "invalid stream token", false);
            closeQuietly(socket);
            return;
        }
        StreamReceiver receiver = new StreamReceiver(streamId, ps.streamNum, ps.session, ps.kind, ps.params);
        if ("module.package".equals(ps.kind)) {
            String uploadId = ps.params == null ? "" : ps.params.optString("uploadId", "");
            if (!moduleInstaller.bindStream(uploadId, streamId, ps.peerId)) {
                NetProtocol.writeError(out, "stream.reject", "", null, "PAD-PKG-001",
                        "upload unavailable or already attached", false);
                closeQuietly(socket);
                return;
            }
            receiver.uploadId = uploadId;
        }
        JSONObject accept = NetProtocol.message("stream.accept");
        accept.put("ok", true);
        accept.put("streamId", streamId);
        NetProtocol.write(out, accept);
        synchronized (lock) { streams.put(streamId, receiver); }
        socket.setSoTimeout(0);
        try {
            while (running && !receiver.closed) {
                byte[] header = NetProtocol.readFully(in, NetProtocol.STREAM_HEADER_BYTES);
                int magic = ((header[0] & 0xff) << 8) | (header[1] & 0xff);
                int version = header[2] & 0xff;
                int flags = header[3] & 0xff;
                int sid = ((header[4] & 0xff) << 24) | ((header[5] & 0xff) << 16) | ((header[6] & 0xff) << 8) | (header[7] & 0xff);
                int seq = ((header[8] & 0xff) << 24) | ((header[9] & 0xff) << 16) | ((header[10] & 0xff) << 8) | (header[11] & 0xff);
                long ts = 0;
                for (int i = 12; i < 20; i++) ts = (ts << 8) | (header[i] & 0xff);
                int payloadLen = ((header[20] & 0xff) << 24) | ((header[21] & 0xff) << 16) | ((header[22] & 0xff) << 8) | (header[23] & 0xff);
                if (magic != NetProtocol.STREAM_MAGIC || version != NetProtocol.PROTO_VERSION) {
                    LogService.w(TAG, "bad stream header magic/version");
                    break;
                }
                if (sid != ps.streamNum) {
                    LogService.w(TAG, "stream id mismatch in frame: " + sid);
                    break;
                }
                if (payloadLen < 0 || payloadLen > NetProtocol.STREAM_MAX_FRAME) {
                    LogService.w(TAG, "stream frame too large: " + payloadLen);
                    break;
                }
                byte[] payload = payloadLen == 0 ? new byte[0] : NetProtocol.readFully(in, payloadLen);
                if (receiver.uploadId != null) moduleInstaller.appendFrame(receiver.uploadId, payload);
                receiver.onFrame(flags, seq, ts, payload);
            }
        } catch (Exception e) {
            if (!receiver.closed) LogService.w(TAG, "stream " + streamId + " ended: " + e.getMessage());
        } finally {
            synchronized (receiver) { receiver.closed = true; receiver.socket = socket; }
            if (receiver.uploadId != null) moduleInstaller.finishUpload(receiver.uploadId);
        }
    }

    private void handleStreamOpenResponse(Session s, JSONObject msg) {
        String id = msg.optString("id", "");
        PendingStreamOpen p;
        synchronized (s.pendingStreamOpens) { p = s.pendingStreamOpens.get(id); }
        if (p == null) return;
        p.response = msg;
        p.latch.countDown();
    }

    public JSONObject openStream(String peerId, String kind, JSONObject params) {
        Session s;
        synchronized (lock) { s = sessionByPeer.get(peerId); }
        if (s == null || s.closed) return okError("PAD-NET-002", "peer not connected", true);
        String id = "so-" + NetCrypto.randomHex(6);
        PendingStreamOpen p = new PendingStreamOpen();
        synchronized (s.pendingStreamOpens) { s.pendingStreamOpens.put(id, p); }
        try {
            JSONObject req = NetProtocol.message("stream.open");
            req.put("id", id);
            req.put("sessionId", s.sessionId);
            req.put("kind", kind == null ? "file" : kind);
            req.put("params", params == null ? new JSONObject() : params);
            send(s, req);
            if (!p.latch.await(10000, TimeUnit.MILLISECONDS) || p.response == null) {
                return okError("PAD-CAP-004", "stream open timeout", true);
            }
            JSONObject resp = p.response;
            if (!"stream.accept".equals(resp.optString("type", "")) || !resp.optBoolean("ok", true)) {
                JSONObject err = resp.optJSONObject("error");
                return okError(err != null ? err.optString("code", "PAD-NET-005") : "PAD-NET-005",
                        err != null ? err.optString("message", "stream rejected") : "stream rejected", true);
            }
            String streamId = resp.optString("streamId", "");
            String token = resp.optString("token", "");
            int port = resp.optInt("controlPort", s.port);
            boolean tls = resp.optBoolean("tls", s.tls);
            Socket streamSocket = openClientSocket(s.host, port, 8000, tls);
            BufferedInputStream sin = new BufferedInputStream(streamSocket.getInputStream());
            OutputStream sout = streamSocket.getOutputStream();
            JSONObject attach = NetProtocol.message("stream.attach");
            attach.put("streamId", streamId);
            attach.put("token", token);
            NetProtocol.write(sout, attach);
            streamSocket.setSoTimeout(8000);
            JSONObject ack = NetProtocol.read(sin);
            if (ack == null || !ack.optBoolean("ok", false)) {
                closeQuietly(streamSocket);
                return okError("PAD-NET-003", "stream attach rejected", false);
            }
            ClientStream cs = new ClientStream();
            cs.streamId = streamId;
            cs.streamNum = parseStreamNum(streamId);
            cs.session = s;
            cs.socket = streamSocket;
            cs.out = sout;
            synchronized (lock) { clientStreams.put(streamId, cs); }
            JSONObject result = new JSONObject();
            result.put("streamId", streamId);
            result.put("headerBytes", NetProtocol.STREAM_HEADER_BYTES);
            result.put("maxFrameBytes", NetProtocol.STREAM_MAX_FRAME);
            return okResult(result);
        } catch (Exception e) {
            return okError("PAD-NET-002", "stream open failed: " + e.getMessage(), true);
        } finally {
            synchronized (s.pendingStreamOpens) { s.pendingStreamOpens.remove(id); }
        }
    }

    public JSONObject sendStreamFrame(String streamId, byte[] payload, int flags) {
        ClientStream cs;
        synchronized (lock) { cs = clientStreams.get(streamId); }
        if (cs == null) return okError("PAD-NET-002", "stream not open", false);
        if (payload == null) payload = new byte[0];
        if (payload.length > NetProtocol.STREAM_MAX_FRAME) return okError("PAD-NET-005", "frame too large", false);
        synchronized (cs) {
            try {
                int seq = ++cs.seq;
                byte[] header = new byte[NetProtocol.STREAM_HEADER_BYTES];
                header[0] = (byte) (NetProtocol.STREAM_MAGIC >>> 8);
                header[1] = (byte) NetProtocol.STREAM_MAGIC;
                header[2] = (byte) NetProtocol.PROTO_VERSION;
                header[3] = (byte) flags;
                putInt(header, 4, cs.streamNum);
                putInt(header, 8, seq);
                long ts = System.currentTimeMillis();
                for (int i = 0; i < 8; i++) header[12 + i] = (byte) (ts >>> (56 - 8 * i));
                putInt(header, 20, payload.length);
                cs.out.write(header);
                cs.out.write(payload);
                cs.out.flush();
                JSONObject result = new JSONObject();
                result.put("seq", seq);
                result.put("bytes", payload.length);
                return okResult(result);
            } catch (Exception e) {
                return okError("PAD-NET-002", "stream send failed: " + e.getMessage(), true);
            }
        }
    }

    public JSONObject closeStream(String streamId) {
        ClientStream cs;
        synchronized (lock) { cs = clientStreams.remove(streamId); }
        if (cs != null) {
            closeQuietly(cs.socket);
            try {
                JSONObject close = NetProtocol.message("stream.close");
                close.put("streamId", streamId);
                close.put("sessionId", cs.session.sessionId);
                send(cs.session, close);
            } catch (Exception ignored) {
            }
            return okResult(kv("streamId", streamId, "closed", true));
        }
        StreamReceiver r;
        synchronized (lock) { r = streams.remove(streamId); }
        if (r != null) {
            synchronized (r) { r.closed = true; }
            try {
                JSONObject close = NetProtocol.message("stream.close");
                close.put("streamId", streamId);
                close.put("sessionId", r.session.sessionId);
                send(r.session, close);
            } catch (Exception ignored) {
            }
            return okResult(kv("streamId", streamId, "closed", true));
        }
        return okError("PAD-CAP-001", "unknown stream: " + streamId, false);
    }

    public JSONObject readStream(String streamId) {
        StreamReceiver r;
        synchronized (lock) { r = streams.get(streamId); }
        if (r == null) return okError("PAD-CAP-001", "unknown stream: " + streamId, false);
        JSONObject res = new JSONObject();
        try {
            Frame frame = null;
            boolean resume = false;
            synchronized (r) {
                frame = r.queue.pollFirst();
                if (frame == null) {
                    res.put("empty", true);
                    res.put("streamId", streamId);
                    res.put("stats", r.statsJson());
                    return okResult(res);
                }
                if (r.paused && r.queue.size() < MAX_QUEUE_FRAMES / 2) {
                    r.paused = false;
                    r.pausedDrops = 0;
                    resume = true;
                }
            }
            res.put("streamId", streamId);
            res.put("flags", frame.flags);
            res.put("seq", frame.seq);
            res.put("ts", frame.ts);
            res.put("byteLength", frame.data.length);
            res.put("data", NetCrypto.b64(frame.data));
            synchronized (r) { res.put("stats", r.statsJson()); }
            if (resume) {
                try {
                    JSONObject msg = NetProtocol.message("stream.resume");
                    msg.put("streamId", streamId);
                    msg.put("sessionId", r.session.sessionId);
                    send(r.session, msg);
                } catch (Exception ignored) {
                }
            }
            return okResult(res);
        } catch (Exception e) {
            return okError("PAD-RUN-004", "stream read failed: " + e.getMessage(), true);
        }
    }

    public JSONObject streamStatus() {
        JSONArray arr = new JSONArray();
        synchronized (lock) {
            for (StreamReceiver r : streams.values()) arr.put(r.statsJson());
        }
        try {
            return okResult(new JSONObject().put("streams", arr));
        } catch (Exception e) {
            return okError("PAD-RUN-004", "stream status failed", true);
        }
    }

    // ---- client session / reconnect ----

    private void attemptConnect(String peerId) {
        try {
            connectPeerNow(peerId);
        } catch (Exception e) {
            LogService.w(TAG, "connect " + peerId + " failed: " + e.getMessage());
            synchronized (lock) {
                ReconnectState rs = reconnects.get(peerId);
                if (rs != null) rs.lastError = e.getMessage() == null ? "connect failed" : e.getMessage();
            }
        }
    }

    private void connectPeerNow(String peerId) throws Exception {
        JSONObject peer = trust.findPeer(peerId);
        if (peer == null) throw new IOException("peer not found");
        if (!peer.isNull("revokedAt")) throw new IOException("peer revoked");
        byte[] token = trust.getSecret(peerId);
        if (token == null) throw new IOException("peer secret missing");
        String host = peer.optString("lastHost", "");
        int port = peer.optInt("lastPort", 0);
        if (host.isEmpty() || port <= 0) {
            synchronized (lock) {
                DiscoveredPeer dp = discovered.get(peerId);
                if (dp != null) { host = dp.host; port = dp.port; }
            }
        }
        if (host.isEmpty() || port <= 0) throw new IOException("peer address unknown");
        if (!enabled) throw new IOException("LAN disabled");
        Socket socket = null;
        try {
            socket = openClientSocket(host, port, 8000);
            if (!(socket instanceof SSLSocket) && compatPlaintext) {
                // plaintext compatibility mode: remote host is expected to be plaintext as well
            }
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            byte[] nonceP = NetCrypto.randomBytes(32);
            JSONObject hello = NetProtocol.message("hello");
            hello.put("protoVersion", NetProtocol.PROTO_VERSION);
            hello.put("deviceId", trust.identity().deviceId);
            hello.put("name", deviceName);
            hello.put("sessionNonce", NetCrypto.b64(nonceP));
            JSONArray roles = new JSONArray();
            roles.put("peer"); roles.put("display"); roles.put("input");
            hello.put("role", roles);
            hello.put("capabilities", localCapabilities());
            hello.put("auth", "");
            NetProtocol.write(out, hello);
            socket.setSoTimeout(10000);
            JSONObject w1 = NetProtocol.read(in);
            if (w1 == null || !"welcome".equals(w1.optString("type", ""))) throw new IOException("no welcome");
            if (!w1.optBoolean("ok", false)) {
                JSONObject err = w1.optJSONObject("error");
                throw new IOException(err != null ? err.optString("code", "PAD-NET-003") + ": " + err.optString("message", "handshake failed") : "handshake failed");
            }
            if (w1.optInt("protoVersion", 0) != NetProtocol.PROTO_VERSION) throw new IOException("PAD-NET-004: protocol mismatch");
            String hostId = w1.optString("hostDeviceId", "");
            if (!hostId.equals(peerId)) throw new IOException("PAD-NET-003: host identity mismatch");
            if (socket instanceof SSLSocket) {
                byte[] certPub = NetCrypto.peerCertPublicKeyDer((SSLSocket) socket);
                if (certPub == null || !NetCrypto.fingerprint(certPub).equals(peer.optString("fingerprint", ""))) {
                    throw new IOException("PAD-NET-003: certificate fingerprint mismatch");
                }
            }
            byte[] nonceH = NetCrypto.unb64(w1.optString("sessionNonce", ""));
            if (nonceH.length != 32) throw new IOException("PAD-NET-003: invalid host nonce");
            byte[] auth = NetCrypto.hmacSha256(token, NetCrypto.canonical(
                    trust.identity().deviceId.getBytes(StandardCharsets.UTF_8),
                    hostId.getBytes(StandardCharsets.UTF_8),
                    nonceP, nonceH, NetCrypto.intBytes(NetProtocol.PROTO_VERSION)));
            JSONObject hello2 = NetProtocol.message("hello");
            hello2.put("protoVersion", NetProtocol.PROTO_VERSION);
            hello2.put("deviceId", trust.identity().deviceId);
            hello2.put("name", deviceName);
            hello2.put("sessionNonce", NetCrypto.b64(nonceP));
            hello2.put("role", roles);
            hello2.put("capabilities", localCapabilities());
            hello2.put("auth", NetCrypto.b64(auth));
            NetProtocol.write(out, hello2);
            JSONObject w2 = NetProtocol.read(in);
            if (w2 == null || !"welcome".equals(w2.optString("type", ""))) throw new IOException("no welcome");
            if (!w2.optBoolean("ok", false)) {
                JSONObject err = w2.optJSONObject("error");
                String code = err != null ? err.optString("code", "PAD-NET-003") : "PAD-NET-003";
                String message = err != null ? err.optString("message", "auth failed") : "auth failed";
                throw new IOException(code + ": " + message);
            }
            String sessionId = w2.optString("sessionId", "");
            Session s = new Session(sessionId, peerId, socket, in, out, true);
            s.host = host;
            s.port = port;
            s.tls = socket instanceof SSLSocket;
            s.capabilities = w2.optJSONArray("capabilities") == null ? new JSONArray() : w2.optJSONArray("capabilities");
            s.lastActivity = System.currentTimeMillis();
            s.lastPing = s.lastActivity;
            Session old = null;
            synchronized (lock) {
                old = sessionByPeer.get(peerId);
                sessions.put(sessionId, s);
                sessionByPeer.put(peerId, s);
                ReconnectState rs = reconnects.get(peerId);
                if (rs == null) { rs = new ReconnectState(); reconnects.put(peerId, rs); }
                rs.attempts = 0;
                rs.lastError = "";
                activeAddresses.add(peerId);
            }
            if (old != null && old != s) closeSession(old, "replaced", null);
            trust.touchPeer(peerId);
            emit("core.net.session.opened", new JSONObject().put("sessionId", sessionId).put("peerId", peerId));
            emit("core.net.peer.connected", new JSONObject().put("sessionId", sessionId).put("peerId", peerId));
            AuditService.record(context, "net", "net.session.open",
                    new JSONObject().put("peerId", peerId).put("sessionId", sessionId).put("direction", "client"));
            socket.setSoTimeout((int) SESSION_TIMEOUT_MS + 5000);
            final Session fs = s;
            Thread t = new Thread(() -> sessionLoop(fs), "PadDeskNetSession");
            t.start();
        } catch (Exception e) {
            closeQuietly(socket);
            throw e;
        }
    }

    // ---- socket helpers ----

    private Socket openClientSocket(String host, int port, int timeoutMs) throws Exception {
        if (compatPlaintext) {
            try {
                return openPlainSocket(host, port, timeoutMs);
            } catch (Exception e) {
                // fall through to TLS attempt only if plain failed to connect? Prefer explicit compat mode
                throw e;
            }
        }
        return openTlsSocket(host, port, timeoutMs);
    }

    private Socket openClientSocket(String host, int port, int timeoutMs, boolean tls) throws Exception {
        return tls ? openTlsSocket(host, port, timeoutMs) : openPlainSocket(host, port, timeoutMs);
    }

    private Socket openPlainSocket(String host, int port, int timeoutMs) throws Exception {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), timeoutMs);
        s.setSoTimeout(timeoutMs);
        return s;
    }

    private Socket openTlsSocket(String host, int port, int timeoutMs) throws Exception {
        if (clientSsl == null) clientSsl = NetCrypto.clientSslContext(trust.identity().keyPair, trust.identity().certificate);
        SSLSocket ssl = (SSLSocket) clientSsl.getSocketFactory().createSocket();
        ssl.setEnabledProtocols(new String[]{"TLSv1.2"});
        ssl.connect(new InetSocketAddress(host, port), timeoutMs);
        ssl.setSoTimeout(timeoutMs);
        ssl.startHandshake();
        return ssl;
    }

    private static void closeQuietly(Socket s) {
        try { if (s != null) s.close(); } catch (Exception ignored) {}
    }

    private static void closeQuietly(ServerSocket s) {
        try { if (s != null) s.close(); } catch (Exception ignored) {}
    }

    private static void closeQuietly(DatagramSocket s) {
        try { if (s != null) s.close(); } catch (Exception ignored) {}
    }

    private static void putInt(byte[] buf, int off, int v) {
        buf[off] = (byte) (v >>> 24);
        buf[off + 1] = (byte) (v >>> 16);
        buf[off + 2] = (byte) (v >>> 8);
        buf[off + 3] = (byte) v;
    }

    private static int parseStreamNum(String streamId) {
        try { return Integer.parseInt(streamId); } catch (Exception e) { return streamId.hashCode(); }
    }

    // ---- status helpers ----

    private JSONArray localAddresses() {
        JSONArray arr = new JSONArray();
        try {
            for (NetworkInterface ni : java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (java.net.InetAddress addr : java.util.Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof java.net.Inet4Address) arr.put(addr.getHostAddress());
                }
            }
        } catch (Exception ignored) {
        }
        return arr;
    }

    private JSONArray localCapabilities() {
        JSONArray arr = new JSONArray();
        try {
            arr.put(new JSONObject().put("id", "device.info").put("version", "1.0.0"));
            arr.put(new JSONObject().put("id", "net.echo").put("version", "1.0.0"));
            arr.put(new JSONObject().put("id", "module.deploy").put("version", "1.0.0"));
            arr.put(new JSONObject().put("id", "module.inspect").put("version", "1.0.0"));
        } catch (Exception ignored) {
        }
        return arr;
    }

    private JSONArray discoveredJson(long now) throws Exception {
        JSONArray arr = new JSONArray();
        synchronized (lock) {
            for (DiscoveredPeer dp : discovered.values()) {
                JSONObject o = new JSONObject();
                o.put("peerId", dp.peerId);
                o.put("name", dp.name);
                o.put("host", dp.host);
                o.put("port", dp.port);
                o.put("pairing", dp.pairing);
                o.put("online", dp.online(now));
                o.put("lastSeen", dp.lastSeen);
                o.put("viaNsd", dp.viaNsd);
                o.put("capabilities", dp.capabilities == null ? new JSONArray() : dp.capabilities);
                JSONObject peer = trust.findPeer(dp.peerId);
                o.put("trusted", peer != null && peer.isNull("revokedAt"));
                arr.put(o);
            }
        }
        return arr;
    }

    private JSONArray peersJson(long now) throws Exception {
        JSONArray arr = new JSONArray();
        JSONArray peers = trust.listPeers();
        for (int i = 0; i < peers.length(); i++) {
            JSONObject p = peers.optJSONObject(i);
            if (p == null) continue;
            JSONObject o = new JSONObject(p.toString());
            String peerId = p.optString("peerId");
            o.put("revoked", !p.isNull("revokedAt"));
            boolean connected = false;
            synchronized (lock) {
                Session s = sessionByPeer.get(peerId);
                if (s != null && !s.closed) {
                    connected = true;
                    o.put("sessionId", s.sessionId);
                }
            }
            o.put("connected", connected);
            DiscoveredPeer dp;
            synchronized (lock) { dp = discovered.get(peerId); }
            if (dp != null) {
                o.put("host", dp.host);
                o.put("port", dp.port);
                o.put("online", dp.online(now));
            } else {
                o.put("host", p.optString("lastHost", ""));
                o.put("port", p.optInt("lastPort", 0));
                o.put("online", false);
            }
            ReconnectState rs;
            synchronized (lock) { rs = reconnects.get(peerId); }
            o.put("autoConnect", rs != null && rs.wantConnected);
            arr.put(o);
        }
        return arr;
    }

    private JSONArray sessionsJson() throws Exception {
        JSONArray arr = new JSONArray();
        synchronized (lock) {
            for (Session s : sessions.values()) {
                if (s.closed) continue;
                JSONObject o = new JSONObject();
                o.put("sessionId", s.sessionId);
                o.put("peerId", s.peerId);
                o.put("client", s.client);
                o.put("host", s.host == null ? "" : s.host);
                o.put("port", s.port);
                o.put("tls", s.tls);
                o.put("lastActivity", s.lastActivity);
                arr.put(o);
            }
        }
        return arr;
    }

    private JSONArray streamsJson() throws Exception {
        JSONArray arr = new JSONArray();
        synchronized (lock) {
            for (StreamReceiver r : streams.values()) arr.put(r.statsJson());
        }
        return arr;
    }

    private JSONArray pairingRequestsJson(long now) throws Exception {
        JSONArray arr = new JSONArray();
        synchronized (lock) {
            for (PendingPair p : hostPairs.values()) {
                if ("paired".equals(p.state) || p.expired) continue;
                JSONObject o = new JSONObject();
                o.put("pairId", p.pairId);
                o.put("deviceId", p.peerId);
                o.put("name", p.peerName);
                o.put("fingerprint", p.peerFingerprint);
                o.put("pin", p.pin);
                o.put("state", p.state);
                o.put("capabilities", p.capabilities == null ? new JSONArray() : p.capabilities);
                o.put("expiresInMs", Math.max(0L, p.expiresAt - now));
                arr.put(o);
            }
        }
        return arr;
    }

    private JSONArray clientPairingJson() throws Exception {
        JSONArray arr = new JSONArray();
        synchronized (lock) {
            for (ClientPair cp : clientPairs.values()) {
                JSONObject o = new JSONObject();
                o.put("pairId", cp.pairId);
                o.put("host", cp.host);
                o.put("port", cp.port);
                o.put("hostDeviceId", cp.hostDeviceId);
                o.put("hostName", cp.hostName);
                o.put("hostFingerprint", cp.hostFingerprint);
                o.put("expiresInMs", Math.max(0L, cp.expiresAt - System.currentTimeMillis()));
                arr.put(o);
            }
        }
        return arr;
    }

    private static JSONObject kv(Object... pairs) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < pairs.length; i += 2) o.put(String.valueOf(pairs[i]), pairs[i + 1]);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject okResult(JSONObject result) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("result", result == null ? new JSONObject() : result);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject okError(String code, String message, boolean retryable) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", NetProtocol.errorObject(code, message, retryable));
        } catch (Exception ignored) {
        }
        return o;
    }

    private void emit(String topic, JSONObject payload) {
        events.publish("core.net", topic, payload == null ? new JSONObject() : payload);
    }

    // ---- inner data types ----

    private static final class DiscoveredPeer {
        String peerId, name, host;
        int port;
        JSONArray capabilities;
        boolean pairing, viaNsd;
        long lastSeen;
        boolean online(long now) { return now - lastSeen < 15000L; }
    }

    private static final class PendingPair {
        String pairId, peerId, peerName, peerFingerprint, pin, state, remoteIp;
        JSONArray roles, capabilities;
        byte[] peerPublicKey, noncePeer, nonceHost;
        long createdAt, expiresAt;
        Boolean decision;
        boolean expired;
        final CountDownLatch latch = new CountDownLatch(1);
        Socket socket;
    }

    private static final class ClientPair {
        String pairId, host, hostDeviceId, hostName, hostFingerprint;
        int port;
        byte[] noncePeer, nonceHost, hostPublicKey;
        long expiresAt;
        boolean tls;
        Socket socket;
        BufferedInputStream in;
        OutputStream out;
    }

    private static final class FailureState {
        int count;
        long lockUntil;
    }

    private static final class ReconnectState {
        boolean wantConnected;
        int attempts;
        long nextAttemptAt;
        String lastError = "";
    }

    private static final class CachedRpc {
        final JSONObject response;
        final long ts;
        CachedRpc(JSONObject response, long ts) { this.response = response; this.ts = ts; }
    }

    private static final class PendingRpc {
        final CountDownLatch latch = new CountDownLatch(1);
        JSONObject response;
    }

    private static final class PendingStreamOpen {
        final CountDownLatch latch = new CountDownLatch(1);
        JSONObject response;
    }

    private static final class PendingStream {
        String streamId, token, peerId, kind;
        int streamNum;
        JSONObject params;
        Session session;
        long createdAt;
    }

    private static final class Frame {
        final int flags, seq;
        final long ts;
        final byte[] data;
        Frame(int flags, int seq, long ts, byte[] data) {
            this.flags = flags; this.seq = seq; this.ts = ts; this.data = data;
        }
    }

    private static final class StreamReceiver {
        final String streamId;
        final int streamNum;
        final Session session;
        final String kind;
        final JSONObject params;
        final Deque<Frame> queue = new ArrayDeque<>();
        int receivedFrames, droppedFrames, lastSeq = -1, outOfOrder, pausedDrops;
        long receivedBytes;
        boolean paused, congested, closed;
        String uploadId;
        Socket socket;

        StreamReceiver(String streamId, int streamNum, Session session, String kind, JSONObject params) {
            this.streamId = streamId;
            this.streamNum = streamNum;
            this.session = session;
            this.kind = kind;
            this.params = params;
        }

        void onFrame(int flags, int seq, long ts, byte[] payload) {
            if (uploadId != null) {
                synchronized (this) {
                    receivedFrames++;
                    receivedBytes += payload.length;
                    if (lastSeq >= 0 && seq <= lastSeq) outOfOrder++;
                    lastSeq = seq;
                }
                return;
            }
            boolean sendPause = false;
            synchronized (this) {
                receivedFrames++;
                receivedBytes += payload.length;
                if (lastSeq >= 0 && seq <= lastSeq) outOfOrder++;
                lastSeq = seq;
                if (paused || queue.size() >= MAX_QUEUE_FRAMES) {
                    droppedFrames++;
                    if (!paused) {
                        paused = true;
                        sendPause = true;
                    } else {
                        pausedDrops++;
                        if (pausedDrops > 8 && !congested) {
                            congested = true;
                            LogService.w(TAG, "stream " + streamId + " congested (PAD-NET-005)");
                        }
                    }
                } else {
                    queue.addLast(new Frame(flags, seq, ts, payload));
                }
            }
            if (sendPause) {
                try {
                    JSONObject msg = NetProtocol.message("stream.pause");
                    msg.put("streamId", streamId);
                    msg.put("sessionId", session.sessionId);
                    msg.put("reason", "backpressure");
                    send(session, msg);
                } catch (Exception ignored) {
                }
            }
        }

        synchronized JSONObject statsJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("streamId", streamId);
                o.put("peerId", session == null ? "" : session.peerId);
                o.put("kind", kind);
                o.put("receivedFrames", receivedFrames);
                o.put("receivedBytes", receivedBytes);
                o.put("droppedFrames", droppedFrames);
                o.put("queuedFrames", queue.size());
                o.put("paused", paused);
                o.put("congested", congested);
                o.put("closed", closed);
                o.put("lastSeq", lastSeq);
                o.put("outOfOrder", outOfOrder);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    private static final class ClientStream {
        String streamId;
        int streamNum, seq;
        Session session;
        Socket socket;
        OutputStream out;
    }

    private static final class Session {
        final String sessionId, peerId;
        final Socket socket;
        final BufferedInputStream in;
        final OutputStream out;
        final Object outLock = new Object();
        final boolean client;
        String host;
        int port;
        boolean tls;
        JSONArray capabilities;
        volatile long lastActivity, lastPing, lastPong;
        volatile boolean closed;
        final Map<String, PendingRpc> pendingRpcs = new HashMap<>();
        final Map<String, PendingStreamOpen> pendingStreamOpens = new HashMap<>();
        final Map<String, CachedRpc> rpcCache = new LinkedHashMap<>();
        final Deque<Long> rateWindow = new ArrayDeque<>();
        final Set<String> eventTopics = new HashSet<>();

        Session(String sessionId, String peerId, Socket socket, BufferedInputStream in, OutputStream out, boolean client) {
            this.sessionId = sessionId;
            this.peerId = peerId;
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.client = client;
        }
    }
}
