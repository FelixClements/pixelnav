package android.view;

import android.graphics.Rect;

import java.util.concurrent.Executor;

/**
 * Compile-time stand-in for the hidden framework class. Android's class loader resolves framework
 * classes before app DEX classes, so the system's own CompositionSamplingListener runs at runtime.
 */
public abstract class CompositionSamplingListener {
    public CompositionSamplingListener(Executor executor) {
    }

    public abstract void onSampleCollected(float medianLuma);

    public void destroy() {
    }

    public static void register(CompositionSamplingListener listener, int displayId,
                                SurfaceControl stopLayer, Rect samplingArea) {
    }

    public static void unregister(CompositionSamplingListener listener) {
    }
}
