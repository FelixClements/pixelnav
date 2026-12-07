package app.pixelnav;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** adb test hook (DUMP-guarded): toggle Pixel Nav, inspect live status, or trigger button actions. */
public class TestReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        NavService svc = NavService.instance;
        if ("app.pixelnav.SET_ENABLED".equals(action)) {
            boolean on = intent.getBooleanExtra("on", true);
            NavService.prefs(context).edit().putBoolean("enabled", on).apply();
            if (svc != null) {
                svc.applyState();
            } else if (!on) {
                Shell.background(() -> Shell.hideSystemNavButtons(false));
            }
            Log.i(Shell.TAG, "TestReceiver SET_ENABLED on=" + on);
        } else if ("app.pixelnav.STATUS".equals(action)) {
            Log.i(Shell.TAG, "TestReceiver STATUS: " + (svc == null ? "service not connected" : svc.statusSummary()));
            if (svc != null) {
                svc.dumpWindowsToLog();
            }
        } else if ("app.pixelnav.PRESS".equals(action) && svc != null) {
            String btn = intent.getStringExtra("button");
            if ("back".equals(btn)) {
                svc.performBack();
            } else if ("home".equals(btn)) {
                svc.performHome();
            } else if ("home_long".equals(btn)) {
                svc.performHomeLongPress();
            } else if ("recents".equals(btn)) {
                svc.performRecents();
            }
        }
    }
}
