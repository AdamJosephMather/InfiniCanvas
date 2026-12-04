package com.infinicanvas.nomad;

import android.graphics.Rect;
import android.os.Build;
import android.util.Log;
import android.view.View;

final class SupernoteDisplay {
    private final View host;
    private final java.lang.reflect.Method invalidateRegion;
    private final int motionMode;
    private final int controlMode;
    private final int cleanMode;
    private boolean failed;
    private Object einkManager;
    private java.lang.reflect.Method autoUi;
    private java.lang.reflect.Method fullFrame;
    private boolean autoUiEnabled;
    private boolean autoUiUnavailable;
    private boolean fullFrameUnavailable;
    private boolean restoreFastUi;

    static SupernoteDisplay forView(View view) {
        if (!"Supernote".equalsIgnoreCase(Build.MANUFACTURER)) return null;
        try {
            return new SupernoteDisplay(view);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            Log.w("InfiniCanvasDisplay", "Regional display updates unavailable", error);
            return null;
        }
    }

    private SupernoteDisplay(View host) throws ReflectiveOperationException {
        this.host = host;
        invalidateRegion = View.class.getMethod("invalidate", Rect.class, int.class);
        motionMode = View.class.getField("EINK_SHOW_MODE_DU").getInt(null);
        controlMode = View.class.getField("EINK_SHOW_MODE_DU4").getInt(null);
        cleanMode = View.class.getField("EINK_SHOW_MODE_GL").getInt(null);
    }

    void motion(Rect region) {
        if (autoUiEnabled) {
            if (!region.isEmpty()) host.invalidate(region);
        } else update(region, motionMode);
    }

    void control(Rect region) {
        if (autoUiEnabled) {
            if (!region.isEmpty()) host.invalidate(region);
        } else update(region, controlMode);
    }

    void clean(Rect region) {
        if (autoUiEnabled) {
            if (!region.isEmpty()) host.invalidate(region);
        } else update(region, cleanMode);
    }

    void cleanPanel() {
        if (fullFrameUnavailable) return;
        try {
            if (einkManager == null) einkManager = host.getContext().getSystemService("eink");
            if (einkManager == null) {
                fullFrameUnavailable = true;
                return;
            }
            if (fullFrame == null) fullFrame = einkManager.getClass().getMethod("sendOneFullFrame");
            fullFrame.invoke(einkManager);
            restoreFastUi = autoUiEnabled;
            Log.d("InfiniCanvasDisplay", "Requested idle panel cleanup");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            fullFrameUnavailable = true;
            Log.w("InfiniCanvasDisplay", "Idle panel cleanup unavailable", error);
        }
    }

    void resumeMotion() {
        if (restoreFastUi && autoUiEnabled) automaticUi(true);
    }

    void automaticUi(boolean enabled) {
        if (autoUiUnavailable || (autoUiEnabled == enabled && !restoreFastUi)) return;
        try {
            if (autoUi == null) {
                einkManager = host.getContext().getSystemService("eink");
                if (einkManager == null) {
                    autoUiUnavailable = true;
                    return;
                }
                autoUi = einkManager.getClass().getMethod("enableFullUiAuto", boolean.class);
            }
            autoUi.invoke(einkManager, enabled);
            autoUiEnabled = enabled;
            restoreFastUi = false;
            Log.i("InfiniCanvasDisplay", "Requested automatic fast UI refresh: " + enabled);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            autoUiUnavailable = true;
            Log.w("InfiniCanvasDisplay", "Automatic fast UI refresh unavailable", error);
        }
    }

    private void update(Rect region, int mode) {
        if (region.isEmpty()) return;
        if (!failed) {
            try {
                invalidateRegion.invoke(host, region, mode);
                return;
            } catch (ReflectiveOperationException | RuntimeException error) {
                failed = true;
                Log.w("InfiniCanvasDisplay", "Regional display update failed", error);
            }
        }
        host.invalidate(region);
    }
}
