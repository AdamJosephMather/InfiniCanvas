package com.infinicanvas.nomad;

import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import android.view.View;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns a writable region in the Supernote firmware's DrawPath overlay. */
final class SupernotePen {
    private static final String TAG = "InfiniCanvasPen";
    private static final int APP_INFO = 0;
    private static final int WRITABLE_RECTS = 1;
    private static final int PEN_INFO = 2;
    private static final int CLEAR_OVERLAY = 6;
    private static final int RESET_WRITABLE_AREA = 18888;
    private static final int DISABLE_WRITING = 19999;
    private static final int LOOP = 4;
    private static final int LOOP_WIDTH = 200;
    private static final ExecutorService COMMANDS = Executors.newSingleThreadExecutor();
    private final IBinder service;
    private final String app;
    private final Rect requestedArea = new Rect();
    private final Rect activeArea = new Rect();
    private final int[] origin = new int[2];
    private boolean initialized;
    private boolean active;
    private boolean hasInk;
    private int requestedType;
    private int requestedWidth;
    private int requestNumber;
    private volatile int readyRequest = -1;

    static SupernotePen connect(View view) {
        if (!"Supernote".equalsIgnoreCase(Build.MANUFACTURER)) return null;
        try {
            Class<?> manager = Class.forName("android.os.ServiceManager");
            IBinder service = (IBinder) manager.getMethod("getService", String.class)
                    .invoke(null, "service_myservice");
            if (service != null) return new SupernotePen(service, view.getContext().getPackageName());
        } catch (ReflectiveOperationException | LinkageError | RuntimeException error) {
            Log.w(TAG, "Firmware pen service unavailable", error);
        }
        return null;
    }

    private SupernotePen(IBinder service, String app) {
        this.service = service;
        this.app = app;
    }

    void prepare(View view, RectF eraseButton, RectF lassoButton, PenSettings settings, boolean loop) {
        if (!view.hasWindowFocus() || view.getWidth() == 0 || view.getHeight() == 0) return;
        view.getLocationOnScreen(origin);
        Rect area = new Rect(origin[0], origin[1], origin[0] + view.getWidth(), origin[1] + view.getHeight());
        int type = loop ? LOOP : settings.style.firmwareType;
        int width = loop ? LOOP_WIDTH : settings.firmwareWidth();
        if (requestedArea.equals(area) && requestedType == type && requestedWidth == width) return;
        requestedArea.set(area);
        requestedType = type;
        requestedWidth = width;
        Rect erase = screenRect(eraseButton, area);
        Rect lasso = screenRect(lassoButton, area);
        int request = ++requestNumber;
        COMMANDS.execute(() -> {
            if (configure(area, erase, lasso, type, width)) readyRequest = request;
        });
    }

    private static Rect screenRect(RectF bounds, Rect area) {
        Rect result = new Rect();
        bounds.roundOut(result);
        result.offset(area.left, area.top);
        return result;
    }

    boolean isReady(PenSettings settings, boolean loop) {
        int type = loop ? LOOP : settings.style.firmwareType;
        int width = loop ? LOOP_WIDTH : settings.firmwareWidth();
        return !requestedArea.isEmpty() && requestedType == type && requestedWidth == width
                && readyRequest == requestNumber;
    }

    private boolean configure(Rect area, Rect erase, Rect lasso, int type, int width) {
        if (!initialized) {
            if (!send(APP_INFO, 0, 0)) return false;
            initialized = true;
        }
        if (active && activeArea.equals(area)) return setNib(type, width);
        if (!send(WRITABLE_RECTS, 1, 0, 0, RESET_WRITABLE_AREA, RESET_WRITABLE_AREA, 0)
                || !setNib(type, width)) return false;
        active = send(WRITABLE_RECTS, 3,
                0, 0, area.right, area.top, 0,
                erase.left, erase.top, erase.width(), erase.height(), 0,
                lasso.left, lasso.top, lasso.width(), lasso.height(), 0);
        if (!active) send(WRITABLE_RECTS, 1, 0, 0, DISABLE_WRITING, DISABLE_WRITING, 0);
        if (active) {
            activeArea.set(area);
            Log.i(TAG, "DrawPath pen active in " + area);
        }
        return active;
    }

    private boolean setNib(int type, int width) {
        return send(PEN_INFO, type, width, 0);
    }

    void markInk() { hasInk = true; }

    void clearInk() { clearInk(null); }

    void clearInk(Runnable afterClear) {
        if (!hasInk) {
            if (afterClear != null) afterClear.run();
            return;
        }
        hasInk = false;
        COMMANDS.execute(() -> {
            send(CLEAR_OVERLAY, 255, 0);
            if (afterClear != null) afterClear.run();
        });
    }

    void stop() { stop(null); }

    void stop(Runnable afterClear) {
        if (requestedArea.isEmpty() && !hasInk) {
            if (afterClear != null) afterClear.run();
            return;
        }
        requestedArea.setEmpty();
        requestNumber++;
        boolean clearInk = hasInk;
        hasInk = false;
        COMMANDS.execute(() -> {
            if (active) {
                send(WRITABLE_RECTS, 1, 0, 0, DISABLE_WRITING, DISABLE_WRITING, 0);
                active = false;
            }
            if (clearInk) send(CLEAR_OVERLAY, 255, 0);
            if (afterClear != null) afterClear.run();
        });
    }

    private boolean send(int operation, int... values) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken("android.demo.IMyService");
            data.writeString(app);
            for (int value : values) data.writeInt(value);
            // DrawPath is a native Binder service, with no Java exception header in its reply.
            return service.transact(operation, data, reply, 0);
        } catch (RemoteException | RuntimeException error) {
            Log.w(TAG, "DrawPath operation failed: " + operation, error);
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }
}
