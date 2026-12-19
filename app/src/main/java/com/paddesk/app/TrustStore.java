package com.paddesk.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Persistent device identity, peer trust store and peer secrets under
 * files/framework/trust/ (private app storage). The trust file never contains token plaintext.
 */
public final class TrustStore {
    private static final String TAG = "TrustStore";

    public static final class Identity {
        public final String deviceId;
        public final KeyPair keyPair;
        public final byte[] publicKeyDer;
        public final String fingerprint;
        public final X509Certificate certificate;
        public final byte[] certificateDer;

        Identity(String deviceId, KeyPair keyPair, X509Certificate certificate, byte[] certificateDer) {
            this.deviceId = deviceId;
            this.keyPair = keyPair;
            this.publicKeyDer = keyPair.getPublic().getEncoded();
            this.fingerprint = NetCrypto.fingerprint(publicKeyDer);
            this.certificate = certificate;
            this.certificateDer = certificateDer;
        }
    }

    private final Context context;
    private final File trustDir;
    private final Identity identity;

    public TrustStore(Context context) {
        this.context = context.getApplicationContext();
        this.trustDir = new File(ConfigStore.frameworkDir(this.context), "trust");
        if (!trustDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            trustDir.mkdirs();
        }
        this.identity = loadOrCreateIdentity();
    }

    public Identity identity() {
        return identity;
    }

    private File identityFile() { return new File(trustDir, "identity.json"); }
    private File peersFile() { return new File(trustDir, "peers.json"); }
    private File secretsFile() { return new File(trustDir, "secrets.json"); }

    private static final int CERT_VERSION = 2;

    private Identity loadOrCreateIdentity() {
        try {
            JSONObject o = ConfigStore.readJson(identityFile());
            String deviceId = o.optString("deviceId", "");
            byte[] priv = NetCrypto.unb64(o.optString("privateKey", ""));
            byte[] pub = NetCrypto.unb64(o.optString("publicKey", ""));
            byte[] certDer = NetCrypto.unb64(o.optString("certificate", ""));
            if (!deviceId.isEmpty() && priv.length > 0 && pub.length > 0) {
                PrivateKey privateKey = NetCrypto.decodePrivateKey(priv);
                PublicKey publicKey = NetCrypto.decodePublicKey(pub);
                KeyPair kp = new KeyPair(publicKey, privateKey);
                X509Certificate cert = null;
                if (certDer.length > 0 && o.optInt("certVersion", 1) >= CERT_VERSION) {
                    try {
                        cert = NetCrypto.parseCertificate(certDer);
                        if (!NetCrypto.constantTimeEquals(cert.getPublicKey().getEncoded(), pub)) cert = null;
                    } catch (Exception ignored) {
                    }
                }
                if (cert == null) {
                    cert = NetCrypto.selfSignedCertificate(kp, "PadDesk " + shortId(deviceId));
                    certDer = cert.getEncoded();
                    persistIdentity(deviceId, kp, certDer);
                }
                return new Identity(deviceId, kp, cert, certDer);
            }
        } catch (Exception e) {
            LogService.w(TAG, "load identity failed, regenerating: " + e.getMessage());
        }
        try {
            String deviceId = "pad-" + NetCrypto.randomHex(8);
            KeyPair kp = NetCrypto.generateEcKeyPair();
            X509Certificate cert = NetCrypto.selfSignedCertificate(kp, "PadDesk " + shortId(deviceId));
            byte[] certDer = cert.getEncoded();
            persistIdentity(deviceId, kp, certDer);
            LogService.i(TAG, "generated device identity " + deviceId + " fp=" + NetCrypto.fingerprint(kp.getPublic().getEncoded()));
            return new Identity(deviceId, kp, cert, certDer);
        } catch (Exception e) {
            LogService.e(TAG, "identity generation failed: " + e.getMessage());
            throw new IllegalStateException("cannot create device identity", e);
        }
    }

    private void persistIdentity(String deviceId, KeyPair kp, byte[] certDer) throws Exception {
        JSONObject o = new JSONObject();
        o.put("version", 1);
        o.put("certVersion", CERT_VERSION);
        o.put("deviceId", deviceId);
        o.put("privateKey", NetCrypto.b64(kp.getPrivate().getEncoded()));
        o.put("publicKey", NetCrypto.b64(kp.getPublic().getEncoded()));
        o.put("certificate", NetCrypto.b64(certDer));
        o.put("createdAt", System.currentTimeMillis());
        ConfigStore.writeJsonAtomic(identityFile(), o);
        restrictFile(identityFile());
    }

    private static String shortId(String deviceId) {
        String clean = deviceId.replace("-", "");
        return clean.length() > 4 ? clean.substring(clean.length() - 4) : clean;
    }

    public static void restrictFile(File f) {
        try {
            //noinspection ResultOfMethodCallIgnored
            f.setReadable(false, false);
            //noinspection ResultOfMethodCallIgnored
            f.setReadable(true, true);
            //noinspection ResultOfMethodCallIgnored
            f.setWritable(false, false);
            //noinspection ResultOfMethodCallIgnored
            f.setWritable(true, true);
        } catch (Exception ignored) {
        }
    }

    // ---- peers ----

    public synchronized JSONArray listPeers() {
        JSONObject store = ConfigStore.readJson(peersFile());
        JSONArray peers = store.optJSONArray("peers");
        return peers == null ? new JSONArray() : peers;
    }

    public synchronized JSONObject findPeer(String peerId) {
        JSONArray peers = listPeers();
        for (int i = 0; i < peers.length(); i++) {
            JSONObject p = peers.optJSONObject(i);
            if (p != null && peerId.equals(p.optString("peerId"))) return p;
        }
        return null;
    }

    public synchronized JSONObject upsertPeer(String peerId, String name, String fingerprint,
                                               JSONArray roles, JSONArray capabilities,
                                               JSONObject permissions, long pairedAt) throws Exception {
        JSONArray peers = listPeers();
        JSONObject existing = null;
        JSONArray out = new JSONArray();
        for (int i = 0; i < peers.length(); i++) {
            JSONObject p = peers.optJSONObject(i);
            if (p == null) continue;
            if (peerId.equals(p.optString("peerId"))) {
                existing = p;
            } else {
                out.put(p);
            }
        }
        JSONObject peer = new JSONObject();
        peer.put("peerId", peerId);
        peer.put("name", name);
        peer.put("fingerprint", fingerprint);
        peer.put("roles", roles == null ? new JSONArray() : roles);
        peer.put("capabilities", capabilities == null ? new JSONArray() : capabilities);
        peer.put("permissions", permissions == null ? new JSONObject() : permissions);
        peer.put("secretRef", "peer:" + peerId);
        peer.put("pairedAt", pairedAt > 0 ? pairedAt : System.currentTimeMillis());
        peer.put("lastSeenAt", System.currentTimeMillis());
        peer.put("revokedAt", JSONObject.NULL);
        out.put(peer);
        JSONObject store = new JSONObject();
        store.put("version", 1);
        store.put("peers", out);
        ConfigStore.writeJsonAtomic(peersFile(), store);
        restrictFile(peersFile());
        return peer;
    }

    public synchronized void touchPeer(String peerId) {
        try {
            JSONArray peers = listPeers();
            boolean changed = false;
            for (int i = 0; i < peers.length(); i++) {
                JSONObject p = peers.optJSONObject(i);
                if (p != null && peerId.equals(p.optString("peerId"))) {
                    p.put("lastSeenAt", System.currentTimeMillis());
                    changed = true;
                }
            }
            if (changed) {
                JSONObject store = new JSONObject();
                store.put("version", 1);
                store.put("peers", peers);
                ConfigStore.writeJsonAtomic(peersFile(), store);
                restrictFile(peersFile());
            }
        } catch (Exception ignored) {
        }
    }

    public synchronized void updatePeerAddress(String peerId, String host, int port) {
        try {
            JSONArray peers = listPeers();
            boolean changed = false;
            for (int i = 0; i < peers.length(); i++) {
                JSONObject p = peers.optJSONObject(i);
                if (p != null && peerId.equals(p.optString("peerId"))) {
                    if (!host.equals(p.optString("lastHost", "")) || port != p.optInt("lastPort", 0)) {
                        p.put("lastHost", host);
                        p.put("lastPort", port);
                        changed = true;
                    }
                }
            }
            if (changed) {
                JSONObject store = new JSONObject();
                store.put("version", 1);
                store.put("peers", peers);
                ConfigStore.writeJsonAtomic(peersFile(), store);
                restrictFile(peersFile());
            }
        } catch (Exception ignored) {
        }
    }

    public synchronized JSONObject revokePeer(String peerId) throws Exception {
        JSONArray peers = listPeers();
        JSONObject target = null;
        for (int i = 0; i < peers.length(); i++) {
            JSONObject p = peers.optJSONObject(i);
            if (p != null && peerId.equals(p.optString("peerId"))) {
                p.put("revokedAt", System.currentTimeMillis());
                target = p;
            }
        }
        JSONObject store = new JSONObject();
        store.put("version", 1);
        store.put("peers", peers);
        ConfigStore.writeJsonAtomic(peersFile(), store);
        restrictFile(peersFile());
        deleteSecret(peerId);
        return target;
    }

    public synchronized void removePeer(String peerId) throws Exception {
        JSONArray peers = listPeers();
        JSONArray out = new JSONArray();
        for (int i = 0; i < peers.length(); i++) {
            JSONObject p = peers.optJSONObject(i);
            if (p != null && !peerId.equals(p.optString("peerId"))) out.put(p);
        }
        JSONObject store = new JSONObject();
        store.put("version", 1);
        store.put("peers", out);
        ConfigStore.writeJsonAtomic(peersFile(), store);
        restrictFile(peersFile());
        deleteSecret(peerId);
    }

    // ---- secrets ----

    private synchronized JSONObject readSecrets() {
        JSONObject s = ConfigStore.readJson(secretsFile());
        if (!s.has("secrets")) {
            try {
                s.put("version", 1);
                s.put("secrets", new JSONObject());
            } catch (Exception ignored) {
            }
        }
        return s;
    }

    public synchronized byte[] getSecret(String peerId) {
        JSONObject secrets = readSecrets().optJSONObject("secrets");
        if (secrets == null) return null;
        String b64 = secrets.optString(peerId, "");
        if (b64.isEmpty()) return null;
        byte[] token = NetCrypto.unb64(b64);
        return token.length > 0 ? token : null;
    }

    public synchronized void setSecret(String peerId, byte[] token) throws Exception {
        JSONObject root = readSecrets();
        JSONObject secrets = root.optJSONObject("secrets");
        if (secrets == null) {
            secrets = new JSONObject();
            root.put("secrets", secrets);
        }
        secrets.put(peerId, NetCrypto.b64(token));
        ConfigStore.writeJsonAtomic(secretsFile(), root);
        restrictFile(secretsFile());
    }

    public synchronized void deleteSecret(String peerId) throws Exception {
        JSONObject root = readSecrets();
        JSONObject secrets = root.optJSONObject("secrets");
        if (secrets == null || !secrets.has(peerId)) return;
        secrets.remove(peerId);
        ConfigStore.writeJsonAtomic(secretsFile(), root);
        restrictFile(secretsFile());
    }

    public static JSONArray stringListToArray(List<String> list) {
        JSONArray arr = new JSONArray();
        if (list != null) for (String s : list) arr.put(s);
        return arr;
    }

    public static List<String> arrayToStringList(JSONArray arr) {
        List<String> list = new ArrayList<>();
        if (arr == null) return list;
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "");
            if (!s.isEmpty()) list.add(s);
        }
        return list;
    }

    public static JSONObject defaultPermissions(JSONArray capabilities) throws Exception {
        JSONObject perms = new JSONObject();
        if (capabilities != null) {
            for (int i = 0; i < capabilities.length(); i++) {
                Object item = capabilities.opt(i);
                String cap = item instanceof JSONObject
                        ? ((JSONObject) item).optString("id", "")
                        : (item == null ? "" : String.valueOf(item));
                if (cap.isEmpty()) continue;
                JSONObject p = new JSONObject();
                p.put("granted", true);
                p.put("scope", "session");
                perms.put(cap, p);
            }
        }
        return perms;
    }

    public static boolean isPeerCapabilityGranted(JSONObject peer, String capabilityPrefix) {
        if (peer == null) return false;
        JSONObject perms = peer.optJSONObject("permissions");
        if (perms == null) return false;
        Iterator<String> keys = perms.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!key.equals(capabilityPrefix) && !key.startsWith(capabilityPrefix)) continue;
            JSONObject p = perms.optJSONObject(key);
            if (p != null && p.optBoolean("granted", false)) return true;
        }
        return false;
    }
}
