package com.paddesk.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;

/** Simple foreground activity indicator notifications (mic/camera/capture). */
public final class NotifyHelper {
    private NotifyHelper() {}

    private static NotificationManager nm(Context ctx) {
        return (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    public static void show(Context ctx, int id, String title, String text) {
        try {
            NotificationManager manager = nm(ctx);
            if (manager == null) return;
            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= 26) {
                String ch = "paddesk_active";
                NotificationChannel channel = new NotificationChannel(ch, "PadDesk 活动能力", NotificationManager.IMPORTANCE_LOW);
                manager.createNotificationChannel(channel);
                builder = new Notification.Builder(ctx, ch);
            } else {
                builder = new Notification.Builder(ctx);
            }
            builder.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setOngoing(true);
            manager.notify(id, builder.build());
        } catch (Exception e) {
            LogService.w("Notify", "notify failed: " + e.getMessage());
        }
    }

    public static void cancel(Context ctx, int id) {
        try {
            NotificationManager manager = nm(ctx);
            if (manager != null) manager.cancel(id);
        } catch (Exception ignored) {
        }
    }
}
