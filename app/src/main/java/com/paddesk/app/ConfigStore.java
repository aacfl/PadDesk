package com.paddesk.app;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** Atomic JSON storage for framework config and per-module config/state. */
public final class ConfigStore {
    private ConfigStore() {}

    public static File frameworkDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "framework");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public static File moduleDir(Context ctx, String moduleId) {
        String safe = moduleId.replaceAll("[^a-zA-Z0-9._-]", "_");
        File dir = new File(new File(frameworkDir(ctx), "modules"), safe);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public static File moduleConfigFile(Context ctx, String moduleId) {
        return new File(moduleDir(ctx, moduleId), "config.json");
    }

    public static File frameworkConfigFile(Context ctx) {
        return new File(frameworkDir(ctx), "config.json");
    }

    public static JSONObject readJson(File file) {
        if (file == null || !file.isFile()) return new JSONObject();
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            String text = new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) return new JSONObject();
            return new JSONObject(text);
        } catch (Exception e) {
            LogService.w("ConfigStore", "read failed " + file.getName() + ": " + e.getMessage());
            return new JSONObject();
        }
    }

    public static void writeJsonAtomic(File file, JSONObject obj) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(obj.toString(2).getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        if (file.exists() && !file.delete()) {
            throw new java.io.IOException("cannot replace " + file.getName());
        }
        if (!tmp.renameTo(file)) {
            throw new java.io.IOException("cannot rename " + tmp.getName());
        }
    }

    public static JSONObject getModuleConfig(Context ctx, String moduleId) {
        return readJson(moduleConfigFile(ctx, moduleId));
    }

    public static void setModuleConfig(Context ctx, String moduleId, JSONObject config) throws Exception {
        writeJsonAtomic(moduleConfigFile(ctx, moduleId), config);
    }
}
