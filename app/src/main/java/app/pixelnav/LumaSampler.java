package app.pixelnav;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.SurfaceControl;

import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;

/**
 * Measures the median luminance behind the navigation bar so Pixel Nav switches smoothly between
 * light icons (on dark backgrounds) and dark icons (on light backgrounds).
 *
 * Uses SurfaceFlinger's CompositionSamplingListener via a Shizuku UserService when available
 * (instant, 60Hz, zero allocations), and falls back automatically to AccessibilityService.takeScreenshot.
 */
final class LumaSampler {
    interface Listener {
        void onLuma(float medianLuma, String source);
    }

    private final AccessibilityService svc;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private Rect region = new Rect();
    private SurfaceControl stopLayer;
    private boolean stopLayerSent;
    private boolean started;
    private boolean liveActive;
    private IBinder remote;
    private Shizuku.UserServiceArgs serviceArgs;
    private long lastFallbackTime;
    private boolean fallbackPending;
    private volatile float lastLuma = -1f;
    private volatile String activeSource = "none";
    private int lastSeq;

    private final Binder callbackBinder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == SamplingService.CB_ON_LUMA) {
                data.enforceInterface(SamplingService.DESC);
                float luma = data.readFloat();
                boolean fastCap = data.dataAvail() >= 4 && data.readInt() == 1;
                int seq = data.dataAvail() >= 4 ? data.readInt() : 0;
                synchronized (this) {
                    if (seq != 0 && seq < lastSeq) {
                        return true; // Drop out-of-order FLAG_ONEWAY sample
                    }
                    if (seq != 0) {
                        lastSeq = seq;
                    }
                }
                String src = fastCap ? "fastcap" : "surfaceflinger";
                lastLuma = luma;
                activeSource = src;
                main.postAtFrontOfQueue(() -> listener.onLuma(luma, src));
                return true;
            }
            return false;
        }
    };

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            remote = service;
            synchronized (callbackBinder) {
                lastSeq = 0;
            }
            Log.i(Shell.TAG, "SamplingService connected");
            pushRegionToRemote();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            remote = null;
            liveActive = false;
            Log.i(Shell.TAG, "SamplingService disconnected");
        }
    };

    LumaSampler(AccessibilityService svc, Listener listener) {
        this.svc = svc;
        this.listener = listener;
    }

    float lastLuma() {
        return lastLuma;
    }

    String activeSource() {
        return activeSource;
    }

    void setStopLayer(SurfaceControl sc) {
        boolean hadValid = this.stopLayer != null && this.stopLayer.isValid();
        boolean nowValid = sc != null && sc.isValid();
        this.stopLayer = sc;
        if (started && remote != null && nowValid && (!hadValid || !stopLayerSent)) {
            pushRegionToRemote();
        }
    }

    void start(Rect navRegion) {
        boolean regionChanged = !region.equals(navRegion);
        region = new Rect(navRegion);
        if (started) {
            if (regionChanged || !liveActive || (stopLayer != null && stopLayer.isValid() && !stopLayerSent)) {
                pushRegionToRemote();
            }
            if (!liveActive) {
                triggerFallbackSample();
            }
            return;
        }
        started = true;
        if (remote != null) {
            pushRegionToRemote();
        } else {
            bindRemote();
        }
        // Run one initial fallback sample shortly in case remote takes a moment or isn't permitted.
        main.postDelayed(() -> {
            if (started && !liveActive) {
                triggerFallbackSample();
            }
        }, 400);
    }

    /** Stops sampling without unbinding the Shizuku UserService, so resuming takes <1ms. */
    void pause() {
        started = false;
        liveActive = false;
        stopLayerSent = false;
        main.removeCallbacks(fallbackRunnable);
        if (remote != null) {
            IBinder r = remote;
            bg.execute(() -> {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(SamplingService.DESC);
                    r.transact(SamplingService.TX_STOP, data, reply, 0);
                } catch (Throwable ignored) {
                } finally {
                    data.recycle();
                    reply.recycle();
                }
            });
        }
    }

    void updateRegion(Rect navRegion) {
        if (region.equals(navRegion)) {
            return;
        }
        region = new Rect(navRegion);
        if (!started) {
            return;
        }
        if (remote != null) {
            pushRegionToRemote();
        } else {
            bindRemote();
        }
        if (!liveActive) {
            triggerFallbackSample();
        }
    }

    /**
     * Triggers an immediate ~20ms tiny-crop captureDisplay burst in SamplingService on any window
     * switch, OS overlay, or nav button tap — or falls back to takeScreenshot if remote isn't active.
     */
    void onScreenMayHaveChanged() {
        if (!started) {
            return;
        }
        IBinder r = remote;
        if (liveActive && r != null) {
            bg.execute(() -> {
                Parcel data = Parcel.obtain();
                try {
                    data.writeInterfaceToken(SamplingService.DESC);
                    r.transact(SamplingService.TX_BURST, data, null, IBinder.FLAG_ONEWAY);
                } catch (Throwable ignored) {
                } finally {
                    data.recycle();
                }
            });
            return;
        }
        if (r == null && Shell.ready()) {
            bindRemote();
        }
        triggerFallbackSample();
    }

    void stop() {
        started = false;
        liveActive = false;
        stopLayerSent = false;
        main.removeCallbacks(fallbackRunnable);
        if (remote != null) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SamplingService.DESC);
                remote.transact(SamplingService.TX_STOP, data, reply, 0);
            } catch (Throwable ignored) {
            } finally {
                data.recycle();
                reply.recycle();
            }
        }
        if (serviceArgs != null) {
            try {
                Shizuku.unbindUserService(serviceArgs, conn, true);
            } catch (Throwable ignored) {
            }
            serviceArgs = null;
        }
        remote = null;
    }

    private void bindRemote() {
        if (!Shell.ready() || serviceArgs != null) {
            return;
        }
        try {
            boolean debuggable = (svc.getApplicationInfo().flags
                    & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            serviceArgs = new Shizuku.UserServiceArgs(new ComponentName(svc, SamplingService.class))
                    .daemon(false)
                    .processNameSuffix("sampler")
                    .debuggable(debuggable)
                    .version(1);
            Shizuku.bindUserService(serviceArgs, conn);
        } catch (Throwable t) {
            Log.w(Shell.TAG, "bindUserService failed, using screenshot fallback", t);
            serviceArgs = null;
        }
    }

    private void pushRegionToRemote() {
        IBinder r = remote;
        Rect area = new Rect(region);
        SurfaceControl sc = stopLayer;
        if (r == null || area.isEmpty() || !started) {
            return;
        }
        bg.execute(() -> {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SamplingService.DESC);
                data.writeStrongBinder(callbackBinder);
                data.writeInt(area.left);
                data.writeInt(area.top);
                data.writeInt(area.right);
                data.writeInt(area.bottom);
                boolean hasStop = sc != null && sc.isValid();
                data.writeInt(hasStop ? 1 : 0);
                if (hasStop) {
                    sc.writeToParcel(data, 0);
                }
                r.transact(SamplingService.TX_SET_REGION, data, reply, 0);
                reply.readException();
                boolean ok = reply.readInt() == 1;
                liveActive = ok;
                stopLayerSent = ok && hasStop;
                if (!ok) {
                    Log.w(Shell.TAG, "SamplingService rejected region, falling back to screenshot");
                    main.post(this::triggerFallbackSample);
                }
            } catch (Throwable t) {
                Log.w(Shell.TAG, "pushRegionToRemote failed", t);
                liveActive = false;
                stopLayerSent = false;
                main.post(this::triggerFallbackSample);
            } finally {
                data.recycle();
                reply.recycle();
            }
        });
    }

    private final Runnable fallbackRunnable = this::runFallbackSample;

    private void triggerFallbackSample() {
        if (!started || region.isEmpty()) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        long wait = 350 - (now - lastFallbackTime);
        if (wait <= 0) {
            runFallbackSample();
        } else if (!fallbackPending) {
            fallbackPending = true;
            main.postDelayed(fallbackRunnable, wait);
        }
    }

    private void runFallbackSample() {
        fallbackPending = false;
        if (!started || liveActive || region.isEmpty()) {
            return;
        }
        lastFallbackTime = SystemClock.uptimeMillis();
        Rect area = new Rect(region);
        try {
            svc.takeScreenshot(Display.DEFAULT_DISPLAY, bg, new AccessibilityService.TakeScreenshotCallback() {
                @Override
                public void onSuccess(AccessibilityService.ScreenshotResult result) {
                    if (!started || liveActive) {
                        try {
                            result.getHardwareBuffer().close();
                        } catch (Throwable ignored) {
                        }
                        return;
                    }
                    HardwareBuffer hb = result.getHardwareBuffer();
                    Bitmap hw = null;
                    Bitmap sw = null;
                    try {
                        hw = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                        if (hw == null) {
                            return;
                        }
                        sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                        if (sw == null) {
                            return;
                        }
                        float luma = sampleMedianLuma(sw, area);
                        lastLuma = luma;
                        activeSource = "screenshot";
                        main.post(() -> listener.onLuma(luma, "screenshot"));
                    } catch (Throwable t) {
                        Log.w(Shell.TAG, "fallback sample failed", t);
                    } finally {
                        if (sw != null) {
                            sw.recycle();
                        }
                        if (hw != null) {
                            hw.recycle();
                        }
                        hb.close();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    Log.d(Shell.TAG, "takeScreenshot failed code=" + errorCode);
                }
            });
        } catch (Throwable t) {
            Log.w(Shell.TAG, "takeScreenshot threw", t);
        }
    }

    interface ColorCallback {
        void onColor(int argb, float luma);
    }

    /**
     * One-shot exact RGB sample of the nav bar background strip (used when the keyboard is open
     * so we can seamlessly cover ColorOS's forced-visible ▽ button with the keyboard's exact bar colour).
     * Uses fast ~20ms captureDisplay via SamplingService when connected, falling back to takeScreenshot.
     */
    void sampleBarColor(Rect area, ColorCallback cb) {
        if (area == null || area.isEmpty()) {
            return;
        }
        IBinder r = remote;
        if (liveActive && r != null) {
            bg.execute(() -> {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(SamplingService.DESC);
                    r.transact(SamplingService.TX_SAMPLE_RGB, data, reply, 0);
                    reply.readException();
                    int rgb = reply.readInt();
                    if (rgb != 0) {
                        float lum = (0.2126f * Color.red(rgb) + 0.7152f * Color.green(rgb)
                                + 0.0722f * Color.blue(rgb)) / 255f;
                        main.post(() -> cb.onColor(rgb, lum));
                        return;
                    }
                } catch (Throwable t) {
                    Log.d(Shell.TAG, "fast sampleBarColor failed, using screenshot", t);
                } finally {
                    data.recycle();
                    reply.recycle();
                }
                sampleBarColorViaScreenshot(area, cb);
            });
            return;
        }
        sampleBarColorViaScreenshot(area, cb);
    }

    private void sampleBarColorViaScreenshot(Rect area, ColorCallback cb) {
        Rect copy = new Rect(area);
        try {
            svc.takeScreenshot(Display.DEFAULT_DISPLAY, bg, new AccessibilityService.TakeScreenshotCallback() {
                @Override
                public void onSuccess(AccessibilityService.ScreenshotResult result) {
                    HardwareBuffer hb = result.getHardwareBuffer();
                    Bitmap hw = null;
                    Bitmap sw = null;
                    try {
                        hw = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                        if (hw == null) {
                            return;
                        }
                        sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                        if (sw == null) {
                            return;
                        }
                        int rgb = sampleMedianRgb(sw, copy);
                        float lum = (0.2126f * Color.red(rgb) + 0.7152f * Color.green(rgb)
                                + 0.0722f * Color.blue(rgb)) / 255f;
                        main.post(() -> cb.onColor(rgb, lum));
                    } catch (Throwable t) {
                        Log.w(Shell.TAG, "sampleBarColor failed", t);
                    } finally {
                        if (sw != null) {
                            sw.recycle();
                        }
                        if (hw != null) {
                            hw.recycle();
                        }
                        hb.close();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    Log.d(Shell.TAG, "sampleBarColor takeScreenshot failed code=" + errorCode);
                }
            });
        } catch (Throwable t) {
            Log.w(Shell.TAG, "sampleBarColor threw", t);
        }
    }

    private static int sampleMedianRgb(Bitmap bmp, Rect area) {
        int l = Math.max(0, Math.min(bmp.getWidth() - 1, area.left));
        int t = Math.max(0, Math.min(bmp.getHeight() - 1, area.top));
        int r = Math.max(l + 1, Math.min(bmp.getWidth(), area.right));
        int b = Math.max(t + 1, Math.min(bmp.getHeight(), area.bottom));
        // Sample along the strip away from the Back slot (11%..37%) and button glyphs.
        float[] fracs = {0.05f, 0.42f, 0.58f, 0.65f, 0.86f};
        int[] rs = new int[fracs.length];
        int[] gs = new int[fracs.length];
        int[] bs = new int[fracs.length];
        boolean vertical = (b - t) > (r - l);
        for (int i = 0; i < fracs.length; i++) {
            int x = vertical ? (l + r) / 2 : l + Math.round((r - l) * fracs[i]);
            int y = vertical ? t + Math.round((b - t) * fracs[i]) : t + Math.round((b - t) * 0.82f);
            x = Math.max(0, Math.min(bmp.getWidth() - 1, x));
            y = Math.max(0, Math.min(bmp.getHeight() - 1, y));
            int px = bmp.getPixel(x, y);
            rs[i] = Color.red(px);
            gs[i] = Color.green(px);
            bs[i] = Color.blue(px);
        }
        Arrays.sort(rs);
        Arrays.sort(gs);
        Arrays.sort(bs);
        int mid = fracs.length / 2;
        return Color.rgb(rs[mid], gs[mid], bs[mid]);
    }

    /** Samples a 9x3 grid inside the nav bar rect (avoiding button centers) and returns median luma [0..1]. */
    private static float sampleMedianLuma(Bitmap bmp, Rect area) {
        int l = Math.max(0, Math.min(bmp.getWidth() - 1, area.left));
        int t = Math.max(0, Math.min(bmp.getHeight() - 1, area.top));
        int r = Math.max(l + 1, Math.min(bmp.getWidth(), area.right));
        int b = Math.max(t + 1, Math.min(bmp.getHeight(), area.bottom));
        int cols = 9;
        int rows = 3;
        float[] lumas = new float[cols * rows];
        int idx = 0;
        for (int row = 0; row < rows; row++) {
            int y = t + (int) ((row + 0.5f) / rows * (b - t));
            y = Math.max(0, Math.min(bmp.getHeight() - 1, y));
            for (int col = 0; col < cols; col++) {
                int x = l + (int) ((col + 0.5f) / cols * (r - l));
                x = Math.max(0, Math.min(bmp.getWidth() - 1, x));
                int px = bmp.getPixel(x, y);
                float lum = (0.2126f * Color.red(px) + 0.7152f * Color.green(px) + 0.0722f * Color.blue(px)) / 255f;
                lumas[idx++] = lum;
            }
        }
        Arrays.sort(lumas);
        return lumas[lumas.length / 2];
    }
}
