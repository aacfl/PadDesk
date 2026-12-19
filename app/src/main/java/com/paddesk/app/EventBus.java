package com.paddesk.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** In-process event bus with per-module subscription filters and bounded queues. */
public final class EventBus {
    private static final int MAX_QUEUE = 100;

    private final Map<String, Set<String>> subscriptions = new HashMap<>();
    private final Map<String, Deque<JSONObject>> queues = new HashMap<>();

    public synchronized void subscribe(String moduleId, String topic) {
        if (moduleId == null || topic == null || topic.isEmpty()) return;
        Set<String> set = subscriptions.get(moduleId);
        if (set == null) {
            set = new HashSet<>();
            subscriptions.put(moduleId, set);
        }
        set.add(topic);
    }

    public synchronized void unsubscribe(String moduleId, String topic) {
        Set<String> set = subscriptions.get(moduleId);
        if (set == null) return;
        if (topic == null || topic.isEmpty()) set.clear();
        else set.remove(topic);
    }

    public synchronized void clearModule(String moduleId) {
        subscriptions.remove(moduleId);
        queues.remove(moduleId);
    }

    private static boolean matches(Set<String> topics, String topic) {
        if (topics == null) return false;
        if (topics.contains("*") || topics.contains(topic)) return true;
        for (String t : topics) {
            if (t.endsWith(".*") && topic.startsWith(t.substring(0, t.length() - 1))) return true;
        }
        return false;
    }

    public synchronized void publish(String source, String topic, JSONObject payload) {
        JSONObject ev = envelope(source, topic, payload);
        for (Map.Entry<String, Set<String>> e : subscriptions.entrySet()) {
            if (matches(e.getValue(), topic)) enqueue(e.getKey(), ev);
        }
    }

    public synchronized void publishTo(String targetModuleId, String source, String topic, JSONObject payload) {
        if (targetModuleId == null) return;
        JSONObject ev = envelope(source, topic, payload);
        enqueue(targetModuleId, ev);
    }

    private JSONObject envelope(String source, String topic, JSONObject payload) {
        JSONObject ev = new JSONObject();
        try {
            ev.put("v", 1);
            ev.put("topic", topic);
            ev.put("source", source == null ? "core" : source);
            ev.put("ts", System.currentTimeMillis());
            ev.put("payload", payload == null ? new JSONObject() : payload);
        } catch (Exception ignored) {
        }
        return ev;
    }

    private void enqueue(String moduleId, JSONObject ev) {
        Deque<JSONObject> q = queues.get(moduleId);
        if (q == null) {
            q = new ArrayDeque<>();
            queues.put(moduleId, q);
        }
        while (q.size() >= MAX_QUEUE) q.pollFirst();
        q.addLast(ev);
    }

    public synchronized JSONArray poll(String moduleId) {
        JSONArray arr = new JSONArray();
        Deque<JSONObject> q = queues.get(moduleId);
        if (q == null) return arr;
        while (!q.isEmpty()) arr.put(q.pollFirst());
        return arr;
    }
}
