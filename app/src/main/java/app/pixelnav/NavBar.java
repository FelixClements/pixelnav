package app.pixelnav;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

/**
 * Draws the Pixel 3-button navigation bar in a TYPE_ACCESSIBILITY_OVERLAY window over the
 * system nav bar slot. Tracks rotation (portrait + landscape), system nav bar visibility
 * (hides in fullscreen/immersive apps and lock screen), IME state (rotates Back to ▼ and
 * reveals the keyboard switcher), and smooth light/dark icon tinting.
 */
final class NavBar {
    interface Callbacks {
        void onBackTap();
        void onHomeTap();
        void onHomeLongPress();
        void onRecentsTap();
        void onImeSwitcherTap();
        void onNavRegionChanged(Rect screenRect);
        void onInsetsStateChanged(boolean navVisible, boolean imeVisible);
        void onSurfaceControlReady(android.view.SurfaceControl sc);
        void onOutsideTouch();
    }

    private static final PathInterpolator FAST_OUT_SLOW_IN = new PathInterpolator(0.4f, 0f, 0.2f, 1f);
    /** Solid hysteresis around 0.50 so mid-grey scrolling content doesn't flicker. */
    private static final float LUMA_TO_DARK_ICONS = 0.55f;
    private static final float LUMA_TO_LIGHT_ICONS = 0.45f;

    private final Context ctx;
    private final WindowManager wm;
    private final Callbacks cb;
    private final float density;

    /** Always-visible 1x1 non-touchable probe so WindowInsets updates never pause when the bar is hidden. */
    private View insetsProbe;
    private boolean probeAdded;

    private FrameLayout root;
    private WindowManager.LayoutParams lp;
    private boolean barAdded;

    private NavButton backBtn;
    private NavButton homeBtn;
    private NavButton recentsBtn;
    private NavButton imeBtn;

    private boolean enabled;
    private boolean locked;
    private boolean navSystemVisible = true;
    private boolean imeVisible;
    private boolean showImeSwitcherPref = true;
    private boolean longPressHomePref = true;
    private boolean hapticsPref = true;

    private int rotation = Surface.ROTATION_0;
    private int barThicknessPx;
    private final Rect currentScreenRect = new Rect();

    private boolean darkIcons;
    private boolean hasLumaSample;
    private float darkIntensity;
    private ValueAnimator darkAnim;
    private int imeCoverColor = android.graphics.Color.TRANSPARENT;
    private int lastKnownImeLightRgb = 0xFFEEF1F6;
    private int lastKnownImeDarkRgb = 0xFF1C1B1F;

    NavBar(Context ctx, Callbacks cb) {
        this.ctx = ctx;
        this.wm = ctx.getSystemService(WindowManager.class);
        this.cb = cb;
        this.density = ctx.getResources().getDisplayMetrics().density;
        this.barThicknessPx = dp(50);
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    void start() {
        addInsetsProbe();
        addBarWindow();
        refreshGeometry();
    }

    void destroy() {
        if (darkAnim != null) {
            darkAnim.cancel();
            darkAnim = null;
        }
        if (barAdded && root != null) {
            try {
                wm.removeView(root);
            } catch (Throwable ignored) {
            }
            barAdded = false;
            root = null;
        }
        if (probeAdded && insetsProbe != null) {
            try {
                wm.removeView(insetsProbe);
            } catch (Throwable ignored) {
            }
            probeAdded = false;
            insetsProbe = null;
        }
    }

    void setOptions(boolean enabled, boolean locked, boolean longPressHome, boolean haptics, boolean showImeSwitcher) {
        this.enabled = enabled;
        this.locked = locked;
        this.longPressHomePref = longPressHome;
        this.hapticsPref = haptics;
        this.showImeSwitcherPref = showImeSwitcher;
        applyButtonPrefs();
        updateVisibility();
    }

    void setImeVisible(boolean visible) {
        if (this.imeVisible != visible) {
            this.imeVisible = visible;
            Log.i(Shell.TAG, "ime visible=" + visible);
            if (!visible) {
                setImeCoverColor(android.graphics.Color.TRANSPARENT);
            } else if (imeCoverColor == android.graphics.Color.TRANSPARENT) {
                boolean night = (ctx.getResources().getConfiguration().uiMode
                        & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                        == android.content.res.Configuration.UI_MODE_NIGHT_YES;
                setImeCoverColor(night ? lastKnownImeDarkRgb : lastKnownImeLightRgb);
            }
            updateImeUi(true);
            cb.onInsetsStateChanged(navSystemVisible, imeVisible);
        }
    }

    /** Immediately clears the IME cover when leaving via Home/Recents so nothing floats over the transition. */
    void clearImeCoverNow() {
        if (backBtn != null) {
            imeCoverColor = android.graphics.Color.TRANSPARENT;
            backBtn.setImeCoverColor(android.graphics.Color.TRANSPARENT);
        }
    }

    void setImeCoverColor(int color) {
        imeCoverColor = color;
        if (color != android.graphics.Color.TRANSPARENT) {
            boolean night = (ctx.getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                    == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            if (night) {
                lastKnownImeDarkRgb = color;
            } else {
                lastKnownImeLightRgb = color;
            }
        }
        if (backBtn != null) {
            backBtn.setImeCoverColor(imeVisible ? imeCoverColor : android.graphics.Color.TRANSPARENT);
        }
    }

    void setNavSystemVisible(boolean visible) {
        if (this.navSystemVisible != visible) {
            this.navSystemVisible = visible;
            Log.i(Shell.TAG, "navSystemVisible=" + visible);
            updateVisibility();
            cb.onInsetsStateChanged(navSystemVisible, imeVisible);
        }
    }

    boolean isBarShowing() {
        return barAdded && root != null && root.getVisibility() == View.VISIBLE;
    }

    boolean isNavSystemVisible() {
        return navSystemVisible;
    }

    boolean isImeVisible() {
        return imeVisible;
    }

    boolean isDarkIcons() {
        return darkIcons;
    }

    Rect getScreenRect() {
        return new Rect(currentScreenRect);
    }

    void setDarkIconsHint(boolean dark) {
        if (!hasLumaSample || dark != darkIcons) {
            Log.d(Shell.TAG, "tint -> dark=" + dark + " (instant hint)");
            darkIcons = dark;
            hasLumaSample = true;
            setDarkIntensityNow(dark ? 1f : 0f);
        }
    }

    void onLuma(float medianLuma) {
        onLuma(medianLuma, false);
    }

    void onLuma(float medianLuma, boolean snap) {
        boolean first = !hasLumaSample;
        boolean nextDark;
        if (first) {
            hasLumaSample = true;
            nextDark = medianLuma >= 0.50f;
        } else if (darkIcons) {
            nextDark = medianLuma > LUMA_TO_LIGHT_ICONS;
        } else {
            nextDark = medianLuma >= LUMA_TO_DARK_ICONS;
        }
        if (first || nextDark != darkIcons) {
            Log.d(Shell.TAG, "tint -> dark=" + nextDark + " (luma=" + String.format(java.util.Locale.US, "%.2f", medianLuma) + ")");
            darkIcons = nextDark;
            if (first) {
                setDarkIntensityNow(nextDark ? 1f : 0f);
            } else {
                animateDarkIntensity(nextDark ? 1f : 0f, snap ? 25 : 45);
            }
        }
    }

    private void setDarkIntensityNow(float target) {
        if (darkAnim != null) {
            darkAnim.cancel();
            darkAnim = null;
        }
        darkIntensity = target;
        applyDarkIntensity();
    }

    private void animateDarkIntensity(float target, long durationMs) {
        if (darkAnim != null) {
            darkAnim.cancel();
        }
        darkAnim = ValueAnimator.ofFloat(darkIntensity, target);
        darkAnim.setDuration(durationMs);
        darkAnim.setInterpolator(FAST_OUT_SLOW_IN);
        darkAnim.addUpdateListener(a -> {
            darkIntensity = (float) a.getAnimatedValue();
            applyDarkIntensity();
        });
        darkAnim.start();
    }

    private void applyDarkIntensity() {
        if (backBtn == null) {
            return;
        }
        backBtn.setDarkIntensity(darkIntensity);
        homeBtn.setDarkIntensity(darkIntensity);
        recentsBtn.setDarkIntensity(darkIntensity);
        imeBtn.setDarkIntensity(darkIntensity);
    }

    private void applyButtonPrefs() {
        if (backBtn == null) {
            return;
        }
        backBtn.setHapticsEnabled(hapticsPref);
        homeBtn.setHapticsEnabled(hapticsPref);
        recentsBtn.setHapticsEnabled(hapticsPref);
        imeBtn.setHapticsEnabled(hapticsPref);
        homeBtn.setOnLongPress(longPressHomePref ? cb::onHomeLongPress : null);
        updateImeUi(false);
    }

    private void addInsetsProbe() {
        if (probeAdded) {
            return;
        }
        insetsProbe = new View(ctx);
        insetsProbe.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets navIn = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars());
            int thick = Math.max(Math.max(navIn.bottom, navIn.right), navIn.left);
            if (thick > 0 && thick != barThicknessPx) {
                barThicknessPx = thick;
                refreshGeometry();
            }
            return insets;
        });
        WindowManager.LayoutParams plp = new WindowManager.LayoutParams(
                1, 1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        plp.gravity = Gravity.BOTTOM | Gravity.LEFT;
        plp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        plp.setFitInsetsTypes(0);
        plp.setTitle("PixelNavInsetsProbe");
        try {
            wm.addView(insetsProbe, plp);
            probeAdded = true;
        } catch (Throwable t) {
            Log.w(Shell.TAG, "insetsProbe add failed", t);
        }
    }

    private void addBarWindow() {
        if (barAdded) {
            return;
        }
        root = new FrameLayout(ctx);
        root.setClipChildren(false);
        root.setClipToPadding(false);
        root.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_OUTSIDE) {
                cb.onOutsideTouch();
            }
            return false;
        });

        backBtn = new NavButton(ctx, NavButton.Kind.BACK);
        backBtn.setContentDescription("Back");
        backBtn.setOnTap(cb::onBackTap);

        homeBtn = new NavButton(ctx, NavButton.Kind.HOME);
        homeBtn.setContentDescription("Home");
        homeBtn.setOnTap(cb::onHomeTap);

        recentsBtn = new NavButton(ctx, NavButton.Kind.RECENTS);
        recentsBtn.setContentDescription("Overview");
        recentsBtn.setOnTap(cb::onRecentsTap);

        imeBtn = new NavButton(ctx, NavButton.Kind.IME_SWITCHER);
        imeBtn.setContentDescription("Choose input method");
        imeBtn.setOnTap(cb::onImeSwitcherTap);
        imeBtn.setVisibility(View.GONE);
        imeBtn.setAlpha(0f);

        root.addView(backBtn);
        root.addView(homeBtn);
        root.addView(recentsBtn);
        root.addView(imeBtn);

        lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                barThicknessPx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_SPLIT_TOUCH
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.LEFT;
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setFitInsetsTypes(0);
        lp.setTitle("PixelNavBar");

        try {
            wm.addView(root, lp);
            barAdded = true;
            applyButtonPrefs();
            applyDarkIntensity();
            root.post(this::publishSurfaceControl);
        } catch (Throwable t) {
            Log.w(Shell.TAG, "NavBar addView failed", t);
        }
    }

    void publishSurfaceControl() {
        android.view.SurfaceControl sc = getSurfaceControl();
        if (sc != null && sc.isValid()) {
            cb.onSurfaceControlReady(sc);
        }
    }

    android.view.SurfaceControl getSurfaceControl() {
        if (root == null) {
            return null;
        }
        try {
            Object vri = View.class.getMethod("getViewRootImpl").invoke(root);
            if (vri == null) {
                return null;
            }
            return (android.view.SurfaceControl) vri.getClass().getMethod("getSurfaceControl").invoke(vri);
        } catch (Throwable t) {
            Log.w(Shell.TAG, "getSurfaceControl failed", t);
            return null;
        }
    }

    void refreshGeometry() {
        if (!barAdded || root == null) {
            return;
        }
        WindowMetrics metrics = wm.getCurrentWindowMetrics();
        Rect bounds = metrics.getBounds();
        Insets navIn = metrics.getWindowInsets().getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars());
        int thick = Math.max(Math.max(navIn.bottom, navIn.right), navIn.left);
        if (thick > 0) {
            barThicknessPx = thick;
        }
        try {
            rotation = ctx.getDisplay().getRotation();
        } catch (Throwable ignored) {
            rotation = Surface.ROTATION_0;
        }

        int screenW = bounds.width();
        int screenH = bounds.height();
        boolean vertical = (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270);

        if (!vertical) {
            lp.gravity = Gravity.BOTTOM | Gravity.LEFT;
            lp.x = 0;
            lp.y = 0;
            lp.width = screenW;
            lp.height = barThicknessPx;
            currentScreenRect.set(0, screenH - barThicknessPx, screenW, screenH);
            layoutHorizontal(screenW, barThicknessPx);
        } else if (rotation == Surface.ROTATION_90) {
            lp.gravity = Gravity.TOP | Gravity.RIGHT;
            lp.x = 0;
            lp.y = 0;
            lp.width = barThicknessPx;
            lp.height = screenH;
            currentScreenRect.set(screenW - barThicknessPx, 0, screenW, screenH);
            layoutVertical(barThicknessPx, screenH);
        } else { // ROTATION_270
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            lp.x = 0;
            lp.y = 0;
            lp.width = barThicknessPx;
            lp.height = screenH;
            currentScreenRect.set(0, 0, barThicknessPx, screenH);
            layoutVertical(barThicknessPx, screenH);
        }

        backBtn.setVerticalBar(vertical);
        homeBtn.setVerticalBar(vertical);
        recentsBtn.setVerticalBar(vertical);
        imeBtn.setVerticalBar(vertical);

        try {
            wm.updateViewLayout(root, lp);
        } catch (Throwable t) {
            Log.w(Shell.TAG, "updateViewLayout failed", t);
        }
        cb.onNavRegionChanged(new Rect(currentScreenRect));
    }

    private void layoutHorizontal(int w, int h) {
        // Align Back/Home/Recents symmetrically at 27.2% / 50.0% / 72.8% (matching ColorOS's exact
        // 294 / 540 / 785 px slot centers so our solid ▼ sits dead center over ColorOS's hollow ▽).
        int btnW = Math.round(w * 0.22f);
        int backCx = Math.round(w * 0.272f);
        int homeCx = Math.round(w * 0.500f);
        int recentsCx = Math.round(w * 0.728f);

        place(backBtn, backCx - btnW / 2, 0, btnW, h);
        place(homeBtn, homeCx - btnW / 2, 0, btnW, h);
        place(recentsBtn, recentsCx - btnW / 2, 0, btnW, h);

        int imeW = dp(48);
        place(imeBtn, w - imeW - dp(4), 0, imeW, h);
    }

    private void layoutVertical(int w, int h) {
        // Pixel landscape 3-button order (top to bottom): Recents, Home, Back; IME switcher at bottom corner.
        int btnH = Math.round(h * 0.25f);
        int recentsCy = Math.round(h * 0.24f);
        int homeCy = Math.round(h * 0.50f);
        int backCy = Math.round(h * 0.76f);

        place(recentsBtn, 0, recentsCy - btnH / 2, w, btnH);
        place(homeBtn, 0, homeCy - btnH / 2, w, btnH);
        place(backBtn, 0, backCy - btnH / 2, w, btnH);

        int imeH = dp(48);
        place(imeBtn, 0, h - imeH - dp(4), w, imeH);
    }

    private static void place(View v, int left, int top, int w, int h) {
        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(w, h);
        flp.gravity = Gravity.TOP | Gravity.LEFT;
        flp.leftMargin = Math.max(0, left);
        flp.topMargin = Math.max(0, top);
        v.setLayoutParams(flp);
    }

    private void updateVisibility() {
        if (!barAdded || root == null) {
            return;
        }
        boolean shouldShow = enabled && !locked && navSystemVisible;
        root.setVisibility(shouldShow ? View.VISIBLE : View.GONE);
        if (shouldShow) {
            root.post(this::publishSurfaceControl);
        }
    }

    private void updateImeUi(boolean animate) {
        if (backBtn == null || imeBtn == null) {
            return;
        }
        backBtn.setBackDown(imeVisible, animate);
        backBtn.setContentDescription(imeVisible ? "Close keyboard" : "Back");
        boolean showIme = imeVisible && showImeSwitcherPref;
        if (showIme) {
            imeBtn.setVisibility(View.VISIBLE);
            if (animate) {
                imeBtn.animate().alpha(1f).setDuration(160).start();
            } else {
                imeBtn.animate().cancel();
                imeBtn.setAlpha(1f);
            }
        } else {
            if (animate && imeBtn.getVisibility() == View.VISIBLE) {
                imeBtn.animate().alpha(0f).setDuration(120)
                        .withEndAction(() -> imeBtn.setVisibility(View.GONE)).start();
            } else {
                imeBtn.animate().cancel();
                imeBtn.setAlpha(0f);
                imeBtn.setVisibility(View.GONE);
            }
        }
    }
}
