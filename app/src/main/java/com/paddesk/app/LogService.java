package com.paddesk.app;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Locale;

/** Ring-buffer + rotating file logger for diagnostics. */
public final class LogService {
    private static final int MAX_MEMORY = 300;
    private static final long MAX_FILE_BYTES = 256 * 1024;
    private static final Deque<String> BUFFER = new ArrayDeque<>();
    private static File logFile;
    private static final SimpleDateFormat TS = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);

    private LogService() {}

    public static synchronized void init(Context ctx) {
        try {
            File dir = new File(ConfigStore.frameworkDir(ctx), "logs");
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            logFile = new File(dir, "core.log");
        } catch (Exception e) {
            logFile = null;
        }
    }

    public static void i(String tag, String msg) { write("I", tag, msg); }
    public static void w(String tag, String msg) { write("W", tag, msg); }
    public static void e(String tag, String msg) { write("E", tag, msg); }

    private static synchronized void write(String level, String tag, String msg) {
        String line = TS.format(new Date()) + " " + level + "/" + tag + ": " + msg;
        int prio = "E".equals(level) ? Log.ERROR : ("W".equals(level) ? Log.WARN : Log.INFO);
        Log.println(prio, tag, msg);
        BUFFER.addLast(line);
        while (BUFFER.size() > MAX_MEMORY) BUFFER.removeFirst();
        if (logFile == null) return;
        try {
            if (logFile.exists() && logFile.length() > MAX_FILE_BYTES) {
                File old = new File(logFile.getPath() + ".1");
                if (old.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                }
                //noinspection ResultOfMethodCallIgnored
                logFile.renameTo(old);
            }
            try (FileOutputStream out = new FileOutputStream(logFile, true)) {
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    public static synchronized JSONArray recent(int limit) {
        JSONArray arr = new JSONArray();
        int skip = Math.max(0, BUFFER.size() - limit);
        int i = 0;
        for (String line : BUFFER) {
            if (i++ >= skip) arr.put(line);
        }
        return arr;
    }
}
