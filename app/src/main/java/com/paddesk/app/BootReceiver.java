package com.paddesk.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts PadDesk after boot so it can act as a desk display/launcher. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        LogService.init(context);
        LogService.i("BootReceiver", "boot completed, starting PadDesk");
        try { AlarmService.rescheduleAll(context); } catch (Exception ignored) {}
        Intent launch = new Intent(context, MainActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(launch);
    }
}
