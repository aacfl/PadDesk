package com.paddesk.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Wireless module deployment (0.9.0): receives a .pdpkg over a LAN stream, verifies
 * size/SHA-256, manifest, checksums and paths, then atomically installs it under
 * /sdcard/PadDesk/modules/<id>/ with rollback on failure.
 */
public final class ModuleInstaller {
    private static final String TAG = "ModuleDeploy";
    public static final long MAX_PACKAGE_BYTES = 16L * 1024 * 1024;
    private static final long MAX_UNCOMPRESSED_BYTES = 64L * 1024 * 1024;
    private static final int MAX_FILES = 512;
    private static final long UPLOAD_TTL_MS = 10 * 60 * 1000L;
    private static final String[] UI_MODES = {"fullscreen", "panel", "overlay", "background", "widget"};
    private static final String[] WIDGET_KEYS = {"w", "h", "expandable", "refresh"};

    private final Context context;
    private final File deployDir;
    private final Map<String, Upload> uploads = new LinkedHashMap<>();
    private final SecureRandom random = new SecureRandom();

    public static final class DeployException extends Exception {
        public final String code;
        public final boolean retryable;

        DeployException(String code, String message, boolean retryable) {
            super(message);
            this.code = code;
            this.retryable = retryable;
        }
    }

    private static final class Upload {
        String uploadId;
        String peerId;
        File file;
        FileOutputStream out;
        MessageDigest digest;
        long expectedSize;
        long received;
        String expectedSha;
        String expectedId = "";
        String expectedVersion = "";
        String state = "WAITING";
        String errorCode;
        String errorMessage;
        String streamId;
        boolean finalized;
        long createdAt;

        synchronized void fail(String code, String message) {
            if ("FAILED".equals(state) || "COMMITTING".equals(state)) return;
            state = "FAILED";
            errorCode = code;
            errorMessage = message;
            try {
                if (out != null) out.close();
            } catch (Exception ignored) {
            }
            out = null;
            notifyAll();
        }
    }

    public ModuleInstaller(Context context) {
        this.context = context.getApplicationContext();
        this.deployDir = new File(ConfigStore.frameworkDir(this.context), "deploy");
        // Clean leftovers from a previous process; no upload can be active at startup.
        deleteRecursive(new File(ModuleStore.rootDir(), "staging"));
        deleteRecursive(deployDir);
    }

    public JSONObject begin(String peerId, JSONObject payload) throws Exception {
        cleanupExpired();
        long size = payload.optLong("size", -1);
        String sha = payload.optString("sha256", "").trim().toLowerCase();
        if (size <= 0 || size > MAX_PACKAGE_BYTES) {
            throw new DeployException("PAD-PKG-001", "invalid package size (max " + MAX_PACKAGE_BYTES + ")", false);
        }
        if (!sha.matches("^[0-9a-f]{64}$")) {
            throw new DeployException("PAD-PKG-002", "sha256 must be 64 lowercase hex chars", false);
        }
        String expectedId = payload.optString("id", "").trim();
        String expectedVersion = payload.optString("version", "").trim();
        if (!expectedId.isEmpty() && !ID_RE.matcher(expectedId).matches()) {
            throw new DeployException("PAD-MOD-002", "invalid module id", false);
        }
        if (!expectedVersion.isEmpty() && !SEMVER_RE.matcher(expectedVersion).matches()) {
            throw new DeployException("PAD-MOD-002", "invalid module version", false);
        }
        if (!deployDir.exists() && !deployDir.mkdirs()) {
            throw new DeployException("PAD-PKG-004", "cannot create deploy directory", true);
        }
        Upload u = new Upload();
        u.uploadId = "up-" + randomHex(8);
        u.peerId = peerId == null ? "" : peerId;
        u.file = new File(deployDir, u.uploadId + ".pdpkg");
        u.expectedSize = size;
        u.expectedSha = sha;
        u.expectedId = expectedId;
        u.expectedVersion = expectedVersion;
        u.createdAt = System.currentTimeMillis();
        synchronized (uploads) { uploads.put(u.uploadId, u); }
        AuditService.record(context, peerId, "module.deploy.begin",
                new JSONObject().put("uploadId", u.uploadId).put("id", expectedId)
                        .put("version", expectedVersion).put("size", size));
        LogService.i(TAG, "deploy begin " + u.uploadId + " peer=" + u.peerId
                + " id=" + expectedId + " size=" + size);
        JSONObject res = new JSONObject();
        res.put("uploadId", u.uploadId);
        res.put("maxBytes", MAX_PACKAGE_BYTES);
        res.put("expiresInMs", UPLOAD_TTL_MS);
        return res;
    }

    public boolean canAttach(String uploadId, String peerId) {
        Upload u;
        synchronized (uploads) { u = uploads.get(uploadId); }
        if (u == null) return false;
        synchronized (u) {
            return "WAITING".equals(u.state) && u.peerId.equals(peerId == null ? "" : peerId);
        }
    }

    /** Binds a stream to an upload; returns false when the upload is unknown, taken, or wrong peer. */
    public boolean bindStream(String uploadId, String streamId, String peerId) {
        Upload u;
        synchronized (uploads) { u = uploads.get(uploadId); }
        if (u == null) return false;
        synchronized (u) {
            if (!"WAITING".equals(u.state)) return false;
            if (!u.peerId.equals(peerId == null ? "" : peerId)) return false;
            try {
                u.out = new FileOutputStream(u.file, false);
                u.digest = MessageDigest.getInstance("SHA-256");
            } catch (Exception e) {
                u.fail("PAD-PKG-004", "cannot create upload file: " + e.getMessage());
                return false;
            }
            u.streamId = streamId;
            u.state = "UPLOADING";
            return true;
        }
    }

    public void appendFrame(String uploadId, byte[] payload) {
        Upload u;
        synchronized (uploads) { u = uploads.get(uploadId); }
        if (u == null || payload == null || payload.length == 0) return;
        synchronized (u) {
            if (!"UPLOADING".equals(u.state)) return;
            if (u.received + payload.length > u.expectedSize || u.received + payload.length > MAX_PACKAGE_BYTES) {
                u.fail("PAD-PKG-001", "uploaded bytes exceed declared size");
                return;
            }
            try {
                u.out.write(payload);
                u.digest.update(payload);
                u.received += payload.length;
            } catch (Exception e) {
                u.fail("PAD-PKG-004", "write failed: " + e.getMessage());
            }
        }
    }

    public void finishUpload(String uploadId) {
        Upload u;
        synchronized (uploads) { u = uploads.get(uploadId); }
        if (u == null) return;
        synchronized (u) {
            if (u.finalized) return;
            u.finalized = true;
            if (u.out != null) {
                try { u.out.close(); } catch (Exception ignored) {}
                u.out = null;
            }
            if ("FAILED".equals(u.state) || "COMMITTING".equals(u.state)) {
                u.notifyAll();
                return;
            }
            if (!"UPLOADING".equals(u.state)) {
                u.notifyAll();
                return;
            }
            if (u.received != u.expectedSize) {
                u.state = "FAILED";
                u.errorCode = "PAD-PKG-001";
                u.errorMessage = "size mismatch: expected " + u.expectedSize + ", got " + u.received;
            } else {
                String actual = hex(u.digest.digest());
                if (!actual.equalsIgnoreCase(u.expectedSha)) {
                    u.state = "FAILED";
                    u.errorCode = "PAD-PKG-002";
                    u.errorMessage = "package sha256 mismatch";
                } else {
                    u.state = "READY";
                }
            }
            u.notifyAll();
        }
    }

    public void abort(String uploadId) {
        Upload u;
        synchronized (uploads) { u = uploads.remove(uploadId); }
        if (u == null) return;
        synchronized (u) {
            if (u.out != null) {
                try { u.out.close(); } catch (Exception ignored) {}
                u.out = null;
            }
            u.state = "FAILED";
            u.errorCode = "PAD-PKG-004";
            u.errorMessage = "upload aborted";
            u.notifyAll();
        }
        deleteRecursive(u.file);
    }

    public void abortAll() {
        List<String> ids = new ArrayList<>();
        synchronized (uploads) { ids.addAll(uploads.keySet()); }
        for (String id : ids) abort(id);
    }

    public JSONObject commit(String peerId, JSONObject payload) throws Exception {
        cleanupExpired();
        String uploadId = payload.optString("uploadId", "");
        Upload u;
        synchronized (uploads) { u = uploads.get(uploadId); }
        if (u == null) throw new DeployException("PAD-PKG-001", "unknown or expired uploadId", false);
        if (!u.peerId.equals(peerId == null ? "" : peerId)) {
            throw new DeployException("PAD-PRM-001", "upload belongs to another peer", false);
        }
        synchronized (u) {
            long deadline = System.currentTimeMillis() + 5000L;
            while ("UPLOADING".equals(u.state) && !u.finalized && System.currentTimeMillis() < deadline) {
                try { u.wait(Math.max(1L, Math.min(200L, deadline - System.currentTimeMillis()))); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); break; }
            }
            if ("UPLOADING".equals(u.state) && !u.finalized) {
                throw new DeployException("PAD-PKG-004", "upload stream is still open", true);
            }
            if ("FAILED".equals(u.state)) {
                throw new DeployException(u.errorCode == null ? "PAD-PKG-001" : u.errorCode,
                        u.errorMessage == null ? "upload failed" : u.errorMessage, false);
            }
            if (!"READY".equals(u.state)) {
                throw new DeployException("PAD-PKG-004", "upload not ready: " + u.state, true);
            }
            u.state = "COMMITTING";
        }
        synchronized (uploads) { uploads.remove(uploadId); }
        try {
            return installPackage(peerId, u);
        } finally {
            deleteRecursive(u.file);
        }
    }

    public JSONObject list() throws Exception {
        cleanupExpired();
        JSONObject res = new JSONObject();
        res.put("frameworkVersion", ModuleStore.FRAMEWORK_VERSION);
        res.put("apiLevel", ModuleStore.API_LEVEL);
        res.put("manifestSchemaVersion", ModuleStore.MANIFEST_SCHEMA_VERSION);
        res.put("modules", ModuleStore.list(context));
        return res;
    }

    public JSONObject logs(JSONObject payload) throws Exception {
        int limit = payload.optInt("limit", 100);
        if (limit < 1) limit = 1;
        if (limit > 200) limit = 200;
        JSONObject res = new JSONObject();
        res.put("lines", LogService.recent(limit));
        return res;
    }

    public JSONObject remove(String peerId, JSONObject payload) throws Exception {
        String id = payload.optString("id", "");
        if (id.isEmpty()) throw new DeployException("PAD-MOD-002", "module id is required", false);
        JSONObject item = ModuleStore.find(context, id);
        if (item == null) throw new DeployException("PAD-MOD-004", "module not found: " + id, false);
        String dirName = item.optString("dir", id);
        File modules = ModuleStore.modulesDir();
        File target = new File(modules, dirName);
        try {
            if (!target.getCanonicalPath().startsWith(modules.getCanonicalPath() + File.separator)) {
                throw new DeployException("PAD-PKG-001", "unsafe module directory", false);
            }
        } catch (DeployException e) {
            throw e;
        } catch (Exception e) {
            throw new DeployException("PAD-PKG-001", "unsafe module directory", false);
        }
        if (!deleteRecursive(target)) {
            throw new DeployException("PAD-PKG-004", "failed to remove module directory", true);
        }
        AuditService.record(context, peerId, "module.remove", new JSONObject().put("id", id));
        LogService.i(TAG, "module removed " + id + " by " + peerId);
        JSONObject res = new JSONObject();
        res.put("id", id);
        res.put("removed", true);
        return res;
    }

    // ---- package validation and installation ----

    private JSONObject installPackage(String peerId, Upload u) throws Exception {
        File stagingRoot = new File(ModuleStore.rootDir(), "staging");
        File workDir = new File(stagingRoot, "work-" + u.uploadId);
        deleteRecursive(workDir);
        if (!workDir.mkdirs()) throw new DeployException("PAD-PKG-004", "cannot create staging directory", true);
        try {
            Map<String, String> fileHashes = new LinkedHashMap<>();
            long total = 0;
            int fileCount = 0;
            Set<String> seen = new HashSet<>();
            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(u.file)))) {
                ZipEntry entry;
                byte[] buf = new byte[16384];
                while ((entry = zis.getNextEntry()) != null) {
                    String name = entry.getName();
                    if (entry.isDirectory()) {
                        if (!isSafeZipPath(name, true)) throw new DeployException("PAD-PKG-001", "unsafe zip path: " + name, false);
                        continue;
                    }
                    if (!isSafeZipPath(name, false)) throw new DeployException("PAD-PKG-001", "unsafe zip path: " + name, false);
                    if (!seen.add(name)) throw new DeployException("PAD-PKG-001", "duplicate zip entry: " + name, false);
                    fileCount++;
                    if (fileCount > MAX_FILES) throw new DeployException("PAD-PKG-001", "too many files in package", false);
                    File dest = new File(workDir, name);
                    if (!dest.getCanonicalPath().startsWith(workDir.getCanonicalPath() + File.separator)) {
                        throw new DeployException("PAD-PKG-001", "zip entry escapes staging directory", false);
                    }
                    File parent = dest.getParentFile();
                    if (parent != null && !parent.exists() && !parent.mkdirs()) {
                        throw new DeployException("PAD-PKG-004", "cannot create directory for " + name, true);
                    }
                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    try (OutputStream out = new FileOutputStream(dest)) {
                        int n;
                        while ((n = zis.read(buf)) != -1) {
                            total += n;
                            if (total > MAX_UNCOMPRESSED_BYTES) {
                                throw new DeployException("PAD-PKG-001", "package expands beyond limit", false);
                            }
                            out.write(buf, 0, n);
                            md.update(buf, 0, n);
                        }
                    }
                    fileHashes.put(name, hex(md.digest()));
                    zis.closeEntry();
                }
            }
            if (!fileHashes.containsKey("manifest.json")) {
                throw new DeployException("PAD-MOD-001", "manifest.json missing in package", false);
            }
            if (!fileHashes.containsKey("checksums.sha256")) {
                throw new DeployException("PAD-PKG-001", "checksums.sha256 missing in package", false);
            }
            verifyChecksums(workDir, fileHashes);

            JSONObject manifest = new JSONObject(readText(new File(workDir, "manifest.json")));
            validateManifest(manifest, workDir);
            String id = manifest.getString("id");
            String version = manifest.getString("version");
            if (!u.expectedId.isEmpty() && !u.expectedId.equals(id)) {
                throw new DeployException("PAD-MOD-002", "manifest id does not match deploy.begin id", false);
            }
            if (!u.expectedVersion.isEmpty() && !u.expectedVersion.equals(version)) {
                throw new DeployException("PAD-MOD-002", "manifest version does not match deploy.begin version", false);
            }

            JSONObject existing = ModuleStore.find(context, id);
            String action = "installed";
            String targetName = id;
            if (existing != null) {
                String existingVersion = existing.optString("version", "0.0.0");
                if (ModuleStore.compareSemver(existingVersion, version) > 0) {
                    throw new DeployException("PAD-PKG-005", "downgrade from " + existingVersion + " to " + version + " is not allowed", false);
                }
                targetName = existing.optString("dir", id);
                action = "updated";
            }
            File modules = ModuleStore.modulesDir();
            if (!modules.exists() && !modules.mkdirs()) {
                throw new DeployException("PAD-PKG-004", "cannot create modules directory", true);
            }
            File target = new File(modules, targetName);
            if (!target.getCanonicalPath().startsWith(modules.getCanonicalPath() + File.separator)) {
                throw new DeployException("PAD-PKG-001", "unsafe target directory", false);
            }
            File backup = new File(stagingRoot, "backup-" + u.uploadId);
            deleteRecursive(backup);
            boolean hadExisting = target.exists();
            if (hadExisting && !target.renameTo(backup)) {
                throw new DeployException("PAD-PKG-004", "cannot move old module to backup", true);
            }
            if (!workDir.renameTo(target)) {
                if (hadExisting) backup.renameTo(target);
                throw new DeployException("PAD-PKG-004", "cannot activate new module", true);
            }
            if (hadExisting) deleteRecursive(backup);

            JSONObject result = new JSONObject();
            result.put("id", id);
            result.put("name", manifest.optString("name", id));
            result.put("version", version);
            result.put("type", manifest.optString("type", "web"));
            result.put("dir", targetName);
            result.put("action", action);
            result.put("files", fileCount);
            result.put("bytes", total);
            result.put("sha256", u.expectedSha);
            result.put("frameworkVersion", ModuleStore.FRAMEWORK_VERSION);
            AuditService.record(context, peerId, "module.deploy.install",
                    new JSONObject().put("id", id).put("version", version).put("action", action)
                            .put("files", fileCount).put("bytes", total));
            LogService.i(TAG, "module " + action + ": " + id + " " + version + " by " + peerId);
            return result;
        } catch (DeployException e) {
            AuditService.record(context, peerId, "module.deploy.fail",
                    new JSONObject().put("code", e.code).put("message", e.getMessage()));
            LogService.w(TAG, "deploy failed: " + e.code + " " + e.getMessage());
            throw e;
        } catch (Exception e) {
            AuditService.record(context, peerId, "module.deploy.fail",
                    new JSONObject().put("code", "PAD-PKG-004").put("message", String.valueOf(e.getMessage())));
            LogService.w(TAG, "deploy failed: " + e.getMessage());
            throw new DeployException("PAD-PKG-004", "install failed: " + e.getMessage(), true);
        } finally {
            deleteRecursive(workDir);
        }
    }

    private void verifyChecksums(File workDir, Map<String, String> actual) throws Exception {
        File checksumFile = new File(workDir, "checksums.sha256");
        String text = readText(checksumFile);
        Map<String, String> expected = new HashMap<>();
        for (String line : text.split("\n")) {
            if (line.trim().isEmpty()) continue;
            int sep = line.indexOf("  ");
            if (sep != 64) throw new DeployException("PAD-PKG-001", "invalid checksums.sha256 line", false);
            String digest = line.substring(0, 64).trim().toLowerCase();
            String rel = line.substring(sep + 2).trim();
            if (!digest.matches("^[0-9a-f]{64}$") || rel.isEmpty()) {
                throw new DeployException("PAD-PKG-001", "invalid checksums.sha256 entry", false);
            }
            if (expected.put(rel, digest) != null) {
                throw new DeployException("PAD-PKG-001", "duplicate checksum entry: " + rel, false);
            }
        }
        for (Map.Entry<String, String> e : expected.entrySet()) {
            String actualHash = actual.get(e.getKey());
            if (actualHash == null) throw new DeployException("PAD-PKG-002", "file listed in checksums missing: " + e.getKey(), false);
            if (!actualHash.equalsIgnoreCase(e.getValue())) {
                throw new DeployException("PAD-PKG-002", "checksum mismatch: " + e.getKey(), false);
            }
        }
        for (String rel : actual.keySet()) {
            if ("checksums.sha256".equals(rel) || "signature.p7s".equals(rel)) continue;
            if (!expected.containsKey(rel)) {
                throw new DeployException("PAD-PKG-002", "file not covered by checksums: " + rel, false);
            }
        }
    }

    private void validateManifest(JSONObject manifest, File workDir) throws Exception {
        int sv = manifest.optInt("schemaVersion", -1);
        if (sv < 1) throw new DeployException("PAD-MOD-002", "schemaVersion must be a positive integer", false);
        if (sv > ModuleStore.MANIFEST_SCHEMA_VERSION) {
            throw new DeployException("PAD-MOD-003", "schemaVersion " + sv + " is newer than supported", false);
        }
        String id = manifest.optString("id", "");
        if (!ID_RE.matcher(id).matches() || id.length() < 2 || id.length() > 64) {
            throw new DeployException("PAD-MOD-002", "id is missing or invalid", false);
        }
        String name = manifest.optString("name", "");
        if (name.isEmpty() || name.length() > 80) throw new DeployException("PAD-MOD-002", "name is missing or invalid", false);
        String version = manifest.optString("version", "");
        if (!SEMVER_RE.matcher(version).matches()) throw new DeployException("PAD-MOD-002", "version must be SemVer", false);
        String type = manifest.optString("type", "");
        if (!"web".equals(type)) {
            if ("app".equals(type) || "plugin".equals(type) || "bridge".equals(type) || "theme".equals(type)) {
                throw new DeployException("PAD-MOD-009", "wireless deploy supports web modules only; " + type + " needs Android install", false);
            }
            throw new DeployException("PAD-MOD-002", "type is missing or invalid", false);
        }
        String minFramework = manifest.optString("minFramework", "");
        String maxFramework = manifest.optString("maxFramework", "");
        if (!minFramework.isEmpty()) {
            if (!SEMVER_RE.matcher(minFramework).matches()) throw new DeployException("PAD-MOD-002", "minFramework must be SemVer", false);
            if (ModuleStore.compareSemver(ModuleStore.FRAMEWORK_VERSION, minFramework) < 0) {
                throw new DeployException("PAD-MOD-003", "module requires framework >= " + minFramework, false);
            }
        }
        if (!maxFramework.isEmpty()) {
            if (!SEMVER_RE.matcher(maxFramework).matches()) throw new DeployException("PAD-MOD-002", "maxFramework must be SemVer", false);
            if (ModuleStore.compareSemver(ModuleStore.FRAMEWORK_VERSION, maxFramework) > 0) {
                throw new DeployException("PAD-MOD-003", "module supports framework <= " + maxFramework, false);
            }
        }
        if (manifest.has("permissions") && manifest.optJSONArray("permissions") == null) {
            throw new DeployException("PAD-MOD-002", "permissions must be an array of strings", false);
        }
        JSONArray perms = manifest.optJSONArray("permissions");
        if (perms != null) {
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < perms.length(); i++) {
                Object o = perms.opt(i);
                if (!(o instanceof String)) throw new DeployException("PAD-MOD-002", "permissions must be an array of strings", false);
                String perm = (String) o;
                if (!PERM_RE.matcher(perm).matches()) throw new DeployException("PAD-PRM-004", "invalid permission id format: " + perm, false);
                if (!Permissions.isKnown(perm)) throw new DeployException("PAD-PRM-004", "unknown permission id: " + perm, false);
                if (!seen.add(perm)) throw new DeployException("PAD-MOD-002", "permissions contains duplicates", false);
            }
        }
        Object uiObj = manifest.opt("ui");
        if (uiObj != null && !manifest.isNull("ui")) {
            if (!(uiObj instanceof JSONObject)) throw new DeployException("PAD-MOD-002", "ui must be an object", false);
            JSONObject ui = (JSONObject) uiObj;
            String mode = ui.optString("defaultMode", "fullscreen");
            if (!inArray(mode, UI_MODES)) throw new DeployException("PAD-MOD-002", "ui.defaultMode is invalid", false);
            if ("widget".equals(mode) && !"web".equals(type)) {
                throw new DeployException("PAD-MOD-002", "ui.defaultMode=widget requires web module", false);
            }
            if (ui.has("widget") && !ui.isNull("widget")) {
                Object wObj = ui.opt("widget");
                if (!(wObj instanceof JSONObject)) throw new DeployException("PAD-MOD-002", "ui.widget must be an object", false);
                JSONObject w = (JSONObject) wObj;
                Iterator<String> keys = w.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    if (!inArray(k, WIDGET_KEYS)) throw new DeployException("PAD-MOD-002", "ui.widget has unknown field: " + k, false);
                }
                if (w.has("w")) {
                    int v = w.optInt("w", -1);
                    if (v < 1 || v > 16) throw new DeployException("PAD-MOD-002", "ui.widget.w must be 1..16", false);
                }
                if (w.has("h")) {
                    int v = w.optInt("h", -1);
                    if (v < 1 || v > 8) throw new DeployException("PAD-MOD-002", "ui.widget.h must be 1..8", false);
                }
                if (w.has("expandable") && !(w.opt("expandable") instanceof Boolean)) {
                    throw new DeployException("PAD-MOD-002", "ui.widget.expandable must be boolean", false);
                }
                if (w.has("refresh")) {
                    int v = w.optInt("refresh", -1);
                    if (v < 0 || v > 86400) throw new DeployException("PAD-MOD-002", "ui.widget.refresh must be 0..86400", false);
                }
            }
        }
        if (manifest.has("provides") && manifest.optJSONArray("provides") == null) {
            throw new DeployException("PAD-MOD-002", "provides must be an array", false);
        }
        JSONArray provides = manifest.optJSONArray("provides");
        if (provides != null) {
            for (int i = 0; i < provides.length(); i++) {
                Object po = provides.opt(i);
                if (!(po instanceof JSONObject)) throw new DeployException("PAD-MOD-002", "provides item must be an object", false);
                JSONObject p = (JSONObject) po;
                if (p.has("title") && !p.isNull("title")) {
                    Object t = p.opt("title");
                    if (!(t instanceof String) || ((String) t).isEmpty() || ((String) t).length() > 80) {
                        throw new DeployException("PAD-MOD-002", "provides.title must be a string 1..80", false);
                    }
                }
                if (p.has("description") && !p.isNull("description")) {
                    Object d = p.opt("description");
                    if (!(d instanceof String) || ((String) d).length() > 2000) {
                        throw new DeployException("PAD-MOD-002", "provides.description must be a string <= 2000", false);
                    }
                }
                if (p.has("whenToUse") && !p.isNull("whenToUse")) {
                    Object w = p.opt("whenToUse");
                    if (!(w instanceof JSONArray) || ((JSONArray) w).length() > 8) {
                        throw new DeployException("PAD-MOD-002", "provides.whenToUse must be an array (<= 8 items)", false);
                    }
                    JSONArray wa = (JSONArray) w;
                    for (int k = 0; k < wa.length(); k++) {
                        Object s = wa.opt(k);
                        if (!(s instanceof String) || ((String) s).isEmpty() || ((String) s).length() > 200) {
                            throw new DeployException("PAD-MOD-002", "provides.whenToUse items must be strings <= 200", false);
                        }
                    }
                }
                for (String key : new String[]{"parameters", "returns"}) {
                    if (p.has(key) && !p.isNull(key) && !(p.opt(key) instanceof JSONObject)) {
                        throw new DeployException("PAD-MOD-002", "provides." + key + " must be an object (JSON Schema)", false);
                    }
                }
                if (p.has("examples") && !p.isNull("examples")) {
                    Object ex = p.opt("examples");
                    if (!(ex instanceof JSONArray) || ((JSONArray) ex).length() > 5) {
                        throw new DeployException("PAD-MOD-002", "provides.examples must be an array (<= 5 items)", false);
                    }
                    JSONArray ea = (JSONArray) ex;
                    for (int k = 0; k < ea.length(); k++) {
                        Object eo = ea.opt(k);
                        if (!(eo instanceof JSONObject)) throw new DeployException("PAD-MOD-002", "provides.examples item must be an object", false);
                        JSONObject e = (JSONObject) eo;
                        if (e.has("description") && !e.isNull("description") && !(e.opt("description") instanceof String)) {
                            throw new DeployException("PAD-MOD-002", "provides.examples.description must be a string", false);
                        }
                        if (e.has("args") && !e.isNull("args") && !(e.opt("args") instanceof JSONObject)) {
                            throw new DeployException("PAD-MOD-002", "provides.examples.args must be an object", false);
                        }
                    }
                }
                if (p.has("linkable") && !p.isNull("linkable") && !(p.opt("linkable") instanceof Boolean)) {
                    throw new DeployException("PAD-MOD-002", "provides.linkable must be boolean", false);
                }
            }
        }
        String entry = manifest.optString("entry", "");
        if (entry.isEmpty() || !ENTRY_RE.matcher(entry).matches() || !isSafeZipPath(entry, false)) {
            throw new DeployException("PAD-MOD-004", "web module requires safe relative entry", false);
        }
        File entryFile = new File(workDir, entry);
        if (!entryFile.isFile() || !entryFile.getCanonicalPath().startsWith(workDir.getCanonicalPath() + File.separator)) {
            throw new DeployException("PAD-MOD-004", "entry file not found: " + entry, false);
        }
    }

    // ---- helpers ----

    private static final java.util.regex.Pattern ID_RE =
            java.util.regex.Pattern.compile("^[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*$");
    private static final java.util.regex.Pattern SEMVER_RE =
            java.util.regex.Pattern.compile("^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?$");
    private static final java.util.regex.Pattern PERM_RE =
            java.util.regex.Pattern.compile("^core\\.[a-z][a-z0-9_]*(?:\\.[a-z][a-z0-9_]*)+$");
    private static final java.util.regex.Pattern ENTRY_RE =
            java.util.regex.Pattern.compile("^[A-Za-z0-9._/-]+$");

    private static boolean inArray(String value, String[] arr) {
        for (String s : arr) if (s.equals(value)) return true;
        return false;
    }

    private static boolean isSafeZipPath(String name, boolean dir) {
        if (name == null || name.isEmpty()) return false;
        if (name.startsWith("/") || name.contains("\\") || name.indexOf('\0') >= 0) return false;
        String check = name;
        if (dir && check.endsWith("/")) check = check.substring(0, check.length() - 1);
        if (check.isEmpty() || check.length() > 240) return false;
        for (String part : check.split("/")) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return false;
        }
        return true;
    }

    private void cleanupExpired() {
        long now = System.currentTimeMillis();
        List<String> stale = new ArrayList<>();
        synchronized (uploads) {
            for (Upload u : uploads.values()) {
                if (now - u.createdAt > UPLOAD_TTL_MS) stale.add(u.uploadId);
            }
        }
        for (String id : stale) abort(id);
    }

    private String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        random.nextBytes(b);
        return hex(b);
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte x : data) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static String readText(File file) throws Exception {
        try (InputStream in = new FileInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return true;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        return f.delete();
    }
}
