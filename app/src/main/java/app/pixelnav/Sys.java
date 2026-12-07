package app.pixelnav;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.util.Log;
import android.view.inputmethod.InputMethodManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import rikka.shizuku.ShizukuBinderWrapper;
import rikka.shizuku.SystemServiceHelper;

/** Hidden system service wrappers via Shizuku for Recents, Quick Switch, Assistant, and IME picker. */
final class Sys {
    static final String PIXEL_RECENTS_PKG = "app.pixelrecents";
    static final String PIXEL_RECENTS_ACT = "app.pixelrecents.RecentsActivity";
    static final String EXTRA_FROM_HOME = "from_home";

    private static final int ACTIVITY_TYPE_STANDARD = 1;
    private static final int ACTIVITY_TYPE_UNDEFINED = 0;
    private static final int RECENT_IGNORE_UNAVAILABLE = 0x0002;
    /** VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE / long-press home invocation. */
    private static final int SHOW_SOURCE_ASSIST_GESTURE = 4;
    /** AssistManager.INVOCATION_TYPE_HOME_BUTTON_LONG_PRESS (used by Google Assistant & Circle to Search). */
    private static final int INVOCATION_TYPE_HOME_LONG_PRESS = 5;

    private static Object atm;

    static final class Task {
        int taskId;
        String packageName;
        Intent baseIntent;
    }

    private Sys() {
    }

    private static synchronized Object atm() throws ReflectiveOperationException {
        if (atm == null) {
            IBinder raw = SystemServiceHelper.getSystemService("activity_task");
            atm = Class.forName("android.app.IActivityTaskManager$Stub")
                    .getMethod("asInterface", IBinder.class)
                    .invoke(null, new ShizukuBinderWrapper(raw));
        }
        return atm;
    }

    static synchronized void reset() {
        atm = null;
    }

    private static Method find(Object target, String name, int params) {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(name) && (params < 0 || m.getParameterCount() == params)) {
                return m;
            }
        }
        return null;
    }

    private static Field findField(Class<?> c, String name) {
        for (; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static int intField(Object o, String name, int def) {
        try {
            Field f = findField(o.getClass(), name);
            return f == null ? def : f.getInt(o);
        } catch (ReflectiveOperationException e) {
            return def;
        }
    }

    private static Object objField(Object o, String name) {
        try {
            Field f = findField(o.getClass(), name);
            return f == null ? null : f.get(o);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    /** Starts an activity as com.android.shell so task-level custom animations work. */
    static boolean startAsShell(Intent intent, Bundle options) {
        if (!Shell.ready()) {
            return false;
        }
        try {
            Object a = atm();
            Method m = find(a, "startActivity", 11);
            if (m == null) {
                return false;
            }
            int res = (int) m.invoke(a, null, "com.android.shell", null, intent, null, null, null, 0, 0, null, options);
            if (res < 0) {
                Log.w(Shell.TAG, "startAsShell " + intent.getComponent() + " -> " + res);
            }
            return res >= 0;
        } catch (Throwable t) {
            Log.w(Shell.TAG, "startAsShell failed", t);
            reset();
            return false;
        }
    }

    /** Opens PixelRecents the exact same way its own KeyService does (instant task transition). */
    static void openPixelRecents(Context ctx, boolean fromHome) {
        Intent i = new Intent()
                .setComponent(new ComponentName(PIXEL_RECENTS_PKG, PIXEL_RECENTS_ACT))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(EXTRA_FROM_HOME, fromHome);
        Bundle opts = App.taskAnim(ctx, R.anim.recents_enter, R.anim.stay);
        if (startAsShell(i, opts)) {
            return;
        }
        try {
            ctx.startActivity(i);
        } catch (Throwable t) {
            Log.w(Shell.TAG, "fallback openPixelRecents failed", t);
        }
    }

    /**
     * Double-press Recents quick switch: jumps to the previous app (or most recent app if opened from home),
     * matching PixelRecents' own RecentsActivity.quickSwitch().
     */
    static boolean quickSwitch(Context ctx, boolean openedFromHome) {
        if (!Shell.ready()) {
            return false;
        }
        try {
            List<Task> tasks = recentTasks(Process.myUid() / 100000);
            if (tasks.isEmpty()) {
                return false;
            }
            int idx = openedFromHome ? 0 : 1;
            Task target = idx < tasks.size() ? tasks.get(idx) : tasks.get(0);
            Bundle opts = App.taskAnim(ctx, android.R.anim.fade_in, R.anim.recents_exit);
            Object a = atm();
            Method m = find(a, "startActivityFromRecents", 2);
            if (m == null) {
                return false;
            }
            int res = (int) m.invoke(a, target.taskId, opts);
            Log.i(Shell.TAG, "quickSwitch -> task " + target.taskId + " (" + target.packageName + ") res=" + res);
            if (res >= 0) {
                return true;
            }
            if (target.baseIntent != null) {
                Intent fallback = new Intent(target.baseIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                return startAsShell(fallback, opts);
            }
        } catch (Throwable t) {
            Log.w(Shell.TAG, "quickSwitch failed", t);
            reset();
        }
        return false;
    }

    private static List<Task> recentTasks(int userId) throws ReflectiveOperationException {
        Object a = atm();
        Method m = find(a, "getRecentTasks", 3);
        Object slice = m.invoke(a, 15, RECENT_IGNORE_UNAVAILABLE, userId);
        @SuppressWarnings("unchecked")
        List<Object> infos = (List<Object>) slice.getClass().getMethod("getList").invoke(slice);
        List<Task> out = new ArrayList<>();
        for (Object info : infos) {
            int type = intField(info, "topActivityType", ACTIVITY_TYPE_UNDEFINED);
            if (type != ACTIVITY_TYPE_STANDARD && type != ACTIVITY_TYPE_UNDEFINED) {
                continue;
            }
            Intent base = (Intent) objField(info, "baseIntent");
            ComponentName top = (ComponentName) objField(info, "topActivity");
            ComponentName baseActivity = (ComponentName) objField(info, "baseActivity");
            ComponentName comp = top != null ? top : baseActivity != null ? baseActivity
                    : base != null ? base.getComponent() : null;
            if (comp == null || comp.getPackageName().equals(PIXEL_RECENTS_PKG)) {
                continue;
            }
            if (base != null && base.hasCategory(Intent.CATEGORY_HOME)) {
                continue;
            }
            Task t = new Task();
            t.taskId = intField(info, "taskId", -1);
            t.packageName = baseActivity != null ? baseActivity.getPackageName() : comp.getPackageName();
            t.baseIntent = base;
            if (t.taskId >= 0) {
                out.add(t);
            }
        }
        return out;
    }

    /** Shows the system IME picker, just like Pixel's bottom-right keyboard switcher button. */
    static void showInputMethodPicker(Context ctx) {
        if (Shell.ready()) {
            try {
                IBinder raw = SystemServiceHelper.getSystemService("input_method");
                Object imm = Class.forName("com.android.internal.view.IInputMethodManager$Stub")
                        .getMethod("asInterface", IBinder.class)
                        .invoke(null, new ShizukuBinderWrapper(raw));
                Method click = find(imm, "onImeSwitchButtonClickFromSystem", 1);
                if (click != null) {
                    click.invoke(imm, 0);
                    Log.i(Shell.TAG, "IME picker opened via onImeSwitchButtonClickFromSystem");
                    return;
                }
                Method picker = find(imm, "showInputMethodPickerFromSystem", 2);
                if (picker != null) {
                    picker.invoke(imm, 0, 0);
                    Log.i(Shell.TAG, "IME picker opened via showInputMethodPickerFromSystem");
                    return;
                }
            } catch (Throwable t) {
                Log.w(Shell.TAG, "Shizuku IME picker failed, trying public API", t);
            }
        }
        try {
            InputMethodManager imm = ctx.getSystemService(InputMethodManager.class);
            if (imm != null) {
                imm.showInputMethodPicker();
            }
        } catch (Throwable t) {
            Log.w(Shell.TAG, "public showInputMethodPicker failed", t);
        }
    }

    /** Launches the system Assistant / Gemini overlay on long-press Home via KEYCODE_ASSIST. */
    static void startAssist(Context ctx) {
        if (Shell.ready()) {
            if (injectKey(android.view.KeyEvent.KEYCODE_ASSIST)) {
                Log.i(Shell.TAG, "startAssist via IInputManager KEYCODE_ASSIST");
                return;
            }
            if (Shell.exec("input keyevent 219") != null) {
                Log.i(Shell.TAG, "startAssist via shell input keyevent 219");
                return;
            }
        }
        // Fallback: direct ACTION_ASSIST to the configured assistant package so no chooser pops up.
        try {
            Intent assist = new Intent(Intent.ACTION_ASSIST).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            String configured = android.provider.Settings.Secure.getString(ctx.getContentResolver(), "assistant");
            if (configured != null && configured.contains("/")) {
                assist.setPackage(configured.substring(0, configured.indexOf('/')));
            }
            if (!startAsShell(assist, null)) {
                ctx.startActivity(assist);
            }
        } catch (Throwable t) {
            Log.w(Shell.TAG, "ACTION_ASSIST fallback failed", t);
        }
    }

    private static boolean injectKey(int keyCode) {
        try {
            IBinder raw = SystemServiceHelper.getSystemService("input");
            if (raw == null) {
                return false;
            }
            Object im = Class.forName("android.hardware.input.IInputManager$Stub")
                    .getMethod("asInterface", IBinder.class)
                    .invoke(null, new ShizukuBinderWrapper(raw));
            Method inject = find(im, "injectInputEvent", 2);
            if (inject == null) {
                return false;
            }
            long now = android.os.SystemClock.uptimeMillis();
            android.view.KeyEvent down = new android.view.KeyEvent(now, now,
                    android.view.KeyEvent.ACTION_DOWN, keyCode, 0);
            android.view.KeyEvent up = new android.view.KeyEvent(now, now + 10,
                    android.view.KeyEvent.ACTION_UP, keyCode, 0);
            boolean ok1 = Boolean.TRUE.equals(inject.invoke(im, down, 0));
            boolean ok2 = Boolean.TRUE.equals(inject.invoke(im, up, 0));
            return ok1 && ok2;
        } catch (Throwable t) {
            Log.w(Shell.TAG, "injectKey(" + keyCode + ") failed", t);
            return false;
        }
    }
}
