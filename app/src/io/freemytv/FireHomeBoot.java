package io.freemytv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** The TV started, on Fire OS 6 (see FireHomeWatch): the early notice, then the usual one in case that didn't do. */
public class FireHomeBoot extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) FireHomeWatch.start(context, FireHomeWatch.EARLY);
        else if (Intent.ACTION_BOOT_COMPLETED.equals(action)) FireHomeWatch.start(context, FireHomeWatch.BOOTED);
    }
}
