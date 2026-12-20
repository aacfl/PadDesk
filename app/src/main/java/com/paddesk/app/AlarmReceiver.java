package com.paddesk.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Receives exact alarm broadcasts and posts the alarm notification. */
public class AlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        AlarmService.handleFire(context, intent);
    }
}
