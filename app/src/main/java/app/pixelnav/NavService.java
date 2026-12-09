package app.pixelnav;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.List;

import rikka.shizuku.Shizuku;

/**
 * Accessibility service that owns the Pixel Nav overlay, hides ColorOS's own 3-button icons via
 * Shizuku while active (auto-clearing if this process dies), and wires Back/Home/Recents/IME.
 */
public class NavService extends AccessibilityService {
    static volatile NavService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private NavBar navBar;
    private LumaSampler sampler;
    private KeyguardManager km;
    private DisplayManager dm;

    private volatile String foregroundPackage = "";
    private volatile String homePackage = "";
    private volatile boolean recentsFromHome;
    private volatile long lastRecentsOpenMs;
    private volatile long suppressImeUntilMs;
    private volatile long homeHintUntilMs;
    private boolean screenOn = true;
    private boolean lastLocked;
    private Boolean homeDarkIcons;
    private final Runnable learnHomeRunnable = () -> {
        if (navBar != null && !navBar.isImeVisible()
                && !homePackage.isEmpty() && homePackage.equals(foregroundPackage)) {
            boolean dark = navBar.isDarkIcons();
            if (!Boolean.valueOf(dark).equals(homeDarkIcons)) {
                homeDarkIcons = dark;
                prefs(this).edit().putBoolean("home_dark_v2", dark).apply();
                Log.i(Shell.TAG, "learned home_dark_v2=" + dark);
            }
        }
    };

    private final Shizuku.OnBinderReceivedListener onShizuku = () -> main.post(this::applyState);

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {
        }

        @Override
        public void onDisplayRemoved(int displayId) {
        }

        @Override
        public void onDisplayChanged(int displayId) {
            if (displayId == Display.DEFAULT_DISPLAY && navBar != null) {
                navBar.refreshGeometry();
            }
        }
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                screenOn = false;
                if (sampler != null) {
                    sampler.pause();
                }
            } else if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)) {
                screenOn = true;
                homeHintUntilMs = 0L;
                applyState();
                if (sampler != null) {
                    sampler.onScreenMayHaveChanged();
                }
                main.postDelayed(() -> {
                    applyState();
                    if (sampler != null) {
                        sampler.onScreenMayHaveChanged();
                    }
                }, 250);
            }
        }
    };

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("pixelnav", Context.MODE_PRIVATE);
    }

    static boolean isEnabled(Context c) {
        return prefs(c).getBoolean("enabled", true);
    }

    @Override
    protected void onServiceConnected() {
        instance = this;
        km = getSystemService(KeyguardManager.class);
        dm = getSystemService(DisplayManager.class);
        refreshHomePackage();
        try {
            android.view.accessibility.AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && root.getPackageName() != null) {
                foregroundPackage = root.getPackageName().toString();
            }
        } catch (Throwable ignored) {
        }
        if (prefs(this).contains("home_dark_v2")) {
            homeDarkIcons = prefs(this).getBoolean("home_dark_v2", false);
        }

        sampler = new LumaSampler(this, (luma, source) -> {
            if (navBar == null) {
                return;
            }
            // Brief 140ms guard only right after Lawnchair gains focus so the final closing frame
            // of the outgoing white app doesn't bounce Home's white icons back to dark.
            if (SystemClock.uptimeMillis() < homeHintUntilMs) {
                return;
            }
            boolean prevDark = navBar.isDarkIcons();
            navBar.onLuma(luma, "fastcap".equals(source));
            if (navBar.isDarkIcons() != prevDark) {
                Log.d(Shell.TAG, "tint changed via " + source);
            }
        });

        navBar = new NavBar(this, new NavBar.Callbacks() {
            @Override
            public void onBackTap() {
                performBack();
            }

            @Override
            public void onHomeTap() {
                performHome();
            }

            @Override
            public void onHomeLongPress() {
                performHomeLongPress();
            }

            @Override
            public void onRecentsTap() {
                performRecents();
            }

            @Override
            public void onImeSwitcherTap() {
                Shell.background(() -> Sys.showInputMethodPicker(NavService.this));
            }

            @Override
            public void onNavRegionChanged(Rect screenRect) {
                if (sampler != null && navBar != null && navBar.isBarShowing() && screenOn) {
                    sampler.updateRegion(screenRect);
                }
            }

            @Override
            public void onInsetsStateChanged(boolean navVisible, boolean imeVisible) {
                if (imeVisible && navBar != null && sampler != null) {
                    // Sample the keyboard's exact nav bar background RGB right away (20ms fastcap)
                    // and once more at 120ms after slide-in completes.
                    Runnable sampleIme = () -> {
                        if (navBar != null && navBar.isImeVisible() && sampler != null) {
                            sampler.sampleBarColor(navBar.getScreenRect(), (rgb, lum) -> {
                                if (navBar != null && navBar.isImeVisible()) {
                                    navBar.setImeCoverColor(rgb);
                                    navBar.onLuma(lum);
                                }
                            });
                        }
                    };
                    sampleIme.run();
                    main.postDelayed(sampleIme, 120);
                }
                if (sampler != null && screenOn) {
                    if (navVisible && isEnabled(NavService.this) && !isLocked()) {
                        sampler.setStopLayer(navBar.getSurfaceControl());
                        sampler.start(navBar.getScreenRect());
                        sampler.onScreenMayHaveChanged();
                    } else if (!navVisible) {
                        sampler.pause();
                    }
                }
            }

            @Override
            public void onSurfaceControlReady(android.view.SurfaceControl sc) {
                if (sampler != null) {
                    sampler.setStopLayer(sc);
                }
            }

            @Override
            public void onOutsideTouch() {
                if (sampler != null) {
                    sampler.onScreenMayHaveChanged();
                }
            }
        });
        navBar.start();

        if (dm != null) {
            dm.registerDisplayListener(displayListener, main);
        }
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenReceiver, f, Context.RECEIVER_EXPORTED);

        try {
            Shizuku.addBinderReceivedListenerSticky(onShizuku);
        } catch (Throwable t) {
            Log.w(Shell.TAG, "shizuku listener failed", t);
        }

        applyState();
        Log.i(Shell.TAG, "NavService connected, enabled=" + isEnabled(this));
    }

    private boolean isLocked() {
        return km != null && km.isKeyguardLocked();
    }

    private void refreshHomePackage() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = getPackageManager().resolveActivity(home, 0);
            homePackage = ri != null && ri.activityInfo != null ? ri.activityInfo.packageName : "";
        } catch (Throwable ignored) {
        }
    }

    /** Applies the user's on/off switch and lock-screen state to both the overlay and ColorOS flags. */
    void applyState() {
        boolean on = isEnabled(this);
        boolean locked = isLocked();
        lastLocked = locked;
        SharedPreferences p = prefs(this);
        boolean longPressHome = p.getBoolean("long_press_home", true);
        boolean haptics = p.getBoolean("haptics", true);
        boolean imeSwitcher = p.getBoolean("ime_switcher", true);

        if (navBar != null) {
            navBar.setOptions(on, locked, longPressHome, haptics, imeSwitcher);
        }

        // Keep ColorOS's own 3-button icons suppressed continuously while enabled (even across
        // lock/unlock) so SystemUI dropping its keyguard disable record on unlock never flashes them.
        Shell.background(() -> Shell.hideSystemNavButtons(on));

        if (sampler != null) {
            if (on && !locked && screenOn && navBar != null && navBar.isBarShowing()) {
                sampler.setStopLayer(navBar.getSurfaceControl());
                sampler.start(navBar.getScreenRect());
            } else {
                sampler.pause();
            }
        }
    }

    void performBack() {
        Log.d(Shell.TAG, "tap BACK");
        homeHintUntilMs = 0L;
        if (navBar != null && navBar.isImeVisible()) {
            suppressImeUntilMs = SystemClock.uptimeMillis() + 350;
            navBar.clearImeCoverNow();
            navBar.setImeVisible(false);
        }
        boolean ok = performGlobalAction(GLOBAL_ACTION_BACK);
        if (!ok) {
            Log.w(Shell.TAG, "GLOBAL_ACTION_BACK returned false");
        }
        if (sampler != null) {
            sampler.onScreenMayHaveChanged();
        }
    }

    void performHome() {
        Log.d(Shell.TAG, "tap HOME");
        main.removeCallbacks(learnHomeRunnable);
        main.postDelayed(learnHomeRunnable, 650L);
        if (navBar != null) {
            if (navBar.isImeVisible()) {
                suppressImeUntilMs = SystemClock.uptimeMillis() + 400;
            }
            navBar.clearImeCoverNow();
            if (navBar.isImeVisible()) {
                navBar.setImeVisible(false);
            }
        }
        Shell.closeSystemDialogs("homekey");
        boolean ok = performGlobalAction(GLOBAL_ACTION_HOME);
        if (!ok) {
            Log.w(Shell.TAG, "GLOBAL_ACTION_HOME returned false, falling back to HOME intent");
            Intent home = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(home);
        }
        if (sampler != null) {
            sampler.onScreenMayHaveChanged();
        }
    }

    void performHomeLongPress() {
        Log.i(Shell.TAG, "long-press HOME -> Assist");
        Shell.background(() -> Sys.startAssist(NavService.this));
    }

    void performRecents() {
        long now = SystemClock.uptimeMillis();
        boolean recentsOpen = Sys.PIXEL_RECENTS_PKG.equals(foregroundPackage)
                || (now - lastRecentsOpenMs < 550 && lastRecentsOpenMs > 0);
        Log.d(Shell.TAG, "tap RECENTS (open=" + recentsOpen + ", fg=" + foregroundPackage + ")");
        if (navBar != null) {
            if (navBar.isImeVisible()) {
                suppressImeUntilMs = SystemClock.uptimeMillis() + 400;
            }
            navBar.clearImeCoverNow();
            if (navBar.isImeVisible()) {
                navBar.setImeVisible(false);
            }
        }
        Shell.closeSystemDialogs("recentapps");

        if (recentsOpen) {
            lastRecentsOpenMs = 0;
            boolean fromHome = recentsFromHome;
            Shell.background(() -> Sys.quickSwitch(NavService.this, fromHome));
            if (sampler != null) {
                sampler.onScreenMayHaveChanged();
            }
            return;
        }

        // Let fastcap adapt once PixelRecents actually draws its dark scrim rather than snapping
        // to white early while the outgoing light app is still visible (which causes a double flicker).
        refreshHomePackage();
        boolean fromHome = !homePackage.isEmpty() && homePackage.equals(foregroundPackage);
        recentsFromHome = fromHome;
        lastRecentsOpenMs = now;
        Shell.background(() -> Sys.openPixelRecents(NavService.this, fromHome));
        if (sampler != null) {
            sampler.onScreenMayHaveChanged();
        }
    }

    String statusSummary() {
        float luma = sampler != null ? sampler.lastLuma() : -1f;
        String src = sampler != null ? sampler.activeSource() : "none";
        return "enabled=" + isEnabled(this)
                + " locked=" + isLocked()
                + " systemHidden=" + Shell.isNavButtonsHidden()
                + " barShowing=" + (navBar != null && navBar.isBarShowing())
                + " navVis=" + (navBar != null && navBar.isNavSystemVisible())
                + " ime=" + (navBar != null && navBar.isImeVisible())
                + " darkIcons=" + (navBar != null && navBar.isDarkIcons())
                + " luma=" + (luma < 0 ? "n/a" : String.format(java.util.Locale.US, "%.2f", luma))
                + " (" + src + ")"
                + " fg=" + foregroundPackage;
    }

    void dumpWindowsToLog() {
        try {
            android.view.WindowManager wm = getSystemService(android.view.WindowManager.class);
            android.view.WindowInsets wi = wm.getCurrentWindowMetrics().getWindowInsets();
            Log.i(Shell.TAG, "WindowMetrics: navVis=" + wi.isVisible(android.view.WindowInsets.Type.navigationBars())
                    + " statusVis=" + wi.isVisible(android.view.WindowInsets.Type.statusBars())
                    + " imeVis=" + wi.isVisible(android.view.WindowInsets.Type.ime())
                    + " navIn=" + wi.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.navigationBars()));
            List<AccessibilityWindowInfo> wins = getWindows();
            StringBuilder sb = new StringBuilder("Windows(").append(wins.size()).append("): ");
            Rect r = new Rect();
            for (AccessibilityWindowInfo w : wins) {
                w.getBoundsInScreen(r);
                sb.append("[t=").append(w.getType())
                        .append(" title=").append(w.getTitle())
                        .append(" b=").append(r.toShortString())
                        .append("] ");
            }
            Log.i(Shell.TAG, sb.toString());
        } catch (Throwable t) {
            Log.w(Shell.TAG, "dumpWindowsToLog failed", t);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (navBar != null) {
            navBar.refreshGeometry();
        }
        if (sampler != null) {
            sampler.onScreenMayHaveChanged();
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        int type = e.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence pkg = e.getPackageName();
            if (pkg != null) {
                String p = pkg.toString();
                if (!p.equals("com.android.systemui") && !p.equals(getPackageName())
                        && !p.equals("app.pixelshade") && !p.equals("app.pixelvolume")
                        && !p.equals("moe.shizuku.privileged.api")) {
                    foregroundPackage = p;
                    // When Lawnchair's Home screen (not its App Drawer) gains focus, apply its known
                    // wallpaper tint immediately so returning from a white app has near-zero lag.
                    CharSequence title = e.getText().isEmpty() ? null : e.getText().get(0);
                    boolean isAppDrawer = title != null && title.toString().toLowerCase(java.util.Locale.ROOT).contains("app");
                    if (!homePackage.isEmpty() && homePackage.equals(p) && !isAppDrawer
                            && homeDarkIcons != null && navBar != null && !navBar.isImeVisible()) {
                        homeHintUntilMs = SystemClock.uptimeMillis() + 140L;
                        navBar.setDarkIconsHint(homeDarkIcons);
                    } else {
                        homeHintUntilMs = 0L;
                    }
                }
            }
            if (navBar != null) {
                applyLockCheck();
                scheduleInspectWindows();
            }
            if (sampler != null) {
                sampler.onScreenMayHaveChanged();
            }
        } else if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (navBar != null) {
                applyLockCheck();
                scheduleInspectWindows();
            }
            if (sampler != null) {
                sampler.onScreenMayHaveChanged();
            }
        }
    }

    private boolean inspectScheduled;
    private final Runnable inspectRunnable = () -> {
        inspectScheduled = false;
        inspectWindows();
    };

    private void scheduleInspectWindows() {
        if (!inspectScheduled) {
            inspectScheduled = true;
            main.postDelayed(inspectRunnable, 16);
        }
    }

    private void applyLockCheck() {
        boolean locked = isLocked();
        boolean shouldHide = isEnabled(this);
        if (locked != lastLocked || shouldHide != Shell.isNavButtonsHidden()) {
            applyState();
        }
    }

    /**
     * Checks interactive accessibility windows for IME presence and display WindowMetrics for
     * system navigation bar visibility (hiding our overlay cleanly in immersive/fullscreen apps).
     */
    private void inspectWindows() {
        if (navBar == null) {
            return;
        }
        try {
            List<AccessibilityWindowInfo> wins = getWindows();
            boolean ime = false;
            for (AccessibilityWindowInfo w : wins) {
                int t = w.getType();
                if (t == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    ime = true;
                    break;
                }
                // SystemUI's back-only "Navigation bar" window appears the instant ColorOS unhides
                // its hollow ▽ for the keyboard, slightly before TYPE_INPUT_METHOD finishes attaching.
                if (t == AccessibilityWindowInfo.TYPE_SYSTEM) {
                    CharSequence title = w.getTitle();
                    if (title != null && "Navigation bar".contentEquals(title)) {
                        ime = true;
                        break;
                    }
                }
            }
            android.view.WindowManager wm = getSystemService(android.view.WindowManager.class);
            if (wm != null) {
                android.view.WindowInsets wi = wm.getCurrentWindowMetrics().getWindowInsets();
                if (wi.isVisible(android.view.WindowInsets.Type.ime())) {
                    ime = true;
                }
                navBar.setNavSystemVisible(wi.isVisible(android.view.WindowInsets.Type.navigationBars()));
            }
            if (ime && SystemClock.uptimeMillis() < suppressImeUntilMs) {
                ime = false;
            }
            navBar.setImeVisible(ime);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        teardown();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        teardown();
        super.onDestroy();
    }

    private void teardown() {
        try {
            Shizuku.removeBinderReceivedListener(onShizuku);
        } catch (Throwable ignored) {
        }
        try {
            unregisterReceiver(screenReceiver);
        } catch (Throwable ignored) {
        }
        if (dm != null) {
            try {
                dm.unregisterDisplayListener(displayListener);
            } catch (Throwable ignored) {
            }
        }
        if (sampler != null) {
            sampler.stop();
            sampler = null;
        }
        if (navBar != null) {
            navBar.destroy();
            navBar = null;
        }
        Shell.background(() -> Shell.hideSystemNavButtons(false));
        instance = null;
        Log.i(Shell.TAG, "NavService torn down");
    }
}
