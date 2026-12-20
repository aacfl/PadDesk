package com.paddesk.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.UUID;

/** Persistent exact alarm/timer/reminder scheduler backed by AlarmManager. */
public final class AlarmService {
    private final Context context;

    public AlarmService(Context context) {
        this.context = context.getApplicationContext();
    }

    private static File storeFile(Context ctx) {
        return new File(ConfigStore.frameworkDir(ctx), "alarms.json");
    }

    private static JSONObject error(String code, String message, boolean retryable) {
        try {
            JSONObject err = new JSONObject();
            err.put("code", code);
            err.put("message", message);
            err.put("retryable", retryable);
            JSONObject res = new JSONObject();
            res.put("ok", false);
            res.put("error", err);
            return res;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static JSONObject ok(JSONObject result) throws Exception {
        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("result", result);
        return res;
    }

    private static JSONArray loadArray(Context ctx) {
        JSONObject obj = ConfigStore.readJson(storeFile(ctx));
        JSONArray arr = obj.optJSONArray("alarms");
        return arr == null ? new JSONArray() : arr;
    }

    private static void saveArray(Context ctx, JSONArray arr) throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("alarms", arr);
        ConfigStore.writeJsonAtomic(storeFile(ctx), obj);
    }

    private static int requestCode(String id) {
        return id.hashCode();
    }

    private static PendingIntent pendingIntent(Context ctx, String id, JSONObject alarm, int flags) {
        Intent intent = new Intent(ctx, AlarmReceiver.class);
        intent.setAction("com.paddesk.app.ALARM_FIRE");
        intent.putExtra("id", id);
        if (alarm != null) {
            intent.putExtra("title", alarm.optString("title", "提醒"));
            intent.putExtra("message", alarm.optString("message", ""));
        }
        return PendingIntent.getBroadcast(ctx, requestCode(id), intent, flags);
    }

    private void schedule(Context ctx, String id, JSONObject alarm) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long at = alarm.optLong("at", 0);
        PendingIntent pi = pendingIntent(ctx, id, alarm, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        if (Build.VERSION.SDK_INT >= 23) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } else {
            am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
        }
    }

    public JSONObject set(JSONObject args) throws Exception {
        long now = System.currentTimeMillis();
        long at = args.optLong("at", 0);
        long delayMs = args.optLong("delayMs", 0);
        if (at <= 0 && delayMs > 0) at = now + delayMs;
        if (at <= now + 500) {
            return error("PAD-RUN-004", "alarm time must be in the future", false);
        }
        String title = args.optString("title", "").trim();
        if (title.isEmpty()) title = args.optString("kind", "reminder").equals("timer") ? "计时结束" : "提醒";
        String message = args.optString("message", "").trim();
        String repeat = args.optString("repeat", "once");
        if (!"once".equals(repeat) && !"daily".equals(repeat) && !"weekdays".equals(repeat)) {
            return error("PAD-RUN-004", "unsupported repeat: " + repeat, false);
        }
        String id = "alarm-" + Long.toString(now, 36) + "-" + UUID.randomUUID().toString().substring(0, 4);
        JSONObject alarm = new JSONObject();
        alarm.put("id", id);
        alarm.put("at", at);
        alarm.put("title", title);
        alarm.put("message", message);
        alarm.put("repeat", repeat);
        alarm.put("kind", args.optString("kind", "reminder"));
        alarm.put("createdAt", now);

        synchronized (AlarmService.class) {
            JSONArray arr = loadArray(context);
            arr.put(alarm);
            saveArray(context, arr);
        }
        schedule(context, id, alarm);
        AuditService.record(context, "core", "system.alarm.set", new JSONObject().put("id", id).put("at", at));
        return ok(new JSONObject().put("id", id).put("at", at).put("title", title).put("repeat", repeat));
    }

    public JSONObject cancel(JSONObject args) throws Exception {
        String id = args.optString("id", "");
        if (id.isEmpty()) return error("PAD-RUN-004", "id is required", false);
        boolean removed = false;
        synchronized (AlarmService.class) {
            JSONArray arr = loadArray(context);
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.optJSONObject(i);
                if (a == null) continue;
                if (id.equals(a.optString("id", ""))) {
                    removed = true;
                } else {
                    next.put(a);
                }
            }
            if (removed) saveArray(context, next);
        }
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            PendingIntent pi = pendingIntent(context, id, null, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.cancel(pi);
            pi.cancel();
        }
        if (!removed) return error("PAD-RUN-004", "alarm not found", false);
        AuditService.record(context, "core", "system.alarm.cancel", new JSONObject().put("id", id));
        return ok(new JSONObject().put("cancelled", true).put("id", id));
    }

    public JSONObject list() throws Exception {
        JSONArray arr = loadArray(context);
        long now = System.currentTimeMillis();
        List<JSONObject> items = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject a = arr.optJSONObject(i);
            if (a != null && a.optLong("at", 0) > 0) items.add(a);
        }
        items.sort((a, b) -> Long.compare(a.optLong("at", 0), b.optLong("at", 0)));
        JSONArray out = new JSONArray();
        for (JSONObject a : items) {
            out.put(a);
        }
        JSONObject result = new JSONObject();
        result.put("alarms", out);
        result.put("now", now);
        return ok(result);
    }

    /** Re-schedule persisted alarms after reboot. */
    public static void rescheduleAll(Context ctx) {
        try {
            AlarmService service = new AlarmService(ctx);
            JSONArray arr = loadArray(ctx);
            long now = System.currentTimeMillis();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.optJSONObject(i);
                if (a == null) continue;
                long at = a.optLong("at", 0);
                if (at <= now) {
                    String repeat = a.optString("repeat", "once");
                    if ("once".equals(repeat)) continue;
                    long next = nextTrigger(at, repeat, now);
                    if (next <= 0) continue;
                    a.put("at", next);
                }
                service.schedule(ctx, a.optString("id", ""), a);
            }
            saveArray(ctx, arr);
        } catch (Exception e) {
            LogService.w("AlarmService", "reschedule failed: " + e.getMessage());
        }
    }

    private static long nextTrigger(long previousAt, String repeat, long now) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(previousAt);
        for (int i = 0; i < 400; i++) {
            if ("daily".equals(repeat)) {
                cal.add(Calendar.DAY_OF_YEAR, 1);
            } else if ("weekdays".equals(repeat)) {
                cal.add(Calendar.DAY_OF_YEAR, 1);
                int dow = cal.get(Calendar.DAY_OF_WEEK);
                if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) continue;
            } else {
                return 0;
            }
            if (cal.getTimeInMillis() > now) return cal.getTimeInMillis();
        }
        return 0;
    }

    /** Called by AlarmReceiver when an alarm fires. */
    public static void handleFire(Context ctx, Intent intent) {
        try {
            LogService.init(ctx);
            String id = intent.getStringExtra("id");
            String title = intent.getStringExtra("title");
            String message = intent.getStringExtra("message");
            if (title == null || title.isEmpty()) title = "提醒";
            if (message == null) message = "";
            long now = System.currentTimeMillis();
            boolean found = false;
            synchronized (AlarmService.class) {
                JSONArray arr = loadArray(ctx);
                JSONArray next = new JSONArray();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject a = arr.optJSONObject(i);
                    if (a == null) continue;
                    if (id != null && id.equals(a.optString("id", ""))) {
                        found = true;
                        title = a.optString("title", title);
                        message = a.optString("message", message);
                        String repeat = a.optString("repeat", "once");
                        if ("once".equals(repeat)) continue;
                        long nextAt = nextTrigger(a.optLong("at", now), repeat, now);
                        if (nextAt > 0) {
                            a.put("at", nextAt);
                            next.put(a);
                        }
                    } else {
                        next.put(a);
                    }
                }
                saveArray(ctx, next);
            }
            NotifyHelper.showAlarm(ctx, (id == null ? "alarm" : id).hashCode(), title, message.isEmpty() ? "时间到了" : message);
            AuditService.record(ctx, "core", "system.alarm.fired", new JSONObject().put("id", id == null ? "" : id));
            LogService.i("AlarmReceiver", "fired " + (found ? id : "(unknown)"));
        } catch (Exception e) {
            LogService.w("AlarmReceiver", "handleFire failed: " + e.getMessage());
        }
    }
}
