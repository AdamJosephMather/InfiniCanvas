package com.infinicanvas.nomad;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Prepares a padded raster without blocking the next touch or display frame. */
final class PanPreview {
    private static final float RASTER_SCALE = 0.65f;
    private static final Executor RASTER = Executors.newSingleThreadExecutor();
    private final View host;
    private final Runnable onFrame;
    private final RectF wanted = new RectF();
    private final Paint filter = new Paint(Paint.FILTER_BITMAP_FLAG);
    private Frame frame;
    private boolean building;
    private int revision;

    PanPreview(View host, Runnable onFrame) {
        this.host = host;
        this.onFrame = onFrame;
    }

    boolean isBuilding() { return building; }

    void discard() {
        revision++;
        frame = null;
    }

    void request(RectF viewport, float zoom, List<CanvasFile.Stroke> strokes) {
        if (building || viewport.isEmpty() || !host.isAttachedToWindow()) return;
        wanted.set(viewport);
        wanted.inset(-viewport.width() * 0.20f, -viewport.height() * 0.20f);
        if (frame != null && frame.area.contains(wanted) && zoom <= frame.zoom * 1.7f) return;
        RectF area = new RectF(viewport);
        area.inset(-viewport.width() / 2f, -viewport.height() / 2f);
        List<CanvasFile.Stroke> snapshot = new ArrayList<>(strokes);
        int requestedRevision = revision;
        building = true;
        RASTER.execute(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            Frame result = render(area, zoom, snapshot);
            host.post(() -> {
                building = false;
                if (result != null && requestedRevision == revision && host.isAttachedToWindow()) {
                    frame = result;
                    onFrame.run();
                }
            });
        });
    }

    private static Frame render(RectF area, float zoom, List<CanvasFile.Stroke> strokes) {
        long started = SystemClock.uptimeMillis();
        float scale = zoom * RASTER_SCALE;
        try {
            int width = Math.max(1, (int) Math.ceil(area.width() * scale));
            int height = Math.max(1, (int) Math.ceil(area.height() * scale));
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
            bitmap.setDensity(Bitmap.DENSITY_NONE);
            bitmap.eraseColor(Color.WHITE);
            Canvas canvas = new Canvas(bitmap);
            canvas.scale(scale, scale);
            canvas.translate(-area.left, -area.top);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(Color.BLACK);
            paint.setStrokeCap(Paint.Cap.ROUND);
            for (CanvasFile.Stroke stroke : strokes) {
                if (RectF.intersects(stroke.bounds, area)) stroke.draw(canvas, paint);
            }
            bitmap.prepareToDraw();
            long millis = SystemClock.uptimeMillis() - started;
            if (millis >= 20) Log.d("InfiniCanvasDisplay", "Pan cache prepared off thread in " + millis + " ms");
            return new Frame(area, zoom, bitmap);
        } catch (RuntimeException | OutOfMemoryError error) {
            Log.w("InfiniCanvasDisplay", "Pan bitmap unavailable", error);
            return null;
        }
    }

    RectF draw(Canvas canvas) {
        if (frame == null) return null;
        canvas.save();
        canvas.translate(frame.area.left, frame.area.top);
        float inverse = 1 / (frame.zoom * RASTER_SCALE);
        canvas.scale(inverse, inverse);
        canvas.drawBitmap(frame.image, 0, 0, filter);
        canvas.restore();
        return frame.area;
    }

    private static final class Frame {
        final RectF area;
        final float zoom;
        final Bitmap image;

        Frame(RectF area, float zoom, Bitmap image) {
            this.area = area;
            this.zoom = zoom;
            this.image = image;
        }
    }
}
