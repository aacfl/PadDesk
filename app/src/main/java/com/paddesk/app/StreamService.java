package com.paddesk.app;

import android.util.Base64;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Bounded in-memory byte streams for media/sensor/screen data consumed via Bridge. */
public final class StreamService {
    private static final int MAX_CHUNKS = 8;

    private static final class Stream {
        final String id;
        final String moduleId;
        final String kind;
        final String format;
        final Deque<byte[]> chunks = new ArrayDeque<>();
        volatile boolean closed;
        long totalBytes;

        Stream(String id, String moduleId, String kind, String format) {
            this.id = id;
            this.moduleId = moduleId;
            this.kind = kind;
            this.format = format;
        }
    }

    private final Map<String, Stream> streams = new HashMap<>();
    private int seq = 0;

    public synchronized JSONObject create(String moduleId, String kind, String format) throws Exception {
        String id = "stream-" + (++seq);
        Stream s = new Stream(id, moduleId, kind, format);
        streams.put(id, s);
        JSONObject res = new JSONObject();
        res.put("streamId", id);
        res.put("kind", kind);
        res.put("format", format == null ? "" : format);
        return res;
    }

    public synchronized void push(String streamId, byte[] data) {
        Stream s = streams.get(streamId);
        if (s == null || data == null || data.length == 0) return;
        while (s.chunks.size() >= MAX_CHUNKS) s.chunks.pollFirst();
        s.chunks.addLast(data);
        s.totalBytes += data.length;
    }

    public synchronized JSONObject read(String moduleId, String streamId) throws Exception {
        Stream s = streams.get(streamId);
        if (s == null) return null;
        if (moduleId != null && !moduleId.equals(s.moduleId)) return null;
        JSONObject res = new JSONObject();
        byte[] chunk = s.chunks.pollFirst();
        if (chunk == null) {
            res.put("streamId", streamId);
            res.put("done", s.closed);
            res.put("data", JSONObject.NULL);
            res.put("byteLength", 0);
            return res;
        }
        res.put("streamId", streamId);
        res.put("kind", s.kind);
        res.put("format", s.format);
        res.put("done", s.closed && s.chunks.isEmpty());
        res.put("data", Base64.encodeToString(chunk, Base64.NO_WRAP));
        res.put("byteLength", chunk.length);
        return res;
    }

    public synchronized void close(String streamId) {
        Stream s = streams.get(streamId);
        if (s != null) s.closed = true;
    }

    public synchronized void closeModule(String moduleId) {
        List<String> ids = new ArrayList<>();
        for (Map.Entry<String, Stream> e : streams.entrySet()) {
            if (moduleId != null && moduleId.equals(e.getValue().moduleId)) ids.add(e.getKey());
        }
        for (String id : ids) streams.remove(id);
    }

    public synchronized void closeAll() {
        streams.clear();
    }
}
