package app.pixelnav;

import android.graphics.Rect;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import android.view.CompositionSamplingListener;
import android.view.SurfaceControl;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

/**
 * Runs as the shell uid inside a Shizuku UserService so it can register a SurfaceFlinger
 * CompositionSamplingListener (the same zero-copy GPU median-luma API SystemUI uses) on the
 * nav bar region. Uses our overlay's SurfaceControl as stopLayer so our own ripples and icon
 * animations never delay or reset SurfaceFlinger's sampling timer.
 */
public final class SamplingService extends Binder {
    static final String DESC = "app.pixelnav.ISamplingService";
    static final int TX_SET_REGION = FIRST_CALL_TRANSACTION;
    static final int TX_STOP = FIRST_CALL_TRANSACTION + 1;
    static final int CB_ON_LUMA = FIRST_CALL_TRANSACTION;
    private static final int TRANSACTION_DESTROY = 16777115;

    private CompositionSamplingListener listener;
    private SurfaceControl currentStopLayer;
    private IBinder clientCallback;
    private DeathRecipient deathRecipient;
    private float lastSent = -1f;

    public SamplingService() {
        try {
            HiddenApiBypass.addHiddenApiExemptions("");
        } catch (Throwable t) {
            Log.w(Shell.TAG, "SamplingService hiddenApiBypass", t);
        }
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == TRANSACTION_DESTROY) {
            stopLocked();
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
            deathRecipient = () -> {
                stopLocked();
                System.exit(0);
            };
            cb.linkToDeath(deathRecipient, 0);
            lastSent = -1f;
            listener = new CompositionSamplingListener(Runnable::run) {
                @Override
                public void onSampleCollected(float medianLuma) {
                    dispatchLuma(medianLuma);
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
            Log.i(Shell.TAG, "CompositionSamplingListener registered for " + area + " stopLayer=" + usedStop);
            return true;
        } catch (Throwable t) {
            Log.w(Shell.TAG, "CompositionSamplingListener register failed", t);
            stopLocked();
            return false;
        }
    }

    private void dispatchLuma(float medianLuma) {
        IBinder cb;
        synchronized (this) {
            if (Math.abs(medianLuma - lastSent) < 0.02f) {
                return;
            }
            lastSent = medianLuma;
            cb = clientCallback;
        }
        if (cb == null) {
            return;
        }
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken(DESC);
            p.writeFloat(medianLuma);
            cb.transact(CB_ON_LUMA, p, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            stopLocked();
        } finally {
            p.recycle();
        }
    }

    private synchronized void stopLocked() {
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
    }
}
