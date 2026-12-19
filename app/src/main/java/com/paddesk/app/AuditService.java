package com.paddesk.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Append-only permission/capability/plugin audit log (private framework storage). */
public final class AuditService {
    private static final int MAX_LINES = 2000;
    private static final String TAG = "Audit";

    private AuditService() {}

    private static File file(Context ctx) {
        return new File(ConfigStore.frameworkDir(ctx), "audit.log");
    }

    public static synchronized void record(Context ctx, String actor, String action, JSONObject detail) {
        try {
            JSONObject o = new JSONObject();
            o.put("ts", System.currentTimeMillis());
            o.put("actor", actor == null ? "" : actor);
            o.put("action", action == null ? "" : action);
            if (detail != null) o.put("detail", detail);
            File f = file(ctx);
            List<String> lines = readLines(f);
            lines.add(o.toString());
            while (lines.size() > MAX_LINES) lines.remove(0);
            File tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                StringBuilder sb = new StringBuilder();
                for (String line : lines) sb.append(line).append('\n');
                out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
            if (f.exists()) f.delete();
            tmp.renameTo(f);
            LogService.i(TAG, (actor == null ? "" : actor) + " " + action);
        } catch (Exception e) {
            LogService.w(TAG, "audit write failed: " + e.getMessage());
        }
    }

    public static JSONArray recent(Context ctx, int limit) {
        JSONArray arr = new JSONArray();
        List<String> lines = readLines(file(ctx));
        int start = Math.max(0, lines.size() - Math.max(0, limit));
        for (int i = start; i < lines.size(); i++) {
            try {
                arr.put(new JSONObject(lines.get(i)));
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    private static List<String> readLines(File f) {
        List<String> lines = new ArrayList<>();
        if (f == null || !f.isFile()) return lines;
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                if (!line.trim().isEmpty()) lines.add(line);
            }
        } catch (Exception ignored) {
        }
        return lines;
    }
}
