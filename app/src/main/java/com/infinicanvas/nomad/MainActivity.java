package com.infinicanvas.nomad;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String TAG = "InfiniCanvas";
    private static final String OPEN_FILE = "openCanvas";
    private static final int MAX_JPG_SIDE = 4096;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable autosave = this::saveCanvas;
    private final ExecutorService exporter = Executors.newSingleThreadExecutor();
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private File directory;
    private CanvasFile file;
    private InkView inkView;
    private PenSettings penSettings;
    private SharedPreferences preferences;
    private Button undo, delete, penMenuButton;
    private FrameLayout penMenuLayer;
    private final Button[] styleButtons = new Button[PenSettings.Style.values().length];
    private final Button[] thicknessButtons = new Button[PenSettings.Thickness.values().length];
    private boolean dirty;
    private int openRequest;

    @Override public void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    android.Manifest.permission.READ_EXTERNAL_STORAGE
            }, 100);
        }
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().setNavigationBarColor(Color.WHITE);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        preferences = getPreferences(MODE_PRIVATE);
        PenSettings.Style style = PenSettings.Style.fromId(preferences.getInt("pen_type", 10));
        penSettings = new PenSettings(style, savedThickness(style));
        directory = new File(getFilesDir(), "canvases");
        if (!directory.isDirectory() && !directory.mkdirs()) message("Could not create canvas storage.");
        String openId = savedState == null ? null : savedState.getString(OPEN_FILE);
        if (openId == null) showFiles();
        else openCanvas(new File(directory, openId + ".ink"));
    }

    @Override protected void onPause() {
        if (inkView != null) inkView.finishInput();
        saveCanvas();
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (file != null) outState.putString(OPEN_FILE, file.id);
    }

    @Override protected void onDestroy() {
        handler.removeCallbacks(autosave);
        exporter.shutdown();
        loader.shutdown();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (file == null) super.onBackPressed();
        else if (penMenuLayer.getVisibility() == View.VISIBLE) setPenMenuVisible(false);
        else leaveCanvas();
    }

    private void leaveCanvas() {
        InkView leaving = inkView;
        leaving.finishInput();
        leaving.afterPendingInk(() -> {
            if (inkView == leaving && saveCanvas()) showFiles();
        });
    }

    private void showFiles() {
        openRequest++;
        file = null;
        inkView = null;
        penMenuLayer = null;
        LinearLayout root = column();
        LinearLayout heading = row(20);
        TextView title = label("Canvases", 26, true);
        heading.addView(title, weighted());
        heading.addView(button("New canvas", this::askForName));
        root.addView(heading);
        root.addView(divider());

        ScrollView scroll = new ScrollView(this);
        LinearLayout list = column();
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        List<CanvasFile.Entry> entries = CanvasFile.list(directory);
        if (entries.isEmpty()) {
            TextView empty = label("No canvases yet", 17, false);
            empty.setPadding(dp(20), dp(24), dp(20), 0);
            list.addView(empty);
        }
        for (CanvasFile.Entry entry : entries) {
            LinearLayout item = row(20);
            TextView name = label(entry.name, 18, false);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            name.setGravity(Gravity.CENTER_VERTICAL);
            name.setMinHeight(dp(54));
            name.setOnClickListener(view -> openCanvas(entry.path));
            item.addView(name, weighted());
            item.addView(button("Export JPG", () -> export(entry)));
            item.addView(button("Delete", () -> confirmDelete(entry)));
            list.addView(item);
            list.addView(divider());
        }
        setContentView(root);
    }

    private void confirmDelete(CanvasFile.Entry entry) {
        new AlertDialog.Builder(this)
                .setTitle("Delete canvas?")
                .setMessage("“" + entry.name + "” will be permanently deleted.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (dialog, which) -> {
                    try {
                        entry.delete();
                        showFiles();
                    } catch (IOException error) {
                        report("Could not delete canvas.", error);
                    }
                }).show();
    }

    private void askForName() {
        EditText input = new EditText(this);
        input.setSingleLine();
        input.setTextColor(Color.BLACK);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(100)});
        input.setHint("Canvas name");
        LinearLayout field = column();
        field.setPadding(dp(24), 0, dp(24), 0);
        field.addView(input);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("New canvas").setView(field)
                .setNegativeButton("Cancel", null).setPositiveButton("Create", (ignored, which) -> {
                    String name = input.getText().toString().trim();
                    CanvasFile created = new CanvasFile(name.isEmpty() ? "Untitled" : name);
                    try {
                        created.save(directory);
                        showCanvas(created);
                    } catch (IOException error) {
                        report("Could not create canvas.", error);
                    }
                }).create();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        input.requestFocus();
        dialog.show();
    }

    private void openCanvas(File path) {
        int request = ++openRequest;
        loader.execute(() -> {
            try {
                CanvasFile opened = CanvasFile.load(path);
                runOnUiThread(() -> {
                    if (!isDestroyed() && request == openRequest) showCanvas(opened);
                });
            } catch (IOException error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || request != openRequest) return;
                    showFiles();
                    report("Could not open canvas.", error);
                });
            }
        });
    }

    private void showCanvas(CanvasFile opened) {
        openRequest++;
        file = opened;
        dirty = false;
        LinearLayout root = column();
        LinearLayout toolbar = row(8);
        toolbar.addView(button("Files", this::leaveCanvas));
        TextView title = label(file.name, 16, true);
        title.setGravity(Gravity.CENTER);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(dp(8), 0, dp(8), 0);
        toolbar.addView(title, weighted());
        penMenuButton = downButton("Pen", () -> setPenMenuVisible(penMenuLayer.getVisibility() != View.VISIBLE));
        toolbar.addView(penMenuButton);
        delete = button("Delete", () -> inkView.deleteSelection());
        toolbar.addView(delete);
        undo = button("Undo", () -> inkView.undo());
        toolbar.addView(undo);
        root.addView(toolbar);
        root.addView(divider());
        FrameLayout content = new FrameLayout(this);
        SelectionSurface selectionSurface = new SelectionSurface(this);
        inkView = new InkView(this, file, this::canvasChanged, selectionSurface, penSettings);
        content.addView(inkView, new FrameLayout.LayoutParams(-1, -1));
        content.addView(selectionSurface, new FrameLayout.LayoutParams(-1, -1));
        penMenuLayer = createPenMenu();
        content.addView(penMenuLayer, new FrameLayout.LayoutParams(-1, -1));
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        canvasChanged(false);
        setContentView(root);
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private FrameLayout createPenMenu() {
        FrameLayout layer = new FrameLayout(this);
        layer.setVisibility(View.GONE);
        LinearLayout panel = column();
        panel.setPadding(dp(8), dp(8), dp(8), dp(8));
        panel.setBackground(buttonBorder(Color.WHITE));
        // Consume touches on the panel's padding as well as on its buttons.
        panel.setOnTouchListener((view, event) -> true);
        layer.setOnHoverListener((view, event) -> true);
        layer.setOnTouchListener((view, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                panel.setVisibility(View.INVISIBLE);
                penMenuButton.setSelected(false);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                setPenMenuVisible(false);
                panel.setVisibility(View.VISIBLE);
            }
            return true;
        });

        LinearLayout choices = null;
        for (PenSettings.Style style : PenSettings.Style.values()) {
            if (style.ordinal() % 2 == 0) {
                choices = new LinearLayout(this);
                panel.addView(choices);
            }
            styleButtons[style.ordinal()] = addPenChoice(choices, style.label,
                    () -> usePen(style, savedThickness(style)));
        }
        LinearLayout sizes = new LinearLayout(this);
        panel.addView(sizes);
        for (PenSettings.Thickness thickness : PenSettings.Thickness.values()) {
            thicknessButtons[thickness.ordinal()] = addPenChoice(sizes, thickness.label,
                    () -> usePen(penSettings.style, thickness));
        }
        FrameLayout.LayoutParams bounds = new FrameLayout.LayoutParams(
                dp(282), -2, Gravity.TOP | Gravity.END);
        bounds.setMargins(dp(8), dp(4), dp(8), 0);
        layer.addView(panel, bounds);
        updatePenChoices();
        return layer;
    }

    private Button addPenChoice(LinearLayout row, String title, Runnable action) {
        Button choice = downButton(title, action);
        choice.setMinWidth(0);
        choice.setMinimumWidth(0);
        choice.setPadding(dp(6), 0, dp(6), 0);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        params.setMargins(dp(3), dp(3), dp(3), dp(3));
        row.addView(choice, params);
        return choice;
    }

    private void setPenMenuVisible(boolean open) {
        inkView.setPenMenuOpen(open);
        penMenuLayer.setVisibility(open ? View.VISIBLE : View.GONE);
        penMenuButton.setSelected(open);
        if (open) updatePenChoices();
    }

    private void updatePenChoices() {
        for (PenSettings.Style style : PenSettings.Style.values()) {
            styleButtons[style.ordinal()].setSelected(style == penSettings.style);
        }
        for (PenSettings.Thickness thickness : PenSettings.Thickness.values()) {
            thicknessButtons[thickness.ordinal()].setSelected(thickness == penSettings.thickness);
        }
    }

    private PenSettings.Thickness savedThickness(PenSettings.Style style) {
        return PenSettings.Thickness.fromIndex(preferences.getInt(
                "pen_width_" + style.name(), PenSettings.Thickness.MEDIUM.ordinal()));
    }

    private void usePen(PenSettings.Style style, PenSettings.Thickness thickness) {
        if (penSettings.style == style && penSettings.thickness == thickness) return;
        penSettings = new PenSettings(style, thickness);
        preferences.edit().putInt("pen_type", style.id)
                .putInt("pen_width_" + style.name(), thickness.ordinal()).apply();
        if (inkView != null) inkView.setPenSettings(penSettings);
        updatePenChoices();
    }

    private void canvasChanged(boolean saveRequested) {
        undo.setEnabled(inkView.canUndo());
        undo.setAlpha(inkView.canUndo() ? 1 : 0.45f);
        delete.setVisibility(inkView.hasSelection() ? View.VISIBLE : View.GONE);
        dirty |= saveRequested;
        handler.removeCallbacks(autosave);
        if (dirty && !inkView.hasActiveInput()) handler.postDelayed(autosave, 550);
    }

    private boolean saveCanvas() {
        handler.removeCallbacks(autosave);
        if (!dirty || file == null) return true;
        try {
            file.save(directory);
            dirty = false;
            return true;
        } catch (IOException error) {
            report("Could not save canvas.", error);
            return false;
        }
    }

    private void export(CanvasFile.Entry entry) {
        message("Exporting " + entry.name + "…");
        exporter.execute(() -> {
            try {
                String filename = writeJpg(CanvasFile.load(entry.path));
                runOnUiThread(() -> message("Saved to EXPORT/" + filename));
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> report("Could not export JPG.", error));
            }
        });
    }

    private String writeJpg(CanvasFile export) throws IOException {
        RectF bounds = export.inkBounds();
        if (bounds.isEmpty()) bounds.set(0, 0, 288, 288);
        bounds.inset(-16, -16);
        float scale = Math.min(2, MAX_JPG_SIDE / Math.max(bounds.width(), bounds.height()));
        int width = Math.max(1, (int) Math.ceil(bounds.width() * scale));
        int height = Math.max(1, (int) Math.ceil(bounds.height() * scale));
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        String filename = export.name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_") + ".jpg";
        ContentResolver resolver = getContentResolver();
        Uri image = null;
        boolean published = false;

        try {
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Color.WHITE);
            canvas.scale(scale, scale);
            canvas.translate(-bounds.left, -bounds.top);
            Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
            ink.setColor(Color.BLACK);
            ink.setStrokeCap(Paint.Cap.ROUND);
            for (CanvasFile.Stroke stroke : export.strokes) stroke.draw(canvas, ink);

            // 1. Export directly to Supernote's /sdcard/EXPORT directory
            File exportDir = new File(Environment.getExternalStorageDirectory(), "EXPORT");
            if (!exportDir.isDirectory()) exportDir.mkdirs();
            File outFile = new File(exportDir, filename);

            try (OutputStream stream = new FileOutputStream(outFile)) {
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, 93, stream)) {
                    MediaScannerConnection.scanFile(this, new String[]{outFile.getAbsolutePath()}, new String[]{"image/jpeg"}, null);
                    return outFile.getName();
                }
            } catch (Exception fileError) {
                Log.w(TAG, "Direct write to EXPORT failed, trying MediaStore", fileError);
            }

            // 2. MediaStore fallback if direct file access is restricted
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, "EXPORT");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            try {
                image = resolver.insert(MediaStore.Files.getContentUri("external"), values);
            } catch (Exception ignored) {
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/EXPORT");
                image = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            }
            if (image == null) throw new IOException("Could not create export in EXPORT directory");
            try (OutputStream stream = resolver.openOutputStream(image)) {
                if (stream == null || !bitmap.compress(Bitmap.CompressFormat.JPEG, 93, stream)) {
                    throw new IOException("Could not write the JPEG");
                }
            }
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(image, values, null, null) == 0) throw new IOException("Could not publish the export");
            published = true;
            try (android.database.Cursor row = resolver.query(image,
                    new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
                if (row != null && row.moveToFirst()) filename = row.getString(0);
            }
            return filename;
        } finally {
            bitmap.recycle();
            if (image != null && !published) resolver.delete(image, null, null);
        }
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(Color.WHITE);
        return layout;
    }

    private LinearLayout row(int edge) {
        LinearLayout layout = new LinearLayout(this);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        layout.setPadding(dp(edge), dp(6), dp(edge), dp(6));
        return layout;
    }

    private LinearLayout.LayoutParams weighted() {
        return new LinearLayout.LayoutParams(0, -2, 1);
    }

    private TextView label(String text, int size, boolean bold) {
        TextView label = new TextView(this);
        label.setTextColor(Color.BLACK);
        label.setTextSize(size);
        label.setText(text);
        if (bold) label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return label;
    }

    private Button button(String title, Runnable click) {
        Button button = new Button(this);
        button.setAllCaps(false);
        int[] pressed = {android.R.attr.state_pressed};
        button.setTextColor(new ColorStateList(new int[][]{pressed, new int[0]},
                new int[]{Color.WHITE, Color.BLACK}));
        button.setText(title);
        button.setTextSize(16);
        button.setMinHeight(dp(54));
        button.setMinimumHeight(dp(54));
        button.setMinWidth(dp(76));
        button.setMinimumWidth(dp(76));
        button.setPadding(dp(16), 0, dp(16), 0);
        StateListDrawable background = new StateListDrawable();
        background.addState(pressed, buttonBorder(Color.BLACK));
        background.addState(new int[0], buttonBorder(Color.WHITE));
        button.setBackground(background);
        SupernoteDisplay screen = SupernoteDisplay.forView(button);
        if (screen != null) {
            button.setOnTouchListener((view, event) -> {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP
                        || action == MotionEvent.ACTION_CANCEL) {
                    view.post(() -> screen.motion(new Rect(0, 0, view.getWidth(), view.getHeight())));
                }
                return false;
            });
        }
        button.setOnClickListener(view -> click.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        params.setMarginStart(dp(4));
        button.setLayoutParams(params);
        return button;
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private Button downButton(String title, Runnable click) {
        Button button = button(title, click);
        button.setStateListAnimator(null);
        button.setElevation(0);
        int[] selected = {android.R.attr.state_selected};
        button.setTextColor(new ColorStateList(new int[][]{selected, new int[0]},
                new int[]{Color.WHITE, Color.BLACK}));
        StateListDrawable background = new StateListDrawable();
        background.addState(selected, buttonBorder(Color.BLACK));
        background.addState(new int[0], buttonBorder(Color.WHITE));
        button.setBackground(background);
        button.setOnHoverListener((view, event) -> true);
        button.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) view.performClick();
            return true;
        });
        return button;
    }

    private GradientDrawable buttonBorder(int color) {
        GradientDrawable border = new GradientDrawable();
        border.setColor(color);
        border.setCornerRadius(dp(5));
        border.setStroke(dp(1), Color.BLACK);
        return border;
    }

    private View divider() {
        View divider = new View(this);
        divider.setBackgroundColor(Color.BLACK);
        divider.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(1)));
        return divider;
    }

    private int dp(float pixels) {
        return Math.max(1, Math.round(pixels * getResources().getDisplayMetrics().density));
    }

    private void report(String text, Exception error) {
        Log.e(TAG, text, error);
        message(text);
    }

    private void message(String text) {
        if (!isDestroyed()) Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }
}
