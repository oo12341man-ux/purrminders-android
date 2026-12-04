package com.purrminders.cats;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** After a restart or an app update, start watching the phone calendar again. */
public class PurrBootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        PurrCalendarJob.schedule(context.getApplicationContext());
    }
}
