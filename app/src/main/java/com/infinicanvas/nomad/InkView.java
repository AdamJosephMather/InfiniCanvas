package com.infinicanvas.nomad;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseBooleanArray;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.infinicanvas.nomad.CanvasFile.Sample;
import static com.infinicanvas.nomad.CanvasFile.Stroke;
import static com.infinicanvas.nomad.InkGeometry.distance;

final class InkView extends View {
    interface Listener {
        void onChange(boolean saveRequested);
    }

    private enum Gesture { INK, ERASE, LASSO, MOVE, ROTATE, RESIZE }

    private static final int NONE = -1;
    private static final float MIN_ZOOM = 0.125f;
    private static final float MAX_ZOOM = 8f;
    private static final int HISTORY_LIMIT = 16;
    private static final long PAN_PREVIEW_DELAY_MS = 180;
    private static final long PAN_CLEAN_DELAY_MS = 1500;
    private static final long PANEL_CLEAN_DELAY_MS = 2800;
    private static final String SUPERNOTE_SCREEN_REFRESH = "com.ratta.supernote.launcher.flashscreen";
    private final CanvasFile file;
    private final Listener listener;
    private final SelectionSurface selectionSurface;
    private final PanPreview panPreview;
    private final float dp;
    private final float touchSlop;
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ui = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final DashPathEffect dashes;
    private final RectF eraserButton = new RectF();
    private final RectF lassoButton = new RectF();
    private final RectF selectionBounds = new RectF();
    private final RectF screenSelection = new RectF();
    private final RectF viewport = new RectF();
    private final RectF paintArea = new RectF();
    private final RectF panInkBounds = new RectF();
    private final RectF erasedBounds = new RectF();
    private final RectF transformInkArea = new RectF();
    private final Rect inkDamage = new Rect();
    private final Rect pendingClean = new Rect();
    private final Rect previousPreview = new Rect();
    private final Rect damage = new Rect();
    private final Rect canvasClip = new Rect();
    private final float[] selectionPoints = new float[12];
    private final int[] screenOrigin = new int[2];
    private final Path guide = new Path();
    private final Set<Stroke> selection = new HashSet<>();
    private final ArrayDeque<List<Stroke>> history = new ArrayDeque<>();
    private final SparseBooleanArray ignoredFingers = new SparseBooleanArray();
    private final Matrix preview = new Matrix();
    private final Matrix surfacePose = new Matrix();
    private Bitmap transformBackdrop;
    private Bitmap transformInk;
    private float transformInkScale;
    private boolean transformBitmapsReady;
    private boolean surfaceTransform;
    private SupernoteDisplay display;
    private SupernotePen firmwarePen;
    private PenReplay replay;
    private PenReplay.Trace penTrace;
    private PenSettings penSettings;
    private boolean firmwareStroke;
    private boolean penMenuOpen;
    private boolean refreshDuringStroke;
    private final BroadcastReceiver screenRefreshReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (SUPERNOTE_SCREEN_REFRESH.equals(intent.getAction()) && getWindowVisibility() == VISIBLE) {
                if (firmwareStroke) refreshDuringStroke = true;
                else redrawAfterSystemRefresh(false);
            }
        }
    };
    private final Runnable repaintInk = this::repaintIdle;
    private final Runnable refreshPanel = this::refreshPanelWhenIdle;
    private final Runnable warmPanWhenIdle = this::prepareIdlePanFrame;
    private Stroke activeStroke;
    private int pen = NONE, eraser = NONE, lasso = NONE;
    private int penDevice = NONE;
    private int penButtonPointer = NONE;
    private int tapCandidate = NONE;
    private Gesture gesture;
    private Gesture penButton;
    private Gesture tapTool, interruptedTool;
    private long interruptionExpiry;
    private float startX, startY, pivotX, pivotY, resizeDistance, previewScale;
    private float lastPressure;
    private long strokeStart;
    private boolean shownErase, shownLasso;
    private boolean panelNeedsCleanup;
    private boolean navigating;
    private boolean cameraChanged;
    private float navX, navY, navSpan;
    private int navFirst = NONE, navSecond = NONE;

    InkView(Context context, CanvasFile file, Listener listener, SelectionSurface selectionSurface,
            PenSettings penSettings) {
        super(context);
        this.file = file;
        this.listener = listener;
        this.selectionSurface = selectionSurface;
        this.penSettings = penSettings;
        panPreview = new PanPreview(this, this::redrawPan);
        dp = getResources().getDisplayMetrics().density;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop() * 0.65f;
        ink.setColor(Color.BLACK);
        ink.setStrokeCap(Paint.Cap.ROUND);
        dashes = new DashPathEffect(new float[]{5 * dp, 4 * dp}, 0);
        setBackgroundColor(Color.WHITE);
        setContentDescription("Infinite canvas. Hold Erase or Lasso at the upper left while using the pen.");
        setFocusable(true);
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        eraserButton.set(10 * dp, 10 * dp, 104 * dp, 72 * dp);
        lassoButton.set(10 * dp, 80 * dp, 104 * dp, 142 * dp);
        transformBitmapsReady = false;
        panPreview.discard();
        warmPanPreview();
        syncFirmwarePen();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        display = SupernoteDisplay.forView(this);
        firmwarePen = SupernotePen.connect(this);
        if (firmwarePen != null) {
            getContext().registerReceiver(screenRefreshReceiver, new IntentFilter(SUPERNOTE_SCREEN_REFRESH));
            replay = PenReplay.forNomad(getContext());
            if (replay != null) replay.prepare();
        }
        if (display != null && hasWindowFocus()) display.automaticUi(true);
        syncFirmwarePen();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(repaintInk);
        removeCallbacks(refreshPanel);
        removeCallbacks(warmPanWhenIdle);
        if (firmwarePen != null) getContext().unregisterReceiver(screenRefreshReceiver);
        refreshDuringStroke = false;
        pauseFirmwarePen();
        firmwarePen = null;
        if (replay != null) replay.close();
        replay = null;
        if (display != null) display.automaticUi(false);
        display = null;
        panPreview.discard();
        transformBackdrop = null;
        transformInk = null;
        selectionSurface.clearSelection();
        super.onDetachedFromWindow();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (display != null) display.automaticUi(hasFocus);
        if (hasFocus) syncFirmwarePen();
        else finishInput();
    }

    boolean hasSelection() { return !selection.isEmpty(); }

    boolean canUndo() { return !history.isEmpty(); }

    boolean hasActiveInput() { return pen != NONE || penButtonPointer != NONE || navFirst != NONE; }

    void setPenMenuOpen(boolean open) {
        penMenuOpen = open;
        if (open) {
            removeCallbacks(refreshPanel);
            if (hasActiveInput()) finishInput();
            else pauseFirmwarePen();
        } else {
            syncFirmwarePen();
        }
    }

    void afterPendingInk(Runnable action) {
        if (replay == null) action.run();
        else replay.afterPending(action);
    }

    void setPenSettings(PenSettings settings) {
        pauseFirmwarePen();
        penSettings = settings;
        tapTool = interruptedTool = null;
        boolean hadSelection = hasSelection();
        clearSelection();
        showControls();
        syncFirmwarePen();
        if (hadSelection) invalidate();
        listener.onChange(false);
    }

    void undo() {
        if (pen != NONE || history.isEmpty()) return;
        pauseFirmwarePen();
        restore(history.removeLast());
        invalidateInk();
        clearSelection();
        changed(true);
        syncFirmwarePen();
    }

    void deleteSelection() {
        if (pen != NONE || !hasSelection()) return;
        pauseFirmwarePen();
        remember(snapshot());
        file.strokes.removeAll(selection);
        invalidateInk();
        clearSelection();
        changed(true);
        syncFirmwarePen();
    }

    void finishInput() {
        if (pen != NONE) finishPen(true);
        pauseFirmwarePen();
        clearFingerContacts();
        penButtonPointer = NONE;
        penButton = null;
        interruptedTool = null;
        endNavigation();
        removeCallbacks(repaintInk);
        removeCallbacks(refreshPanel);
        selectionSurface.clearSelection();
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        viewport.set(worldX(0), worldY(0), worldX(getWidth()), worldY(getHeight()));
        canvas.save();
        canvas.translate(screenX(0), screenY(0));
        canvas.scale(file.zoom, file.zoom);
        boolean transforming = isTransform();
        if (navigating) drawPanFrame(canvas);
        else if (transforming) drawTransformFrame(canvas);
        else if (canvas.getClipBounds(canvasClip)) {
            paintArea.set(canvasClip);
            drawInk(canvas, paintArea);
        }
        if (gesture == Gesture.INK && activeStroke != null && !firmwareStroke) activeStroke.draw(canvas, ink);
        canvas.restore();

        if (hasSelection() && !transforming) drawSelection(canvas, false);
        if (isLoop(gesture) && activeStroke != null && !firmwareStroke) drawLasso(canvas);
        drawButton(canvas, eraserButton, "Erase", showsTool(Gesture.ERASE));
        drawButton(canvas, lassoButton, "Lasso", showsTool(Gesture.LASSO));
    }

    private void drawPanFrame(Canvas canvas) {
        panPreview.request(viewport, file.zoom, file.strokes);
        RectF cached = panPreview.draw(canvas);
        if (cached == null) drawInk(canvas, viewport);
        else if (!cached.contains(viewport)) {
            canvas.save();
            canvas.clipOutRect(cached);
            for (Stroke stroke : file.strokes) {
                if (RectF.intersects(stroke.bounds, viewport) && !cached.contains(stroke.bounds)) {
                    stroke.draw(canvas, ink);
                }
            }
            canvas.restore();
        }
    }

    private void redrawPan() {
        if (!navigating) return;
        boundsOnScreen(panInkBounds, 6 * dp, damage);
        if (!damage.isEmpty()) invalidate(damage);
    }

    private void warmPanPreview() {
        viewport.set(worldX(0), worldY(0), worldX(getWidth()), worldY(getHeight()));
        panPreview.request(viewport, file.zoom, file.strokes);
    }

    private void prepareIdlePanFrame() {
        if (hasActiveInput()) return;
        if (panPreview.isBuilding()) postDelayed(warmPanWhenIdle, PAN_PREVIEW_DELAY_MS);
        else warmPanPreview();
    }

    private void drawTransformFrame(Canvas canvas) {
        if (!transformBitmapsReady) captureTransformBitmaps();
        canvas.save();
        canvas.translate(viewport.left, viewport.top);
        canvas.scale(1 / file.zoom, 1 / file.zoom);
        canvas.drawBitmap(transformBackdrop, 0, 0, null);
        canvas.restore();
        if (surfaceTransform) return;
        canvas.save();
        canvas.concat(preview);
        canvas.translate(transformInkArea.left, transformInkArea.top);
        canvas.scale(1 / transformInkScale, 1 / transformInkScale);
        canvas.drawBitmap(transformInk, 0, 0, null);
        canvas.restore();
    }

    private void captureTransformBitmaps() {
        viewport.set(worldX(0), worldY(0), worldX(getWidth()), worldY(getHeight()));
        int width = getWidth(), height = getHeight();
        if (transformBackdrop == null || transformBackdrop.getWidth() != width
                || transformBackdrop.getHeight() != height) {
            transformBackdrop = newBitmap(width, height, Bitmap.Config.RGB_565);
        }
        transformBackdrop.eraseColor(Color.WHITE);
        Canvas backdrop = new Canvas(transformBackdrop);
        backdrop.scale(file.zoom, file.zoom);
        backdrop.translate(-viewport.left, -viewport.top);
        selectionOnScreen();
        transformInkArea.set(worldX(screenSelection.left - 9 * dp), worldY(screenSelection.top - 33 * dp),
                worldX(screenSelection.right + 9 * dp), worldY(screenSelection.bottom + 9 * dp));
        float longSide = Math.max(transformInkArea.width(), transformInkArea.height());
        transformInkScale = Math.min(file.zoom, 1800 / longSide);
        int inkWidth = Math.max(1, (int) Math.ceil(transformInkArea.width() * transformInkScale));
        int inkHeight = Math.max(1, (int) Math.ceil(transformInkArea.height() * transformInkScale));
        if (transformInk == null || transformInk.getWidth() != inkWidth || transformInk.getHeight() != inkHeight) {
            transformInk = newBitmap(inkWidth, inkHeight, Bitmap.Config.ARGB_8888);
        }
        transformInk.eraseColor(Color.TRANSPARENT);
        Canvas selected = new Canvas(transformInk);
        selected.scale(transformInkScale, transformInkScale);
        selected.translate(-transformInkArea.left, -transformInkArea.top);
        for (Stroke stroke : file.strokes) {
            if (selection.contains(stroke)) stroke.draw(selected, ink);
            else if (RectF.intersects(stroke.bounds, viewport)) stroke.draw(backdrop, ink);
        }
        selected.translate(worldX(0), worldY(0));
        selected.scale(1 / file.zoom, 1 / file.zoom);
        drawSelection(selected, false);
        transformBitmapsReady = true;
    }

    private void updateSurfacePose() {
        surfacePose.setScale(1 / transformInkScale, 1 / transformInkScale);
        surfacePose.postTranslate(transformInkArea.left, transformInkArea.top);
        surfacePose.postConcat(preview);
        surfacePose.postScale(file.zoom, file.zoom);
        surfacePose.postTranslate(screenX(0), screenY(0));
    }

    private static Bitmap newBitmap(int width, int height, Bitmap.Config config) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, config);
        bitmap.setDensity(Bitmap.DENSITY_NONE);
        return bitmap;
    }

    private void drawInk(Canvas canvas, RectF area) {
        for (Stroke stroke : file.strokes) {
            if (RectF.intersects(stroke.bounds, area)) stroke.draw(canvas, ink);
        }
    }

    private void drawButton(Canvas canvas, RectF bounds, String label, boolean held) {
        ui.setStyle(Paint.Style.FILL);
        ui.setColor(held ? Color.BLACK : Color.WHITE);
        canvas.drawRoundRect(bounds, 5 * dp, 5 * dp, ui);
        outline(false);
        canvas.drawRoundRect(bounds, 5 * dp, 5 * dp, ui);
        ui.setStyle(Paint.Style.FILL);
        ui.setColor(held ? Color.WHITE : Color.BLACK);
        ui.setTextSize(18 * dp);
        ui.setTextAlign(Paint.Align.CENTER);
        canvas.drawText(label, bounds.centerX(), bounds.centerY() - (ui.ascent() + ui.descent()) / 2, ui);
    }

    private void outline(boolean dashed) {
        ui.setColor(Color.BLACK);
        ui.setStyle(Paint.Style.STROKE);
        ui.setStrokeWidth(1.25f * dp);
        ui.setPathEffect(dashed ? dashes : null);
    }

    private void drawLasso(Canvas canvas) {
        guide.rewind();
        Sample first = activeStroke.points.get(0);
        guide.moveTo(screenX(first.x), screenY(first.y));
        for (Sample p : activeStroke.points) guide.lineTo(screenX(p.x), screenY(p.y));
        outline(true);
        canvas.drawPath(guide, ui);
        ui.setPathEffect(null);
    }

    private void selectionOnScreen() {
        float padding = 10 * dp;
        screenSelection.set(screenX(selectionBounds.left) - padding,
                screenY(selectionBounds.top) - padding, screenX(selectionBounds.right) + padding,
                screenY(selectionBounds.bottom) + padding);
    }

    private void selectionPoints(boolean transforming) {
        selectionOnScreen();
        float left = screenSelection.left, top = screenSelection.top;
        float right = screenSelection.right, bottom = screenSelection.bottom;
        float middle = screenSelection.centerX(), rotateY = top - 24 * dp;
        float[] points = selectionPoints;
        points[0] = points[6] = left;
        points[1] = points[3] = points[9] = top;
        points[2] = points[4] = right;
        points[5] = points[7] = bottom;
        points[8] = points[10] = middle;
        points[11] = rotateY;
        if (transforming) {
            for (int i = 0; i < points.length; i += 2) {
                points[i] = worldX(points[i]);
                points[i + 1] = worldY(points[i + 1]);
            }
            preview.mapPoints(points);
            for (int i = 0; i < points.length; i += 2) {
                points[i] = screenX(points[i]);
                points[i + 1] = screenY(points[i + 1]);
            }
        }
    }

    private void selectionDamage(boolean transforming, Rect result) {
        selectionPoints(transforming);
        float left = Float.POSITIVE_INFINITY, top = Float.POSITIVE_INFINITY;
        float right = Float.NEGATIVE_INFINITY, bottom = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < selectionPoints.length; i += 2) {
            left = Math.min(left, selectionPoints[i]);
            top = Math.min(top, selectionPoints[i + 1]);
            right = Math.max(right, selectionPoints[i]);
            bottom = Math.max(bottom, selectionPoints[i + 1]);
        }
        float padding = 9 * dp;
        result.set((int) Math.floor(left - padding), (int) Math.floor(top - padding),
                (int) Math.ceil(right + padding), (int) Math.ceil(bottom + padding));
        if (!result.intersect(0, 0, getWidth(), getHeight())) result.setEmpty();
    }

    private void drawSelection(Canvas canvas, boolean transforming) {
        selectionPoints(transforming);
        float[] points = selectionPoints;
        guide.rewind();
        guide.moveTo(points[0], points[1]);
        for (int i = 2; i < 8; i += 2) guide.lineTo(points[i], points[i + 1]);
        guide.close();
        outline(true);
        canvas.drawPath(guide, ui);
        outline(false);
        canvas.drawLine(points[8], points[9], points[10], points[11], ui);
        ui.setStyle(Paint.Style.FILL);
        canvas.drawCircle(points[10], points[11], 7 * dp, ui);
        canvas.drawRect(points[4] - 7 * dp, points[5] - 7 * dp,
                points[4] + 7 * dp, points[5] + 7 * dp, ui);
    }

    @Override public boolean onHoverEvent(MotionEvent event) {
        return isPen(event, 0) || super.onHoverEvent(event);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int index = event.getActionIndex();
        int id = event.getPointerId(index);
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                if (!isPen(event, index) && !hasActivePenContact()) {
                    // Start with fresh pointer IDs even if the previous stream lost its up event.
                    endNavigation();
                    clearFingerContacts();
                    showControls();
                }
                // Fall through to handle the contact itself.
            case MotionEvent.ACTION_POINTER_DOWN:
                if (isPen(event, index) && pen == NONE && penButtonPointer == NONE) {
                    for (int i = 0; i < event.getPointerCount(); i++) {
                        if (!isPen(event, i)) ignoredFingers.put(event.getPointerId(i), true);
                    }
                    endNavigation();
                    removeCallbacks(refreshPanel);
                    if (display != null) display.resumeMotion();
                    Gesture button = buttonAt(event.getX(index), event.getY(index));
                    if (button == null) startPen(event, index);
                    else {
                        penButtonPointer = id;
                        penButton = button;
                        showControls();
                        listener.onChange(false);
                    }
                } else if (!isPen(event, index)) {
                    float x = event.getX(index), y = event.getY(index);
                    boolean broadContact = event.getTouchMajor(index) > 60 * dp;
                    if (!broadContact && eraserButton.contains(x, y) && eraser == NONE) {
                        eraser = id;
                        if (pen == NONE) tapCandidate = id;
                        showControls();
                    } else if (!broadContact && lassoButton.contains(x, y) && lasso == NONE) {
                        lasso = id;
                        if (pen == NONE) tapCandidate = id;
                        showControls();
                    } else if (hasActivePenContact() || broadContact) {
                        // Reject palms and contacts during writing for the life of that pointer.
                        ignoredFingers.put(id, true);
                    } else {
                        interruptedTool = null;
                    }
                    if (pen == NONE) updateNavigation(event, NONE, false);
                    syncFirmwarePen();
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (pen != NONE) {
                    int pointer = event.findPointerIndex(pen);
                    if (pointer >= 0 && event.getDeviceId() == penDevice && isPen(event, pointer)) {
                        if (!isTransform()) {
                            for (int i = 0; i < event.getHistorySize(); i++) {
                                sample(event.getHistoricalX(pointer, i), event.getHistoricalY(pointer, i),
                                        event.getHistoricalPressure(pointer, i));
                                if (penTrace != null) {
                                    penTrace.add(event.getHistoricalX(pointer, i) + screenOrigin[0],
                                            event.getHistoricalY(pointer, i) + screenOrigin[1],
                                            event.getHistoricalPressure(pointer, i),
                                            event.getHistoricalAxisValue(MotionEvent.AXIS_TILT, pointer, i),
                                            event.getHistoricalOrientation(pointer, i),
                                            event.getHistoricalEventTime(i));
                                }
                            }
                        }
                        sample(event.getX(pointer), event.getY(pointer), event.getPressure(pointer));
                        recordPenSample(event, pointer, event.getPressure(pointer));
                        if (!firmwareStroke) showPenPreview();
                    }
                } else if (penButtonPointer == NONE) {
                    updateNavigation(event, NONE, true);
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                if (!isPen(event, index) && !hasActivePenContact() && navSecond != NONE
                        && (event.getFlags() & MotionEvent.FLAG_CANCELED) == 0) {
                    // Android can deliver the last movement only on pointer-up.
                    updateNavigation(event, NONE, true);
                }
                boolean modifierReleased = id == eraser || id == lasso;
                if (id == penButtonPointer && isPen(event, index)) {
                    Gesture button = penButton;
                    penButtonPointer = NONE;
                    penButton = null;
                    if ((event.getFlags() & MotionEvent.FLAG_CANCELED) == 0
                            && buttonAt(event.getX(index), event.getY(index)) == button) toggleTool(button);
                    showControls();
                    schedulePanelCleanup();
                    listener.onChange(false);
                } else if (id == pen && event.getDeviceId() == penDevice) {
                    boolean cancelled = (event.getFlags() & MotionEvent.FLAG_CANCELED) != 0;
                    if (!cancelled) {
                        sample(event.getX(index), event.getY(index), lastPressure);
                        recordPenSample(event, index, lastPressure);
                    }
                    finishPen(cancelled);
                }
                if (id == tapCandidate) {
                    RectF button = id == eraser ? eraserButton : lassoButton;
                    if ((event.getFlags() & MotionEvent.FLAG_CANCELED) == 0
                            && button.contains(event.getX(index), event.getY(index))) {
                        Gesture tool = id == eraser ? Gesture.ERASE : Gesture.LASSO;
                        toggleTool(tool);
                    }
                    tapCandidate = NONE;
                }
                if (id == eraser) eraser = NONE;
                if (id == lasso) lasso = NONE;
                ignoredFingers.delete(id);
                if (pen == NONE && penButtonPointer == NONE) updateNavigation(event, id, false);
                syncFirmwarePen();
                if (modifierReleased) {
                    if (!firmwareStroke) showControls();
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                cancelTouch(event);
                break;
        }
        return true;
    }

    private boolean hasActivePenContact() { return pen != NONE || penButtonPointer != NONE; }

    private Gesture buttonAt(float x, float y) {
        if (eraserButton.contains(x, y)) return Gesture.ERASE;
        if (lassoButton.contains(x, y)) return Gesture.LASSO;
        return null;
    }

    private void toggleTool(Gesture tool) {
        tapTool = tapTool == tool ? null : tool;
        interruptedTool = null;
    }

    private void cancelTouch(MotionEvent event) {
        if (pen != NONE && event.getDeviceId() == penDevice) {
            // Real pen samples remain valid when Android changes the active touch device.
            finishPen(gesture != Gesture.INK);
        }
        if (penButtonPointer != NONE && isPen(event, 0)) {
            penButtonPointer = NONE;
            penButton = null;
        }
        Gesture held = eraser != NONE ? Gesture.ERASE : lasso != NONE ? Gesture.LASSO : null;
        clearFingerContacts();
        endNavigation();
        if (held != null && !hasActivePenContact()) {
            // The Nomad may cancel the finger stream just before delivering the pen down.
            interruptedTool = held;
            interruptionExpiry = SystemClock.uptimeMillis() + 1500;
            postDelayed(() -> {
                syncFirmwarePen();
                if (!firmwareStroke) showControls();
            }, 1500);
        }
        syncFirmwarePen();
        if (!firmwareStroke) showControls();
    }

    private void clearFingerContacts() {
        eraser = lasso = tapCandidate = NONE;
        ignoredFingers.clear();
    }

    private static boolean isPen(MotionEvent event, int pointer) {
        int tool = event.getToolType(pointer);
        return tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER;
    }

    private static boolean isLoop(Gesture tool) {
        return tool == Gesture.LASSO || tool == Gesture.ERASE;
    }

    private void startPen(MotionEvent event, int pointer) {
        removeCallbacks(repaintInk);
        selectionSurface.clearSelection();
        Gesture tool = selectedTool();
        interruptedTool = null;
        tapCandidate = NONE;
        pen = event.getPointerId(pointer);
        penDevice = event.getDeviceId();
        float x = event.getX(pointer), y = event.getY(pointer);
        previousPreview.setEmpty();
        if (hasSelection()) selectionDamage(false, previousPreview);
        gesture = Gesture.INK;
        if (tool == Gesture.ERASE || event.getToolType(pointer) == MotionEvent.TOOL_TYPE_ERASER) {
            clearSelection();
            gesture = Gesture.ERASE;
        } else if (tool == Gesture.LASSO) {
            clearSelection();
            gesture = Gesture.LASSO;
        } else if (!hasSelection() || !startTransform(x, y)) {
            clearSelection();
        }
        if (gesture == Gesture.INK || gesture == Gesture.LASSO || gesture == Gesture.ERASE) {
            activeStroke = gesture == Gesture.INK ? new Stroke(penSettings.nibAngle()) : new Stroke();
            strokeStart = event.getEventTime();
        }
        if (activeStroke != null && firmwarePen != null && !cameraChanged
                && event.getToolType(pointer) != MotionEvent.TOOL_TYPE_ERASER
                && !eraserButton.contains(x, y) && !lassoButton.contains(x, y)) {
            firmwareStroke = firmwarePen.isReady(penSettings, isLoop(gesture));
            if (firmwareStroke) {
                firmwarePen.markInk();
                if (isLoop(gesture)) Log.d("InfiniCanvasPen", "DrawPath loop preview: " + gesture);
            } else pauseFirmwarePen();
        } else {
            pauseFirmwarePen();
        }
        if (firmwareStroke && gesture == Gesture.INK && replay != null
                && getWidth() == PenReplayService.WIDTH) {
            getLocationOnScreen(screenOrigin);
            penTrace = new PenReplay.Trace();
            recordPenSample(event, pointer, event.getPressure(pointer));
        }
        sample(x, y, event.getPressure(pointer));
        if (isTransform()) {
            captureTransformBitmaps();
            // Arbitrary angles go through Canvas so they use the same matrix as the saved ink.
            if (gesture != Gesture.ROTATE) {
                updateSurfacePose();
                surfaceTransform = selectionSurface.showSelection(transformInk, surfacePose);
            } else Log.d("InfiniCanvasSelection", "Canvas rotation preview started");
            selectionDamage(true, previousPreview);
            invalidate(previousPreview);
        } else if (!firmwareStroke) showPenPreview();
        listener.onChange(false);
    }

    private void recordPenSample(MotionEvent event, int pointer, float pressure) {
        if (penTrace == null) return;
        penTrace.add(event.getX(pointer) + screenOrigin[0], event.getY(pointer) + screenOrigin[1],
                pressure, event.getAxisValue(MotionEvent.AXIS_TILT, pointer),
                event.getOrientation(pointer), event.getEventTime());
    }

    private void replayStroke(Stroke stroke) {
        if (penTrace == null) return;
        float originX = worldX(-screenOrigin[0]), originY = worldY(-screenOrigin[1]);
        float scale = 1 / file.zoom;
        stroke.startOutline(4 * scale);
        replay.submit(penTrace, penSettings, outline -> {
            if (!Stroke.validOutline(outline)) return;
            for (int i = 0; i < outline.length;) {
                int end = i + 1 + (int) outline[i];
                for (i++; i < end; i += 2) {
                    outline[i] = originX + outline[i] * scale;
                    outline[i + 1] = originY + outline[i + 1] * scale;
                    if (!stroke.bounds.contains(outline[i], outline[i + 1])) return;
                }
            }
            stroke.installOutline(outline);
            invalidateInk();
            if (inkDamage.isEmpty() && !firmwareStroke && !isTransform()) invalidate();
            listener.onChange(true);
        });
    }

    private void syncFirmwarePen() {
        if (firmwarePen == null || pen != NONE) return;
        if (penMenuOpen || !hasWindowFocus() || navigating || (hasSelection() && !isLoop(selectedTool()))) {
            pauseFirmwarePen();
        } else if (getWidth() > 0 && getHeight() > 0) {
            firmwarePen.prepare(this, eraserButton, lassoButton, penSettings, isLoop(selectedTool()));
        }
    }

    private void pauseFirmwarePen() {
        if (firmwarePen == null) return;
        Rect redraw = takeFirmwareDamage();
        boolean panning = navigating;
        firmwarePen.stop(redraw.isEmpty() ? null : () -> post(() -> {
            if (panning) {
                if (firmwareStroke || !inkDamage.isEmpty()) return;
                // Draw the current viewport after DrawPath clears its screen-space ink.
                if (display != null) display.resumeMotion();
                invalidate();
            } else {
                invalidate(redraw);
            }
        }));
    }

    private void clearFirmwareInk() {
        if (firmwarePen == null || inkDamage.isEmpty()) return;
        Rect redraw = takeFirmwareDamage();
        firmwarePen.clearInk(() -> post(() -> {
            if (navigating) invalidate();
            else invalidate(redraw);
        }));
    }

    private Rect takeFirmwareDamage() {
        Rect redraw = new Rect(inkDamage);
        inkDamage.setEmpty();
        return redraw;
    }

    private void redrawAfterSystemRefresh(boolean clearStrokeTail) {
        if (clearStrokeTail) {
            // Ink drawn after the system clear can still be on the firmware layer.
            clearFirmwareInk();
        } else {
            firmwarePen.overlayClearedBySystem();
            inkDamage.setEmpty();
        }
        if (display != null) display.resumeMotion();
        postInvalidateOnAnimation();
    }

    private boolean showsTool(Gesture tool) {
        return selectedTool() == tool || gesture == tool || penButton == tool;
    }

    private void showControls() {
        boolean erase = showsTool(Gesture.ERASE);
        boolean select = showsTool(Gesture.LASSO);
        if (erase == shownErase && select == shownLasso) return;
        damage.setEmpty();
        if (erase != shownErase) includeButton(eraserButton);
        if (select != shownLasso) includeButton(lassoButton);
        shownErase = erase;
        shownLasso = select;
        present(damage, true);
    }

    private void includeButton(RectF button) {
        damage.union((int) button.left - 3, (int) button.top - 3,
                (int) button.right + 3, (int) button.bottom + 3);
    }

    private void boundsOnScreen(RectF world, float padding, Rect result) {
        result.setEmpty();
        if (world.isEmpty()) return;
        result.set((int) Math.floor(screenX(world.left) - padding),
                (int) Math.floor(screenY(world.top) - padding),
                (int) Math.ceil(screenX(world.right) + padding),
                (int) Math.ceil(screenY(world.bottom) + padding));
        if (!result.intersect(0, 0, getWidth(), getHeight())) result.setEmpty();
    }

    private void showPenPreview() {
        if (isTransform()) {
            selectionDamage(true, damage);
            if (surfaceTransform) {
                updateSurfacePose();
                surfaceTransform = selectionSurface.moveSelection(surfacePose);
                if (surfaceTransform) {
                    // The compositor sees the new transform without drawing the canvas View.
                    pendingClean.union(damage);
                    previousPreview.set(damage);
                    return;
                }
            }
        } else if (activeStroke != null) {
            boundsOnScreen(activeStroke.bounds, 5 * dp, damage);
        } else {
            return;
        }
        int left = damage.left, top = damage.top, right = damage.right, bottom = damage.bottom;
        damage.union(previousPreview);
        previousPreview.set(left, top, right, bottom);
        if (isTransform()) invalidate(damage);
        else present(damage, true);
    }

    private void present(Rect region, boolean motion) {
        if (region.isEmpty()) return;
        if (display == null) invalidate(region);
        else if (motion) display.motion(region);
        else display.control(region);
        pendingClean.union(region);
    }

    private void scheduleClean(long delay) {
        removeCallbacks(repaintInk);
        postDelayed(repaintInk, delay);
    }

    private void repaintIdle() {
        if (hasActiveInput()) return;
        if (!pendingClean.isEmpty() && inkDamage.isEmpty()) {
            if (display == null) invalidate(pendingClean);
            else display.clean(pendingClean);
        }
        pendingClean.setEmpty();
        warmPanPreview();
    }

    private void schedulePanelCleanup() {
        removeCallbacks(refreshPanel);
        if (panelNeedsCleanup && !penMenuOpen && !hasActiveInput() && inkDamage.isEmpty()) {
            postDelayed(refreshPanel, PANEL_CLEAN_DELAY_MS);
        }
    }

    private void refreshPanelWhenIdle() {
        if (penMenuOpen || hasActiveInput() || !hasWindowFocus() || !inkDamage.isEmpty()) return;
        panelNeedsCleanup = false;
        repaintIdle();
        if (display != null) display.cleanPanel();
    }

    private void invalidateInk() {
        transformBitmapsReady = false;
        panPreview.discard();
        removeCallbacks(warmPanWhenIdle);
        postDelayed(warmPanWhenIdle, PAN_PREVIEW_DELAY_MS);
    }

    private Gesture selectedTool() {
        if (eraser != NONE) return Gesture.ERASE;
        if (lasso != NONE) return Gesture.LASSO;
        if (interruptedTool != null && SystemClock.uptimeMillis() < interruptionExpiry) return interruptedTool;
        return tapTool;
    }

    private boolean startTransform(float x, float y) {
        selectionOnScreen();
        float target = 20 * dp;
        if (distance(x - screenSelection.centerX(), y - (screenSelection.top - 24 * dp)) <= target) {
            gesture = Gesture.ROTATE;
        } else if (distance(x - screenSelection.right, y - screenSelection.bottom) <= target) {
            gesture = Gesture.RESIZE;
        } else if (screenSelection.contains(x, y)) {
            gesture = Gesture.MOVE;
        } else {
            return false;
        }
        startX = worldX(x);
        startY = worldY(y);
        pivotX = gesture == Gesture.RESIZE ? worldX(screenSelection.left) : selectionBounds.centerX();
        pivotY = gesture == Gesture.RESIZE ? worldY(screenSelection.top) : selectionBounds.centerY();
        resizeDistance = Math.max(1, distance(startX - pivotX, startY - pivotY));
        preview.reset();
        transformBitmapsReady = false;
        previewScale = 1;
        return true;
    }

    private boolean isTransform() {
        return gesture == Gesture.MOVE || gesture == Gesture.ROTATE || gesture == Gesture.RESIZE;
    }

    private void sample(float screenX, float screenY, float pressure) {
        float x = worldX(screenX), y = worldY(screenY);
        switch (gesture) {
            case INK:
            case LASSO:
            case ERASE:
                lastPressure = pressure;
                if (!activeStroke.points.isEmpty()) {
                    Sample previous = activeStroke.points.get(activeStroke.points.size() - 1);
                    float step = gesture == Gesture.INK ? 0.32f : 1.5f;
                    if (distance(x - previous.x, y - previous.y) * file.zoom < step * dp) break;
                }
                float screenWidth = gesture == Gesture.INK ? penSettings.screenWidth(pressure) : dp;
                activeStroke.add(new Sample(x, y, screenWidth / file.zoom));
                break;
            case MOVE:
                preview.setTranslate(x - startX, y - startY);
                break;
            case ROTATE:
                if (distance(x - pivotX, y - pivotY) < 8 * dp / file.zoom) break;
                double from = Math.atan2(startY - pivotY, startX - pivotX);
                double to = Math.atan2(y - pivotY, x - pivotX);
                preview.setRotate((float) Math.toDegrees(to - from), pivotX, pivotY);
                break;
            case RESIZE:
                previewScale = clamp(distance(x - pivotX, y - pivotY) / resizeDistance, 0.10f, 10f);
                preview.setScale(previewScale, previewScale, pivotX, pivotY);
                break;
        }
    }

    private boolean eraseLoop() {
        if (activeStroke.points.size() < 3) return false;
        Set<Stroke> removed = new HashSet<>();
        for (Stroke stroke : file.strokes) {
            if (InkGeometry.intersectsLasso(stroke, activeStroke)) {
                erasedBounds.union(stroke.bounds);
                removed.add(stroke);
            }
        }
        if (removed.isEmpty()) return false;
        remember(snapshot());
        file.strokes.removeAll(removed);
        return true;
    }

    private void finishPen(boolean cancelled) {
        erasedBounds.setEmpty();
        boolean mutated = false;
        boolean transformedInSurface = surfaceTransform;
        if (transformedInSurface && !cancelled) {
            updateSurfacePose();
            selectionSurface.moveSelection(surfacePose);
        }
        boolean nativeLoop = firmwareStroke && isLoop(gesture);
        boolean keepLiveInk = firmwareStroke && !nativeLoop && !cancelled;
        if (firmwareStroke && activeStroke != null) {
            boundsOnScreen(activeStroke.bounds, 8 * dp, damage);
            inkDamage.union(damage);
        }
        if (!cancelled) {
            if (gesture == Gesture.INK) {
                remember(snapshot());
                if (!applyScribble()) {
                    if (keepLiveInk) replayStroke(activeStroke);
                    file.strokes.add(activeStroke);
                } else {
                    pauseFirmwarePen();
                    keepLiveInk = false;
                }
                mutated = true;
            } else if (gesture == Gesture.ERASE) {
                mutated = eraseLoop();
            } else if (gesture == Gesture.LASSO && activeStroke.points.size() >= 3) {
                for (Stroke stroke : file.strokes) {
                    if (InkGeometry.intersectsLasso(stroke, activeStroke)) selection.add(stroke);
                }
                updateSelectionBounds();
                if (tapTool == Gesture.LASSO && hasSelection()) tapTool = null;
            } else if (isTransform() && !preview.isIdentity()) {
                remember(snapshot());
                Set<Stroke> transformed = new HashSet<>();
                for (int i = 0; i < file.strokes.size(); i++) {
                    Stroke original = file.strokes.get(i);
                    if (!selection.contains(original)) continue;
                    Stroke result = original.transformed(preview, previewScale);
                    file.strokes.set(i, result);
                    transformed.add(result);
                }
                selection.clear();
                selection.addAll(transformed);
                updateSelectionBounds();
                mutated = true;
                panelNeedsCleanup = true;
            }
        }
        if (firmwareStroke) {
            if (cancelled && !nativeLoop) pauseFirmwarePen();
            firmwareStroke = false;
        }
        if (!keepLiveInk && !cancelled && gesture == Gesture.INK && erasedBounds.isEmpty()) {
            boundsOnScreen(activeStroke.bounds, 5 * dp, damage);
            previousPreview.union(damage);
        }
        if (mutated) invalidateInk();
        gesture = null;
        pen = NONE;
        penDevice = NONE;
        activeStroke = null;
        penTrace = null;
        surfaceTransform = false;
        if (!keepLiveInk) {
            damage.set(previousPreview);
            if (hasSelection()) {
                selectionDamage(false, previousPreview);
                damage.union(previousPreview);
            }
            if (!erasedBounds.isEmpty()) {
                boundsOnScreen(erasedBounds, 6 * dp, previousPreview);
                damage.union(previousPreview);
            }
            if (nativeLoop) {
                damage.union(inkDamage);
                clearFirmwareInk();
            }
            if (transformedInSurface) {
                invalidate(damage);
                selectionSurface.clearAfterDraw(this);
            } else present(damage, false);
            scheduleClean(220);
        }
        if (!keepLiveInk) showControls();
        if (refreshDuringStroke) {
            refreshDuringStroke = false;
            redrawAfterSystemRefresh(true);
        }
        schedulePanelCleanup();
        listener.onChange(mutated);
    }

    private boolean applyScribble() {
        float unit = dp / file.zoom;
        if (SystemClock.uptimeMillis() - strokeStart > 1850 || !InkGeometry.isScribble(activeStroke, unit)) {
            return false;
        }
        List<Sample> points = activeStroke.points;
        ArrayList<InkGeometry.Sweep> sweeps = new ArrayList<>(points.size() - 1);
        for (int i = 1; i < points.size(); i++) {
            sweeps.add(new InkGeometry.Sweep(points.get(i - 1), points.get(i), 3.25f * unit));
        }
        return file.strokes.removeIf(stroke -> {
            for (InkGeometry.Sweep sweep : sweeps) {
                if (sweep.hits(stroke)) {
                    erasedBounds.union(stroke.bounds);
                    return true;
                }
            }
            return false;
        });
    }

    private void updateSelectionBounds() {
        selectionBounds.setEmpty();
        for (Stroke stroke : selection) selectionBounds.union(stroke.bounds);
    }

    private void clearSelection() {
        selection.clear();
        selectionBounds.setEmpty();
    }

    private List<Stroke> snapshot() {
        return new ArrayList<>(file.strokes);
    }

    private void restore(List<Stroke> strokes) {
        file.strokes.clear();
        file.strokes.addAll(strokes);
    }

    private void remember(List<Stroke> strokes) {
        if (history.size() == HISTORY_LIMIT) history.removeFirst();
        history.addLast(strokes);
    }

    private void updateNavigation(MotionEvent event, int lifted, boolean move) {
        int first = NONE, second = NONE, firstIndex = 0, secondIndex = 0;
        for (int i = 0; i < event.getPointerCount(); i++) {
            int id = event.getPointerId(i);
            if (id == lifted || id == eraser || id == lasso || ignoredFingers.get(id) || isPen(event, i)) continue;
            if (first == NONE) {
                first = id;
                firstIndex = i;
            } else {
                second = id;
                secondIndex = i;
                break;
            }
        }
        if (first == NONE) {
            endNavigation();
            return;
        }
        float x = event.getX(firstIndex), y = event.getY(firstIndex), span = 0;
        if (second != NONE) {
            float x2 = event.getX(secondIndex), y2 = event.getY(secondIndex);
            span = Math.max(8 * dp, distance(x2 - x, y2 - y));
            x = (x + x2) / 2;
            y = (y + y2) / 2;
        }
        boolean sameContacts = first == navFirst && second == navSecond
                || second != NONE && first == navSecond && second == navFirst;
        if (!sameContacts || !move) {
            boolean started = navFirst == NONE && pen == NONE;
            navFirst = first;
            navSecond = second;
            if (started) {
                removeCallbacks(repaintInk);
                removeCallbacks(refreshPanel);
                if (display != null) display.resumeMotion();
                listener.onChange(false);
            }
        } else if (second != NONE) {
            float drift = distance(x - navX, y - navY);
            if (!navigating && drift < Math.min(3 * dp, touchSlop)
                    && Math.abs(span - navSpan) < touchSlop) return;
            if (drift > 0 || span != navSpan) {
                if (!navigating) {
                    navigating = true;
                    removeCallbacks(repaintInk);
                    pauseFirmwarePen();
                    panInkBounds.set(file.inkBounds());
                }
                cameraChanged = true;
                boundsOnScreen(panInkBounds, hasSelection() ? 42 * dp : 6 * dp, previousPreview);
                float anchorX = worldX(navX), anchorY = worldY(navY);
                file.zoom = clamp(file.zoom * span / navSpan, MIN_ZOOM, MAX_ZOOM);
                file.centerX = anchorX - (x - getWidth() / 2f) / file.zoom;
                file.centerY = anchorY - (y - getHeight() / 2f) / file.zoom;
                boundsOnScreen(panInkBounds, hasSelection() ? 42 * dp : 6 * dp, damage);
                damage.union(previousPreview);
                present(damage, true);
            }
        }
        navX = x;
        navY = y;
        navSpan = span;
    }

    private void endNavigation() {
        boolean hadFingers = navFirst != NONE;
        navFirst = navSecond = NONE;
        navigating = false;
        if (cameraChanged) {
            cameraChanged = false;
            panelNeedsCleanup = true;
            if (!pendingClean.isEmpty()) invalidate(pendingClean);
            scheduleClean(PAN_CLEAN_DELAY_MS);
            listener.onChange(true);
        } else if (hadFingers) {
            if (!pendingClean.isEmpty()) scheduleClean(PAN_CLEAN_DELAY_MS);
            listener.onChange(false);
        }
        if (hadFingers) schedulePanelCleanup();
    }

    private void changed(boolean saveRequested) {
        invalidate();
        listener.onChange(saveRequested);
    }

    private float worldX(float x) { return (x - getWidth() / 2f) / file.zoom + file.centerX; }
    private float worldY(float y) { return (y - getHeight() / 2f) / file.zoom + file.centerY; }
    private float screenX(float x) { return (x - file.centerX) * file.zoom + getWidth() / 2f; }
    private float screenY(float y) { return (y - file.centerY) * file.zoom + getHeight() / 2f; }
    private static float clamp(float value, float min, float max) { return Math.max(min, Math.min(max, value)); }
}
