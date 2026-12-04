package com.infinicanvas.nomad;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;

import java.lang.reflect.Method;

/** A transparent canvas overlay whose selection buffer is transformed by SurfaceFlinger. */
final class SelectionSurface extends SurfaceView implements SurfaceHolder.Callback {
    private static final String TAG = "InfiniCanvasSelection";
    private final float[] matrixValues = new float[9];
    private SurfaceControl selection;
    private Surface bitmapSurface;
    private SurfaceControl.Transaction transaction;
    private Method setMatrix;
    private boolean available;
    private boolean disabled;
    private int generation;

    SelectionSurface(Context context) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setZOrderOnTop(true);
        getHolder().setFormat(PixelFormat.TRANSLUCENT);
        getHolder().addCallback(this);
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        available = true;
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        clearHost(holder);
        if (getSurfaceControl() == null) return;
        try (SurfaceControl.Transaction crop = new SurfaceControl.Transaction()) {
            Method setWindowCrop = SurfaceControl.Transaction.class.getMethod(
                    "setWindowCrop", SurfaceControl.class, int.class, int.class);
            setWindowCrop.invoke(crop, getSurfaceControl(), width, height);
            crop.apply();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            Log.w(TAG, "Compositor selection clipping unavailable", error);
            disabled = true;
            clearSelection();
        }
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        available = false;
        clearSelection();
    }

    private void clearHost(SurfaceHolder holder) {
        Canvas canvas = holder.lockCanvas();
        if (canvas == null) return;
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
        } finally {
            holder.unlockCanvasAndPost(canvas);
        }
    }

    boolean showSelection(Bitmap bitmap, Matrix pose) {
        clearSelection();
        if (!available || disabled || getSurfaceControl() == null || !getSurfaceControl().isValid()) return false;
        try {
            if (setMatrix == null) {
                setMatrix = SurfaceControl.Transaction.class.getMethod(
                        "setMatrix", SurfaceControl.class, Matrix.class, float[].class);
            }
            selection = new SurfaceControl.Builder().setName("InfiniCanvas selection preview")
                    .setParent(getSurfaceControl()).setFormat(PixelFormat.TRANSLUCENT)
                    .setBufferSize(bitmap.getWidth(), bitmap.getHeight()).build();
            bitmapSurface = new Surface(selection);
            Canvas canvas = bitmapSurface.lockCanvas(null);
            if (canvas == null) throw new IllegalStateException("No selection buffer");
            try {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
                canvas.drawBitmap(bitmap, 0, 0, null);
            } finally {
                bitmapSurface.unlockCanvasAndPost(canvas);
            }
            transaction = new SurfaceControl.Transaction();
            transaction.setLayer(selection, 1).setVisibility(selection, true);
            if (!moveSelection(pose)) return false;
            Log.i(TAG, "Selection preview submitted to the compositor");
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            Log.w(TAG, "Compositor selection unavailable, using canvas preview", error);
            disabled = true;
            clearSelection();
            return false;
        }
    }

    boolean moveSelection(Matrix pose) {
        if (selection == null || !available || !selection.isValid()) return false;
        try {
            setMatrix.invoke(transaction, selection, pose, matrixValues);
            transaction.apply();
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            Log.w(TAG, "Could not move compositor selection", error);
            disabled = true;
            clearSelection();
            return false;
        }
    }

    void clearAfterDraw(View canvas) {
        if (selection == null) return;
        int heldGeneration = generation;
        Runnable clear = () -> {
            if (generation == heldGeneration) clearSelection();
        };
        if (canvas.isHardwareAccelerated()) {
            canvas.getViewTreeObserver().registerFrameCommitCallback(() -> post(clear));
        }
        postDelayed(clear, 300);
    }

    void clearSelection() {
        generation++;
        if (selection == null) return;
        try (SurfaceControl.Transaction cleanup = new SurfaceControl.Transaction()) {
            if (selection.isValid()) cleanup.reparent(selection, null).apply();
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not detach compositor selection", error);
        } finally {
            if (bitmapSurface != null) bitmapSurface.release();
            bitmapSurface = null;
            selection.release();
            selection = null;
            if (transaction != null) transaction.close();
            transaction = null;
        }
    }
}
