package com.paddesk.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;

/** Persistent per-pair module link grants (caller module -> provider module). */
public final class LinkStore {
    private LinkStore() {}

    private static File storeFile(Context ctx) {
        return new File(ConfigStore.frameworkDir(ctx), "links.json");
    }

    public static JSONObject snapshot(Context ctx) {
        JSONObject o = ConfigStore.readJson(storeFile(ctx));
        try {
            if (!o.has("version")) o.put("version", 1);
            if (!o.has("grants") || o.optJSONArray("grants") == null) o.put("grants", new JSONArray());
        } catch (Exception ignored) {
        }
        return o;
    }

    public static JSONArray list(Context ctx) {
        JSONArray arr = snapshot(ctx).optJSONArray("grants");
        return arr == null ? new JSONArray() : arr;
    }

    public static boolean has(Context ctx, String callerId, String providerId) {
        if (callerId == null || providerId == null || callerId.isEmpty() || providerId.isEmpty()) return false;
        JSONArray arr = list(ctx);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject g = arr.optJSONObject(i);
            if (g == null) continue;
            if (callerId.equals(g.optString("caller", "")) && providerId.equals(g.optString("provider", ""))) {
                return true;
            }
        }
        return false;
    }

    public static JSONObject grant(Context ctx, String callerId, String providerId, String method) throws Exception {
        JSONObject snap = snapshot(ctx);
        JSONArray arr = snap.optJSONArray("grants");
        if (arr == null) {
            arr = new JSONArray();
            snap.put("grants", arr);
        }
        JSONObject existing = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject g = arr.optJSONObject(i);
            if (g == null) continue;
            if (callerId.equals(g.optString("caller", "")) && providerId.equals(g.optString("provider", ""))) {
                existing = g;
                break;
            }
        }
        if (existing == null) {
            existing = new JSONObject();
            existing.put("caller", callerId);
            existing.put("provider", providerId);
            arr.put(existing);
        }
        existing.put("grantedAt", System.currentTimeMillis());
        existing.put("method", method == null || method.isEmpty() ? "manual" : method);
        ConfigStore.writeJsonAtomic(storeFile(ctx), snap);
        LogService.i("LinkStore", "grant " + callerId + " -> " + providerId);
        return existing;
    }

    public static boolean revoke(Context ctx, String callerId, String providerId) throws Exception {
        JSONObject snap = snapshot(ctx);
        JSONArray arr = snap.optJSONArray("grants");
        if (arr == null) return false;
        JSONArray next = new JSONArray();
        boolean removed = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject g = arr.optJSONObject(i);
            if (g == null) continue;
            if (callerId.equals(g.optString("caller", "")) && providerId.equals(g.optString("provider", ""))) {
                removed = true;
            } else {
                next.put(g);
            }
        }
        if (!removed) return false;
        snap.put("grants", next);
        ConfigStore.writeJsonAtomic(storeFile(ctx), snap);
        LogService.i("LinkStore", "revoke " + callerId + " -> " + providerId);
        return true;
    }
}
