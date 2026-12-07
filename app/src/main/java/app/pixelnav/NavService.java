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
    private volatile String visualPackage = "";
    private volatile String homePackage = "";
    private volatile boolean recentsFromHome;
    private volatile long lastRecentsOpenMs;
    private volatile long lastVisualChangeMs;
    private volatile long suppressImeUntilMs;
    private volatile boolean appliedHintForVisual;
    private boolean screenOn = true;
    /** Learned per-(package, nightMode) light/dark icon tint for 0ms instant switching on app changes. */
    private final java.util.Map<String, Boolean> darkCache = new java.util.HashMap<>();
    /** Guarantees NavBar always reconciles with the latest real pixel luma after any transition guard. */
    private final Runnable reconcileTintRunnable = () -> {
        appliedHintForVisual = false;
        if (navBar != null && sampler != null) {
            float luma = sampler.lastLuma();
            if (luma >= 0f) {
                navBar.onLuma(luma);
            }
        }
    };
    private final Runnable commitCacheRunnable = () -> {
        if (navBar == null) {
            return;
        }
        String key = cacheKey(navBar.isImeVisible() ? "ime" : visualPackage);
        if (key != null) {
            boolean dark = navBar.isDarkIcons();
            darkCache.put(key, dark);
            prefs(this).edit().putBoolean("cache_" + key, dark).apply();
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
                appliedHintForVisual = false;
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
        loadDarkCache();

        sampler = new LumaSampler(this, (luma, source) -> {
            if (navBar == null) {
                return;
            }
            long sinceChange = SystemClock.uptimeMillis() - lastVisualChangeMs;
            // When we already applied a known cached tint for the destination app, ignore samples
            // during the 0.5x window transition (~160ms) so the outgoing app doesn't bounce the tint,
            // and schedule a guaranteed reconcile right after so tint can NEVER get stuck.
            if (appliedHintForVisual && sinceChange < 160) {
                main.removeCallbacks(reconcileTintRunnable);
                main.postDelayed(reconcileTintRunnable, Math.max(10L, 165L - sinceChange));
                return;
            }
            main.removeCallbacks(reconcileTintRunnable);
            boolean prevDark = navBar.isDarkIcons();
            navBar.onLuma(luma);
            if (navBar.isDarkIcons() != prevDark) {
                Log.d(Shell.TAG, "tint changed via " + source + " (sinceChange=" + sinceChange + "ms)");
            }
            // Commit the settled light/dark tint to cache (debounced so fast samples still get remembered).
            main.removeCallbacks(commitCacheRunnable);
            main.postDelayed(commitCacheRunnable, sinceChange >= 180 ? 0 : 220);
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
                if (imeVisible && navBar != null) {
                    applyCachedTintFor("ime");
                } else if (!imeVisible && navBar != null) {
                    applyCachedTintFor(visualPackage);
                }
                if (imeVisible && navBar != null && sampler != null) {
                    // Sample the keyboard's exact nav bar background RGB right away (20ms fastcap)
                    // and once more at 120ms after slide-in completes.
                    Runnable sampleIme = () -> {
                        if (navBar != null && navBar.isImeVisible() && sampler != null) {
                            sampler.sampleBarColor(navBar.getScreenRect(), (rgb, lum) -> {
                                if (navBar != null && navBar.isImeVisible()) {
                                    navBar.setImeCoverColor(rgb);
                                    navBar.onLuma(lum);
                                    String key = cacheKey("ime");
                                    if (key != null) {
                                        darkCache.put(key, navBar.isDarkIcons());
                                    }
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
        SharedPreferences p = prefs(this);
        boolean longPressHome = p.getBoolean("long_press_home", true);
        boolean haptics = p.getBoolean("haptics", true);
        boolean imeSwitcher = p.getBoolean("ime_switcher", true);

        if (navBar != null) {
            navBar.setOptions(on, locked, longPressHome, haptics, imeSwitcher);
        }

        boolean wantHideSystem = on && !locked;
        Shell.background(() -> Shell.hideSystemNavButtons(wantHideSystem));

        if (sampler != null) {
            if (wantHideSystem && screenOn && navBar != null && navBar.isBarShowing()) {
                sampler.setStopLayer(navBar.getSurfaceControl());
                sampler.start(navBar.getScreenRect());
            } else {
                sampler.pause();
            }
        }
    }

    void performBack() {
        Log.d(Shell.TAG, "tap BACK");
        appliedHintForVisual = false;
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

        // PixelRecents is always a dark scrim; switch to white icons immediately.
        onVisualPackageChanged(Sys.PIXEL_RECENTS_PKG, Boolean.FALSE);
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
                }
                if (!p.equals("app.pixelvolume")) {
                    onVisualPackageChanged(p, null);
                }
            }
            if (navBar != null) {
                applyLockCheck();
                inspectWindows();
            }
            if (sampler != null) {
                sampler.onScreenMayHaveChanged();
            }
        } else if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // Overlays (PixelShade, PixelPower, dialogs) change windows without TYPE_WINDOW_STATE_CHANGED;
            // allow fastcap to update immediately if no recent app-switch hint is in flight.
            if (SystemClock.uptimeMillis() - lastVisualChangeMs >= 160) {
                appliedHintForVisual = false;
            }
            inspectWindows();
            if (sampler != null) {
                sampler.onScreenMayHaveChanged();
            }
        }
    }

    private void loadDarkCache() {
        try {
            for (java.util.Map.Entry<String, ?> e : prefs(this).getAll().entrySet()) {
                if (e.getKey().startsWith("cache_") && e.getValue() instanceof Boolean) {
                    darkCache.put(e.getKey().substring(6), (Boolean) e.getValue());
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private String cacheKey(String pkg) {
        if (pkg == null || pkg.isEmpty()
                || "app.pixelshade".equals(pkg)
                || "com.android.systemui".equals(pkg)) {
            return null;
        }
        int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return pkg + ":" + (night == Configuration.UI_MODE_NIGHT_YES ? "d" : "l");
    }

    private void onVisualPackageChanged(String pkg, Boolean explicitDark) {
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        boolean changed = !pkg.equals(visualPackage);
        visualPackage = pkg;
        if (changed || explicitDark != null) {
            lastVisualChangeMs = SystemClock.uptimeMillis();
        }
        if (navBar == null || navBar.isImeVisible()) {
            appliedHintForVisual = false;
            return;
        }
        if (explicitDark != null) {
            appliedHintForVisual = true;
            navBar.setDarkIconsHint(explicitDark);
            main.removeCallbacks(reconcileTintRunnable);
            main.postDelayed(reconcileTintRunnable, 170);
            return;
        }
        Boolean cached = darkCache.get(cacheKey(pkg));
        if (cached != null) {
            appliedHintForVisual = true;
            navBar.setDarkIconsHint(cached);
            main.removeCallbacks(reconcileTintRunnable);
            main.postDelayed(reconcileTintRunnable, 170);
        } else {
            appliedHintForVisual = false;
        }
    }

    private void applyCachedTintFor(String pkg) {
        if (navBar == null || pkg == null || pkg.isEmpty()) {
            return;
        }
        Boolean cached = darkCache.get(cacheKey(pkg));
        if (cached != null) {
            lastVisualChangeMs = SystemClock.uptimeMillis();
            appliedHintForVisual = true;
            navBar.setDarkIconsHint(cached);
        }
    }

    private void applyLockCheck() {
        boolean locked = isLocked();
        boolean shouldHide = isEnabled(this) && !locked;
        if (shouldHide != Shell.isNavButtonsHidden()) {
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
