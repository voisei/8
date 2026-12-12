package com.phonebridge.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Turns automatic receiving back on after the phone restarts or the app updates. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        if (Prefs.enabled(c) && Prefs.isPaired(c)) {
            try {
                BridgeService.start(c);
            } catch (RuntimeException ignored) {
                // The system may refuse; the user can open the app to start it again.
            }
        }
    }
}
