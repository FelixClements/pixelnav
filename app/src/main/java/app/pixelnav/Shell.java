package app.pixelnav;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Process;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuBinderWrapper;
import rikka.shizuku.SystemServiceHelper;

/** Privileged shell-uid calls through Shizuku. */
final class Shell {
    static final String TAG = "PixelNav";

    /** StatusBarManager flags that hide ColorOS's own 3-button nav icons without touching Pixel Shade's flag. */
    private static final int DISABLE_HOME = 0x00200000;
    private static final int DISABLE_BACK = 0x00400000;
    private static final int DISABLE_RECENT = 0x01000000;
    private static final int DISABLE_NAV_BUTTONS = DISABLE_HOME | DISABLE_BACK | DISABLE_RECENT;

    /**
     * StatusBarManagerService tracks disable flags per binder token. If our process dies or crashes,
     * the system drops this record automatically and ColorOS's nav buttons return immediately.
     */
    private static final IBinder TOKEN = new Binder("pixelnav-disable");

    private static final ExecutorService EX = Executors.newSingleThreadExecutor();
    private static final ExecutorService FAST = Executors.newSingleThreadExecutor();

    private static volatile boolean navButtonsHidden;
    private static Object activityManager;
    private static Method broadcastMethod;

    static boolean ready() {
        try {
            return Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean isNavButtonsHidden() {
        return navButtonsHidden;
    }

    static void background(Runnable r) {
        EX.execute(r);
    }

    private static Object statusBar() throws ReflectiveOperationException {
        IBinder raw = SystemServiceHelper.getSystemService("statusbar");
        if (raw == null) {
            throw new IllegalStateException("no statusbar service");
        }
        return Class.forName("com.android.internal.statusbar.IStatusBarService$Stub")
                .getMethod("asInterface", IBinder.class)
                .invoke(null, new ShizukuBinderWrapper(raw));
    }

    /** Hides or restores ColorOS's Back/Home/Recents icons via our own fail-safe binder token. */
    static boolean hideSystemNavButtons(boolean hide) {
        if (!ready()) {
            navButtonsHidden = false;
            return false;
        }
        try {
            Object sb = statusBar();
            for (Method m : sb.getClass().getMethods()) {
                if (m.getName().equals("disable") && m.getParameterCount() == 3) {
                    m.invoke(sb, hide ? DISABLE_NAV_BUTTONS : 0, TOKEN, "com.android.shell");
                    navButtonsHidden = hide;
                    Log.i(TAG, "system nav buttons hidden=" + hide);
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "hideSystemNavButtons(" + hide + ") failed", t);
        }
        return false;
    }

    /** Fast binder broadcast of ACTION_CLOSE_SYSTEM_DIALOGS (closes dialogs/volume panel like stock nav keys). */
    static void closeSystemDialogs(String reason) {
        if (!ready()) {
            return;
        }
        FAST.execute(() -> {
            Intent i = new Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra("reason", reason);
            try {
                if (broadcastMethod == null) {
                    IBinder b = new ShizukuBinderWrapper(SystemServiceHelper.getSystemService("activity"));
                    activityManager = Class.forName("android.app.IActivityManager$Stub")
                            .getMethod("asInterface", IBinder.class).invoke(null, b);
                    for (Method m : activityManager.getClass().getMethods()) {
                        if (m.getName().equals("broadcastIntentWithFeature")) {
                            broadcastMethod = m;
                            break;
                        }
                    }
                }
                if (broadcastMethod == null) {
                    return;
                }
                Class<?>[] types = broadcastMethod.getParameterTypes();
                Object[] args = new Object[types.length];
                int[] ints = {0, -1, Process.myUid() / 100000};
                int n = 0;
                for (int k = 0; k < types.length; k++) {
                    Class<?> t = types[k];
                    if (t == Intent.class) {
                        args[k] = i;
                    } else if (t == int.class) {
                        args[k] = n < ints.length ? ints[n++] : 0;
                    } else if (t == boolean.class) {
                        args[k] = false;
                    }
                }
                broadcastMethod.invoke(activityManager, args);
            } catch (Throwable t) {
                Log.w(TAG, "closeSystemDialogs failed", t);
                broadcastMethod = null;
            }
        });
    }

    private static java.lang.Process newProcess(String... cmd) throws ReflectiveOperationException {
        Method m = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
        m.setAccessible(true);
        return (java.lang.Process) m.invoke(null, cmd, null, null);
    }

    /** Blocking shell command with output; call off the main thread. */
    static String exec(String cmd) {
        try {
            java.lang.Process p = newProcess("sh", "-c", cmd);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            InputStream in = p.getInputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            p.waitFor();
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (Throwable t) {
            Log.w(TAG, "exec failed: " + cmd, t);
            return null;
        }
    }
}
