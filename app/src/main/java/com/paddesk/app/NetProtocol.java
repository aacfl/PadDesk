package com.paddesk.app;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** Line-delimited JSON control messages (UTF-8, max 64KB) for LAN Protocol v1. */
public final class NetProtocol {
    public static final int PROTO_VERSION = 1;
    public static final int MAX_MESSAGE_BYTES = 64 * 1024;
    public static final int STREAM_MAGIC = 0x5044; // "PD"
    public static final int STREAM_HEADER_BYTES = 24;
    public static final int STREAM_MAX_FRAME = 64 * 1024;

    private NetProtocol() {}

    public static JSONObject read(BufferedInputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            if (b == '\r') continue;
            if (buf.size() >= MAX_MESSAGE_BYTES) throw new IOException("message too large");
            buf.write(b);
        }
        if (!any && buf.size() == 0) return null;
        String line = new String(buf.toByteArray(), StandardCharsets.UTF_8).trim();
        if (line.isEmpty()) return null;
        return new JSONObject(line);
    }

    public static synchronized void write(OutputStream out, JSONObject message) throws Exception {
        byte[] data = (message.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_MESSAGE_BYTES) throw new IOException("message too large");
        out.write(data);
        out.flush();
    }

    public static JSONObject message(String type) {
        JSONObject o = new JSONObject();
        try {
            o.put("v", PROTO_VERSION);
            o.put("type", type);
            o.put("ts", System.currentTimeMillis());
        } catch (Exception ignored) {
        }
        return o;
    }

    public static JSONObject errorObject(String code, String message, boolean retryable) {
        JSONObject err = new JSONObject();
        try {
            err.put("code", code);
            err.put("message", message);
            err.put("retryable", retryable);
        } catch (Exception ignored) {
        }
        return err;
    }

    public static JSONObject errorMessage(String type, String id, String sessionId, String code, String message, boolean retryable) {
        JSONObject o = message(type);
        try {
            if (id != null) o.put("id", id);
            if (sessionId != null) o.put("sessionId", sessionId);
            o.put("ok", false);
            o.put("error", errorObject(code, message, retryable));
        } catch (Exception ignored) {
        }
        return o;
    }

    public static void writeError(OutputStream out, String type, String id, String sessionId, String code, String message, boolean retryable) {
        try {
            write(out, errorMessage(type, id, sessionId, code, message, retryable));
        } catch (Exception ignored) {
        }
    }

    public static byte[] readFully(InputStream in, int len) throws IOException {
        byte[] data = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(data, off, len - off);
            if (n < 0) throw new IOException("unexpected eof");
            off += n;
        }
        return data;
    }

    public static int readInt(InputStream in) throws IOException {
        int b0 = in.read();
        int b1 = in.read();
        int b2 = in.read();
        int b3 = in.read();
        if ((b0 | b1 | b2 | b3) < 0) throw new IOException("unexpected eof");
        return (b0 << 24) | (b1 << 16) | (b2 << 8) | b3;
    }
}
