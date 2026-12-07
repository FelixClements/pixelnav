package app.pixelnav;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import android.view.CompositionSamplingListener;
import android.view.SurfaceControl;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

/**
 * Runs as the shell uid inside a Shizuku UserService.
 *
 * Combines two complementary samplers:
 * 1. Passive (0% idle CPU): SurfaceFlinger's CompositionSamplingListener with our overlay's
 *    SurfaceControl as stopLayer, catching gradual/in-app changes without being blocked by ripples.
 * 2. Active burst (~20ms per sample): IWindowManager.captureDisplay cropped to just the nav bar
 *    strip at 0.05x scale (54x6 px), triggered on app switches, OS overlays (PixelShade, dialogs,
 *    Recents, IME), and nav taps — bypassing RegionSamplingThread's 200ms settle debounce.
 */
public final class SamplingService extends Binder {
    static final String DESC = "app.pixelnav.ISamplingService";
    static final int TX_SET_REGION = FIRST_CALL_TRANSACTION;
    static final int TX_STOP = FIRST_CALL_TRANSACTION + 1;
    static final int TX_BURST = FIRST_CALL_TRANSACTION + 2;
    static final int TX_SAMPLE_RGB = FIRST_CALL_TRANSACTION + 3;
    static final int CB_ON_LUMA = FIRST_CALL_TRANSACTION;
    private static final int TRANSACTION_DESTROY = 16777115;

    private final ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor();

    private CompositionSamplingListener listener;
    private SurfaceControl currentStopLayer;
    private IBinder clientCallback;
    private DeathRecipient deathRecipient;
    private Rect currentArea = new Rect();
    private float lastSent = -1f;
    private int seqCounter;

    // Cached reflection handles for ~18ms tiny-crop captureDisplay
    private Object windowManager;
    private Method captureDisplayMethod;
    private Method createSyncListenerMethod;
    private Class<?> captureArgsBuilderClass;
    private Object cachedCaptureArgs;
    private volatile long burstUntilMs;
    private volatile long hotBurstUntilMs;
    private boolean burstRunning;
    private ScheduledFuture<?> nextBurstTask;

    public SamplingService() {
        try {
            HiddenApiBypass.addHiddenApiExemptions("");
        } catch (Throwable t) {
            Log.w(Shell.TAG, "SamplingService hiddenApiBypass", t);
        }
        initCaptureHandles();
    }

    private void initCaptureHandles() {
        try {
            IBinder wmBinder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "window");
            windowManager = Class.forName("android.view.IWindowManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, wmBinder);
            for (Method m : windowManager.getClass().getMethods()) {
                if (m.getName().equals("captureDisplay") && m.getParameterCount() == 3) {
                    captureDisplayMethod = m;
                    break;
                }
            }
            Class<?> sc = Class.forName("android.window.ScreenCapture");
            createSyncListenerMethod = sc.getMethod("createSyncCaptureListener");
            captureArgsBuilderClass = Class.forName("android.window.ScreenCapture$CaptureArgs$Builder");
        } catch (Throwable t) {
            Log.w(Shell.TAG, "captureDisplay init failed (passive sampling only)", t);
            captureDisplayMethod = null;
        }
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == TRANSACTION_DESTROY) {
            stopLocked();
            sched.shutdownNow();
            System.exit(0);
            return true;
        }
        if (code == TX_SET_REGION) {
            data.enforceInterface(DESC);
            IBinder cb = data.readStrongBinder();
            int l = data.readInt();
            int t = data.readInt();
            int r = data.readInt();
            int b = data.readInt();
            SurfaceControl stopLayer = null;
            if (data.readInt() == 1) {
                try {
                    stopLayer = SurfaceControl.CREATOR.createFromParcel(data);
                } catch (Throwable ex) {
                    Log.w(Shell.TAG, "SurfaceControl unparcel failed", ex);
                }
            }
            boolean ok = startLocked(cb, new Rect(l, t, r, b), stopLayer);
            if (reply != null) {
                reply.writeNoException();
                reply.writeInt(ok ? 1 : 0);
            }
            return true;
        }
        if (code == TX_BURST) {
            data.enforceInterface(DESC);
            scheduleBurstLocked();
            return true;
        }
        if (code == TX_SAMPLE_RGB) {
            data.enforceInterface(DESC);
            int rgb = captureMedianRgb();
            if (reply != null) {
                reply.writeNoException();
                reply.writeInt(rgb);
            }
            return true;
        }
        if (code == TX_STOP) {
            data.enforceInterface(DESC);
            stopLocked();
            if (reply != null) {
                reply.writeNoException();
            }
            return true;
        }
        return super.onTransact(code, data, reply, flags);
    }

    private synchronized boolean startLocked(IBinder cb, Rect area, SurfaceControl stopLayer) {
        stopLocked();
        if (cb == null || area.isEmpty()) {
            if (stopLayer != null) {
                stopLayer.release();
            }
            return false;
        }
        try {
            clientCallback = cb;
            currentArea = new Rect(area);
            rebuildCaptureArgs(area);
            deathRecipient = () -> {
                stopLocked();
                System.exit(0);
            };
            cb.linkToDeath(deathRecipient, 0);
            lastSent = -1f;
            listener = new CompositionSamplingListener(Runnable::run) {
                @Override
                public void onSampleCollected(float medianLuma) {
                    dispatchLuma(medianLuma, false);
                }
            };
            SurfaceControl validStop = (stopLayer != null && stopLayer.isValid()) ? stopLayer : null;
            boolean usedStop = false;
            if (validStop != null) {
                try {
                    CompositionSamplingListener.register(listener, 0, validStop, area);
                    currentStopLayer = validStop;
                    usedStop = true;
                } catch (Throwable t) {
                    Log.w(Shell.TAG, "register with stopLayer failed, falling back to null", t);
                    validStop.release();
                }
            } else if (stopLayer != null) {
                stopLayer.release();
            }
            if (!usedStop) {
                CompositionSamplingListener.register(listener, 0, null, area);
            }
            Log.i(Shell.TAG, "CompositionSamplingListener registered for " + area
                    + " stopLayer=" + usedStop + " fastCap=" + (cachedCaptureArgs != null));
            scheduleBurstLocked();
            return true;
        } catch (Throwable t) {
            Log.w(Shell.TAG, "CompositionSamplingListener register failed", t);
            stopLocked();
            return false;
        }
    }

    private void rebuildCaptureArgs(Rect area) {
        if (captureDisplayMethod == null || captureArgsBuilderClass == null || area.isEmpty()) {
            cachedCaptureArgs = null;
            return;
        }
        try {
            Object b = captureArgsBuilderClass.getConstructor().newInstance();
            captureArgsBuilderClass.getMethod("setSourceCrop", Rect.class).invoke(b, area);
            captureArgsBuilderClass.getMethod("setFrameScale", float.class).invoke(b, 0.03f);
            cachedCaptureArgs = captureArgsBuilderClass.getMethod("build").invoke(b);
        } catch (Throwable t) {
            Log.w(Shell.TAG, "rebuildCaptureArgs failed", t);
            cachedCaptureArgs = null;
        }
    }

    /**
     * Runs a sequential ~33Hz tiny-crop captureDisplay loop for 550ms whenever the screen transitions
     * (taps, app switches, keyboard/overlay animations), then stops completely (0% idle CPU).
     * Each 54x6 capture takes ~18ms, so any light<->dark change is caught within ~25-35ms of the
     * actual pixels changing on screen — even at the end of a long keyboard+app close animation.
     */
    private synchronized void scheduleBurstLocked() {
        lastSent = -1f; // Never let stale passive dedup hide a real screen state change
        if (cachedCaptureArgs == null || clientCallback == null) {
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        hotBurstUntilMs = now + 450L;
        burstUntilMs = now + 750L;
        if (!burstRunning) {
            burstRunning = true;
            if (nextBurstTask != null) {
                nextBurstTask.cancel(false);
            }
            nextBurstTask = sched.schedule(this::runFastCaptureLoop, 0L, TimeUnit.MILLISECONDS);
        }
    }

    private synchronized void cancelBurstLocked() {
        hotBurstUntilMs = 0L;
        burstUntilMs = 0L;
        burstRunning = false;
        if (nextBurstTask != null) {
            nextBurstTask.cancel(false);
            nextBurstTask = null;
        }
    }

    private void runFastCaptureLoop() {
        float luma = captureMedianLuma();
        if (luma >= 0f) {
            dispatchLuma(luma, true);
        }
        synchronized (this) {
            long now = android.os.SystemClock.uptimeMillis();
            if (cachedCaptureArgs != null && clientCallback != null && now < burstUntilMs) {
                long delayMs = now < hotBurstUntilMs ? 0L : 10L;
                nextBurstTask = sched.schedule(this::runFastCaptureLoop, delayMs, TimeUnit.MILLISECONDS);
            } else {
                burstRunning = false;
                nextBurstTask = null;
            }
        }
    }

    private float captureMedianLuma() {
        int rgb = captureMedianRgb();
        if (rgb == 0) {
            return -1f;
        }
        return (0.2126f * Color.red(rgb) + 0.7152f * Color.green(rgb) + 0.0722f * Color.blue(rgb)) / 255f;
    }

    /** Captures a ~54x6 crop of the nav bar strip in ~18-22ms and returns opaque median RGB (or 0 on failure). */
    private int captureMedianRgb() {
        Object args;
        synchronized (this) {
            args = cachedCaptureArgs;
        }
        if (args == null || captureDisplayMethod == null || createSyncListenerMethod == null) {
            return 0;
        }
        HardwareBuffer hb = null;
        Bitmap hw = null;
        Bitmap sw = null;
        try {
            Object syncListener = createSyncListenerMethod.invoke(null);
            captureDisplayMethod.invoke(windowManager, 0, args, syncListener);
            Object buf = syncListener.getClass().getMethod("getBuffer").invoke(syncListener);
            if (buf == null) {
                return 0;
            }
            hb = (HardwareBuffer) buf.getClass().getMethod("getHardwareBuffer").invoke(buf);
            hw = (Bitmap) buf.getClass().getMethod("asBitmap").invoke(buf);
            if (hw == null) {
                return 0;
            }
            sw = hw.copy(Bitmap.Config.ARGB_8888, false);
            if (sw == null) {
                return 0;
            }
            int w = sw.getWidth();
            int h = sw.getHeight();
            if (w <= 0 || h <= 0) {
                return 0;
            }
            // Sample a 10-point grid (two rows, away from button glyphs) so scrolling icons/content
            // don't cause single-row luma jitter while still catching fades early.
            boolean vertical = h > w;
            float[] fracs = {0.06f, 0.39f, 0.61f, 0.86f, 0.94f};
            int[] rs = new int[fracs.length * 2];
            int[] gs = new int[fracs.length * 2];
            int[] bs = new int[fracs.length * 2];
            int r0 = vertical ? Math.max(0, w / 2) : Math.max(0, h / 2);
            int r1 = vertical ? Math.max(0, w - 1) : Math.max(0, h - 1);
            int idx = 0;
            for (int row : new int[]{r0, r1}) {
                for (float frac : fracs) {
                    int x = vertical ? row : Math.min(w - 1, Math.round((w - 1) * frac));
                    int y = vertical ? Math.min(h - 1, Math.round((h - 1) * frac)) : row;
                    int px = sw.getPixel(x, y);
                    rs[idx] = Color.red(px);
                    gs[idx] = Color.green(px);
                    bs[idx] = Color.blue(px);
                    idx++;
                }
            }
            Arrays.sort(rs);
            Arrays.sort(gs);
            Arrays.sort(bs);
            int mid = rs.length / 2;
            return Color.rgb(rs[mid], gs[mid], bs[mid]);
        } catch (Throwable t) {
            Log.d(Shell.TAG, "captureMedianRgb failed: " + t.getMessage());
            return 0;
        } finally {
            if (sw != null) {
                sw.recycle();
            }
            if (hw != null) {
                hw.recycle();
            }
            if (hb != null) {
                try {
                    hb.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void dispatchLuma(float medianLuma, boolean isFastCap) {
        IBinder cb;
        int seq;
        synchronized (this) {
            // Only deduplicate passive 60Hz CompositionSamplingListener callbacks; always deliver
            // active fastCap burst samples so the client can never get stuck out of sync after a hint.
            if (!isFastCap && Math.abs(medianLuma - lastSent) < 0.02f) {
                return;
            }
            lastSent = medianLuma;
            seq = ++seqCounter;
            cb = clientCallback;
        }
        if (cb == null) {
            return;
        }
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(DESC);
            p.writeFloat(medianLuma);
            p.writeInt(isFastCap ? 1 : 0);
            p.writeInt(seq);
            cb.transact(CB_ON_LUMA, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            stopLocked();
        } finally {
            p.recycle();
        }
    }

    private synchronized void stopLocked() {
        cancelBurstLocked();
        if (listener != null) {
            try {
                CompositionSamplingListener.unregister(listener);
            } catch (Throwable ignored) {
            }
            try {
                listener.destroy();
            } catch (Throwable ignored) {
            }
            listener = null;
        }
        if (currentStopLayer != null) {
            try {
                currentStopLayer.release();
            } catch (Throwable ignored) {
            }
            currentStopLayer = null;
        }
        if (clientCallback != null && deathRecipient != null) {
            try {
                clientCallback.unlinkToDeath(deathRecipient, 0);
            } catch (Throwable ignored) {
            }
        }
        clientCallback = null;
        deathRecipient = null;
        cachedCaptureArgs = null;
    }
}
