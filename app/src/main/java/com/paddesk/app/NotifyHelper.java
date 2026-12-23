package com.paddesk.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Simple foreground activity indicator notifications (mic/camera/capture). */
public final class NotifyHelper {
    private NotifyHelper() {}

    private static NotificationManager nm(Context ctx) {
        return (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    public static Notification build(Context ctx, int id, String title, String text) {
        NotificationManager manager = nm(ctx);
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            String ch = "paddesk_active";
            if (manager != null) {
                NotificationChannel channel = new NotificationChannel(ch, "PadDesk 活动能力", NotificationManager.IMPORTANCE_LOW);
                manager.createNotificationChannel(channel);
            }
            builder = new Notification.Builder(ctx, ch);
        } else {
            builder = new Notification.Builder(ctx);
        }
        builder.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true);
        return builder.build();
    }

    public static void show(Context ctx, int id, String title, String text) {
        try {
            NotificationManager manager = nm(ctx);
            if (manager == null) return;
            manager.notify(id, build(ctx, id, title, text));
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

    public static void showAlarm(Context ctx, int id, String title, String text) {
        try {
            NotificationManager manager = nm(ctx);
            if (manager == null) return;
            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= 26) {
                String ch = "paddesk_alarm";
                NotificationChannel channel = new NotificationChannel(ch, "PadDesk 闹钟与提醒", NotificationManager.IMPORTANCE_HIGH);
                channel.enableVibration(true);
                manager.createNotificationChannel(channel);
                builder = new Notification.Builder(ctx, ch);
            } else {
                builder = new Notification.Builder(ctx);
            }
            Intent launch = new Intent(ctx, MainActivity.class);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(ctx, id, launch,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setDefaults(Notification.DEFAULT_ALL)
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            manager.notify(id, builder.build());
        } catch (Exception e) {
            LogService.w("Notify", "alarm notify failed: " + e.getMessage());
        }
    }
}
