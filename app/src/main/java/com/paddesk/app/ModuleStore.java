package com.paddesk.app;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Discovers independently installed modules under /sdcard/PadDesk/modules/<id>/manifest.json.
 * Reads the v1 manifest standard (see docs/FRAMEWORK_SPEC.md and spec/manifest.schema.json)
 * in a forward-compatible way: unknown/newer fields are preserved for the shell, unsupported
 * schema versions or module types are reported instead of crashing the framework.
 */
public final class ModuleStore {
    private static final String TAG = "PadDesk";

    public static final String FRAMEWORK_VERSION = "0.6.0";
    public static final int API_LEVEL = 1;
    public static final int MANIFEST_SCHEMA_VERSION = 1;

    private ModuleStore() {}

    public static File rootDir() {
        return new File(Environment.getExternalStorageDirectory(), "PadDesk");
    }

    public static File modulesDir() {
        return new File(rootDir(), "modules");
    }

    public static void ensureDirs() {
        File dir = modulesDir();
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
    }

    public static JSONArray list(Context ctx) {
        JSONArray result = new JSONArray();
        File dir = modulesDir();
        File[] children = dir.listFiles();
        if (children == null) {
            return result;
        }

        List<JSONObject> items = new ArrayList<>();
        for (File child : children) {
            if (!child.isDirectory()) continue;
            File manifest = new File(child, "manifest.json");
            if (!manifest.isFile()) continue;
            try {
                String text = new String(readFile(manifest), StandardCharsets.UTF_8);
                JSONObject obj = new JSONObject(text);

                String id = obj.optString("id", child.getName());
                String type = obj.optString("type", "web");
                String name = obj.optString("name", id);
                String version = obj.optString("version", "0.0.0");
                String description = obj.optString("description", "");
                String icon = obj.optString("icon", "");
                String accent = obj.optString("accent", "#4dd0e1");
                int order = obj.optInt("order", 100);
                int schemaVersion = obj.optInt("schemaVersion", 1);
                String minFramework = obj.optString("minFramework", "");
                String maxFramework = obj.optString("maxFramework", "");
                JSONArray permissions = arrayOrEmpty(obj.optJSONArray("permissions"));

                boolean compatible = true;
                String reason = "";
                if (schemaVersion > MANIFEST_SCHEMA_VERSION) {
                    compatible = false;
                    reason = "清单版本 " + schemaVersion + " 高于当前框架支持的 " + MANIFEST_SCHEMA_VERSION;
                } else if (!minFramework.isEmpty() && compareSemver(FRAMEWORK_VERSION, minFramework) < 0) {
                    compatible = false;
                    reason = "需要框架版本 >= " + minFramework;
                } else if (!maxFramework.isEmpty() && compareSemver(FRAMEWORK_VERSION, maxFramework) > 0) {
                    compatible = false;
                    reason = "仅支持框架版本 <= " + maxFramework;
                } else {
                    for (int i = 0; i < permissions.length(); i++) {
                        String perm = permissions.optString(i, "");
                        if (!Permissions.isKnown(perm)) {
                            compatible = false;
                            reason = "未知权限：" + perm;
                            break;
                        }
                    }
                }
                boolean runtimeSupported = "web".equals(type) || "app".equals(type);
                if (compatible && !runtimeSupported) {
                    reason = "模块类型 " + type + " 暂未启用";
                }

                JSONObject item = new JSONObject();
                item.put("id", id);
                item.put("dir", child.getName());
                item.put("name", name);
                item.put("version", version);
                item.put("type", type);
                item.put("description", description);
                item.put("icon", icon);
                item.put("accent", accent);
                item.put("order", order);
                item.put("schemaVersion", schemaVersion);
                item.put("minFramework", minFramework);
                item.put("permissions", permissions);
                item.put("provides", arrayOrEmpty(obj.optJSONArray("provides")));
                item.put("requires", arrayOrEmpty(obj.optJSONArray("requires")));
                item.put("compatible", compatible);
                item.put("runtimeSupported", runtimeSupported);
                item.put("reason", reason);

                JSONObject network = obj.optJSONObject("network");
                if (network != null) item.put("network", network);
                JSONObject background = obj.optJSONObject("background");
                if (background != null) item.put("background", background);
                JSONObject storage = obj.optJSONObject("storage");
                if (storage != null) item.put("storage", storage);
                JSONObject ui = obj.optJSONObject("ui");
                if (ui != null) item.put("ui", ui);
                JSONObject events = obj.optJSONObject("events");
                if (events != null) item.put("events", events);

                if ("app".equals(type) || "plugin".equals(type) || "bridge".equals(type)) {
                    String pkg = obj.optString("package", "");
                    item.put("package", pkg);
                    item.put("installed", isPackageInstalled(ctx, pkg));
                } else if ("web".equals(type) || "theme".equals(type)) {
                    String entry = obj.optString("entry", "index.html");
                    item.put("entry", entry);
                    boolean entrySafe = !entry.isEmpty() && !entry.contains("..") && !entry.startsWith("/");
                    File entryFile = new File(child, entry);
                    boolean installed = false;
                    if (entrySafe) {
                        try {
                            String base = child.getCanonicalPath();
                            String file = entryFile.getCanonicalPath();
                            installed = file.startsWith(base + File.separator) && entryFile.isFile();
                        } catch (Exception ignored) {
                        }
                    }
                    item.put("installed", installed);
                } else {
                    item.put("installed", false);
                }

                items.add(item);
            } catch (Exception e) {
                Log.w(TAG, "Invalid module manifest: " + manifest, e);
            }
        }

        Collections.sort(items, (a, b) -> Integer.compare(a.optInt("order", 100), b.optInt("order", 100)));
        for (JSONObject item : items) {
            result.put(item);
        }
        return result;
    }

    public static JSONObject find(Context ctx, String moduleId) {
        if (moduleId == null || moduleId.isEmpty()) return null;
        JSONArray all = list(ctx);
        for (int i = 0; i < all.length(); i++) {
            JSONObject item = all.optJSONObject(i);
            if (item != null && moduleId.equals(item.optString("id"))) return item;
        }
        return null;
    }

    private static JSONArray arrayOrEmpty(JSONArray array) {
        return array != null ? array : new JSONArray();
    }

    private static boolean isPackageInstalled(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            ctx.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    /** Simple SemVer comparison for major.minor.patch (pre-release/build metadata ignored). */
    private static int compareSemver(String a, String b) {
        try {
            String[] pa = a.split("[-+]")[0].split("\\.");
            String[] pb = b.split("[-+]")[0].split("\\.");
            for (int i = 0; i < 3; i++) {
                int va = i < pa.length ? Integer.parseInt(pa[i]) : 0;
                int vb = i < pb.length ? Integer.parseInt(pb[i]) : 0;
                if (va != vb) return Integer.compare(va, vb);
            }
            return 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private static byte[] readFile(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
}
