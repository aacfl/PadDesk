package com.paddesk.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;

/** Persistent per-module permission grants with default-deny for non-normal permissions. */
public final class PermissionManager {
    private PermissionManager() {}

    private static File storeFile(Context ctx) {
        return new File(ConfigStore.frameworkDir(ctx), "permissions.json");
    }

    public static JSONObject snapshot(Context ctx) {
        return ConfigStore.readJson(storeFile(ctx));
    }

    public static boolean isGranted(Context ctx, String moduleId, String permission) {
        if (permission == null || !Permissions.isKnown(permission)) return false;
        if (Permissions.isNormal(permission)) return true;
        JSONObject map = snapshot(ctx);
        JSONArray arr = map.optJSONArray(moduleId);
        if (arr == null) return false;
        for (int i = 0; i < arr.length(); i++) {
            if (permission.equals(arr.optString(i))) return true;
        }
        return false;
    }

    public static void grant(Context ctx, String moduleId, String permission) throws Exception {
        if (!Permissions.isKnown(permission)) {
            throw new IllegalArgumentException("unknown permission: " + permission);
        }
        JSONObject map = snapshot(ctx);
        JSONArray arr = map.optJSONArray(moduleId);
        if (arr == null) arr = new JSONArray();
        boolean exists = false;
        for (int i = 0; i < arr.length(); i++) {
            if (permission.equals(arr.optString(i))) { exists = true; break; }
        }
        if (!exists) arr.put(permission);
        map.put(moduleId, arr);
        ConfigStore.writeJsonAtomic(storeFile(ctx), map);
        LogService.i("Permissions", "grant " + moduleId + " " + permission);
    }

    public static void revoke(Context ctx, String moduleId, String permission) throws Exception {
        JSONObject map = snapshot(ctx);
        JSONArray arr = map.optJSONArray(moduleId);
        if (arr == null) return;
        JSONArray next = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            String p = arr.optString(i);
            if (!permission.equals(p)) next.put(p);
        }
        map.put(moduleId, next);
        ConfigStore.writeJsonAtomic(storeFile(ctx), map);
        LogService.i("Permissions", "revoke " + moduleId + " " + permission);
    }
}
