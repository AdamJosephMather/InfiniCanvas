package com.infinicanvas.nomad;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AtomicFile;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

final class CanvasFile {
    private static final int LEGACY_FORMAT = 0x49434631;
    private static final int NIB_FORMAT = 0x49434632;
    private static final int FORMAT = 0x49434633;
    final String id;
    final String name;
    final ArrayList<Stroke> strokes = new ArrayList<>();
    float zoom = 1f;
    float centerX;
    float centerY;

    CanvasFile(String name) {
        this(UUID.randomUUID().toString(), name);
    }

    private CanvasFile(String id, String name) {
        this.id = id;
        this.name = name;
    }

    RectF inkBounds() {
        RectF bounds = new RectF();
        for (Stroke stroke : strokes) bounds.union(stroke.bounds);
        return bounds;
    }

    void save(File directory) throws IOException {
        AtomicFile file = new AtomicFile(new File(directory, id + ".ink"));
        FileOutputStream stream = file.startWrite();
        try {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(stream));
            out.writeInt(FORMAT);
            out.writeUTF(name);
            out.writeFloat(zoom);
            out.writeFloat(centerX);
            out.writeFloat(centerY);
            out.writeInt(strokes.size());
            for (Stroke stroke : strokes) {
                out.writeInt(stroke.points.size());
                out.writeFloat(stroke.nibAngle);
                for (Sample point : stroke.points) {
                    out.writeFloat(point.x);
                    out.writeFloat(point.y);
                    out.writeFloat(point.width);
                }
                float[] outline = stroke.outlineCoordinates();
                out.writeInt(outline == null ? 0 : outline.length);
                if (outline != null) {
                    for (float value : outline) out.writeFloat(value);
                }
            }
            out.flush();
            file.finishWrite(stream);
        } catch (IOException | RuntimeException error) {
            file.failWrite(stream);
            throw error;
        }
    }

    static CanvasFile load(File path) throws IOException {
        try (DataInputStream in = open(path)) {
            int format = readFormat(in);
            String filename = path.getName();
            CanvasFile file = new CanvasFile(filename.substring(0, filename.length() - 4), in.readUTF());
            file.zoom = in.readFloat();
            file.centerX = in.readFloat();
            file.centerY = in.readFloat();
            int count = in.readInt();
            if (count < 0 || count > 1_000_000) throw new IOException("Invalid stroke count");
            for (int i = 0; i < count; i++) {
                int points = in.readInt();
                if (points < 1 || points > 10_000_000) throw new IOException("Invalid point count");
                float nibAngle = format != LEGACY_FORMAT ? in.readFloat() : Float.NaN;
                if (Float.isInfinite(nibAngle)) throw new IOException("Invalid nib angle");
                Stroke stroke = new Stroke(nibAngle);
                for (int j = 0; j < points; j++) {
                    stroke.add(new Sample(in.readFloat(), in.readFloat(), in.readFloat()));
                }
                if (format == FORMAT) {
                    int length = in.readInt();
                    if (length < 0 || length > Stroke.MAX_OUTLINE_SIZE) {
                        throw new IOException("Invalid outline size");
                    }
                    if (length > 0) {
                        float[] outline = new float[length];
                        for (int j = 0; j < length; j++) outline[j] = in.readFloat();
                        if (!Stroke.validOutline(outline)) throw new IOException("Invalid outline");
                        stroke.startOutline(0);
                        stroke.installOutline(outline);
                    }
                }
                file.strokes.add(stroke);
            }
            return file;
        }
    }

    static List<Entry> list(File directory) {
        ArrayList<Entry> entries = new ArrayList<>();
        File[] paths = directory.listFiles((dir, name) -> name.endsWith(".ink") || name.endsWith(".ink.bak"));
        if (paths == null) return entries;
        for (File path : paths) {
            if (path.getName().endsWith(".bak")) {
                path = new File(directory, path.getName().substring(0, path.getName().length() - 4));
                if (path.exists()) continue;
            }
            try (DataInputStream in = open(path)) {
                readFormat(in);
                entries.add(new Entry(path, in.readUTF()));
            } catch (IOException ignored) {
                entries.add(new Entry(path, path.getName()));
            }
        }
        entries.sort(Comparator.comparingLong((Entry entry) -> entry.path.lastModified()).reversed());
        return entries;
    }

    private static DataInputStream open(File path) throws IOException {
        return new DataInputStream(new BufferedInputStream(new AtomicFile(path).openRead()));
    }

    private static int readFormat(DataInputStream in) throws IOException {
        int format = in.readInt();
        if (format != FORMAT && format != NIB_FORMAT && format != LEGACY_FORMAT) {
            throw new IOException("Unknown canvas format");
        }
        return format;
    }

    static final class Entry {
        final File path;
        final String name;

        Entry(File path, String name) {
            this.path = path;
            this.name = name;
        }

        void delete() throws IOException {
            new AtomicFile(path).delete();
            File parent = path.getParentFile();
            String base = path.getName();
            if (path.exists() || new File(parent, base + ".bak").exists()
                    || new File(parent, base + ".new").exists()) {
                throw new IOException("Could not remove " + base);
            }
        }
    }

    static final class Sample {
        final float x;
        final float y;
        final float width;

        Sample(float x, float y, float width) {
            this.x = x;
            this.y = y;
            this.width = width;
        }

    }

    static final class Stroke {
        static final int MAX_OUTLINE_SIZE = 50_000;
        private static final float NIB_ASPECT_RATIO = 0.22f;
        final ArrayList<Sample> points = new ArrayList<>();
        final RectF bounds = new RectF();
        private final float nibAngle;
        private boolean uniformWidth = true;
        private volatile Path uniformPath;
        private Outline outline;
        private Matrix outlineTransform;
        private volatile Path outlinePath;

        // Undo and transforms can share a render result that is still in flight.
        private static final class Outline {
            volatile float[] coordinates;
        }

        Stroke() { this(Float.NaN); }

        Stroke(float nibAngle) { this.nibAngle = nibAngle; }

        void add(Sample point) {
            if (!points.isEmpty() && points.get(0).width != point.width) uniformWidth = false;
            uniformPath = null;
            points.add(point);
            float r = point.width / 2;
            bounds.union(point.x - r, point.y - r, point.x + r, point.y + r);
        }

        void draw(Canvas canvas, Paint paint) {
            Path filledOutline = outlinePath;
            if (filledOutline == null) {
                float[] coordinates = outlineCoordinates();
                if (coordinates != null) {
                    filledOutline = new Path();
                    filledOutline.setFillType(Path.FillType.EVEN_ODD);
                    for (int i = 0; i < coordinates.length;) {
                        int end = i + 1 + (int) coordinates[i];
                        filledOutline.moveTo(coordinates[i + 1], coordinates[i + 2]);
                        for (i += 3; i < end; i += 2) {
                            filledOutline.lineTo(coordinates[i], coordinates[i + 1]);
                        }
                        filledOutline.close();
                    }
                    outlinePath = filledOutline;
                }
            }
            if (filledOutline != null) {
                canvas.drawPath(filledOutline, paint);
                return;
            }
            Sample previous = points.get(0);
            if (!Float.isNaN(nibAngle)) {
                drawCalligraphy(canvas, paint, previous);
                return;
            }
            if (points.size() == 1) {
                canvas.drawCircle(previous.x, previous.y, previous.width / 2, paint);
                return;
            }
            if (uniformWidth) {
                Path path = uniformPath;
                if (path == null) {
                    path = new Path();
                    path.moveTo(previous.x, previous.y);
                    for (int i = 1; i < points.size(); i++) {
                        Sample point = points.get(i);
                        path.lineTo(point.x, point.y);
                    }
                    uniformPath = path;
                }
                drawRoundedPath(canvas, paint, path, previous.width);
                return;
            }
            for (int i = 1; i < points.size(); i++) {
                Sample point = points.get(i);
                paint.setStrokeWidth((previous.width + point.width) / 2);
                canvas.drawLine(previous.x, previous.y, point.x, point.y, paint);
                previous = point;
            }
        }

        void startOutline(float padding) {
            outline = new Outline();
            bounds.inset(-padding, -padding);
        }

        void installOutline(float[] coordinates) {
            outline.coordinates = coordinates;
            for (int i = 0; i < coordinates.length;) {
                int end = i + 1 + (int) coordinates[i];
                for (i++; i < end; i += 2) bounds.union(coordinates[i], coordinates[i + 1]);
            }
        }

        private float[] outlineCoordinates() {
            float[] coordinates = outline == null ? null : outline.coordinates;
            if (coordinates == null || outlineTransform == null) return coordinates;
            coordinates = coordinates.clone();
            for (int i = 0; i < coordinates.length;) {
                int count = (int) coordinates[i++];
                outlineTransform.mapPoints(coordinates, i, coordinates, i, count / 2);
                i += count;
            }
            return coordinates;
        }

        static boolean validOutline(float[] coordinates) {
            if (coordinates == null || coordinates.length == 0 || coordinates.length > MAX_OUTLINE_SIZE) {
                return false;
            }
            for (int i = 0; i < coordinates.length;) {
                float length = coordinates[i++];
                int count = (int) length;
                if (count != length || count < 6 || (count & 1) != 0 || count > coordinates.length - i) {
                    return false;
                }
                int end = i + count;
                for (; i < end; i++) {
                    if (!Float.isFinite(coordinates[i])) return false;
                }
            }
            return true;
        }

        private void drawCalligraphy(Canvas canvas, Paint paint, Sample first) {
            canvas.save();
            canvas.translate(first.x, first.y);
            canvas.rotate(nibAngle);
            canvas.scale(1f, NIB_ASPECT_RATIO);
            if (points.size() == 1) {
                canvas.drawCircle(0, 0, first.width / 2, paint);
            } else {
                Path path = uniformPath;
                if (path == null) {
                    double angle = Math.toRadians(nibAngle);
                    float cos = (float) Math.cos(angle);
                    float sin = (float) Math.sin(angle);
                    // Stroke a circular tip in nib space, where the canvas maps it to an ellipse.
                    path = new Path();
                    path.moveTo(0, 0);
                    for (int i = 1; i < points.size(); i++) {
                        Sample point = points.get(i);
                        float dx = point.x - first.x, dy = point.y - first.y;
                        path.lineTo(cos * dx + sin * dy, (cos * dy - sin * dx) / NIB_ASPECT_RATIO);
                    }
                    uniformPath = path;
                }
                drawRoundedPath(canvas, paint, path, first.width);
            }
            canvas.restore();
        }

        private static void drawRoundedPath(Canvas canvas, Paint paint, Path path, float width) {
            Paint.Style style = paint.getStyle();
            Paint.Join join = paint.getStrokeJoin();
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(width);
            canvas.drawPath(path, paint);
            paint.setStrokeJoin(join);
            paint.setStyle(style);
        }

        Stroke transformed(Matrix transform, float widthScale) {
            float angle = nibAngle;
            if (!Float.isNaN(angle)) {
                double radians = Math.toRadians(angle);
                float[] axis = {(float) Math.cos(radians), (float) Math.sin(radians)};
                transform.mapVectors(axis);
                angle = (float) Math.toDegrees(Math.atan2(axis[1], axis[0]));
            }
            Stroke result = new Stroke(angle);
            float[] xy = new float[2];
            for (Sample point : points) {
                xy[0] = point.x;
                xy[1] = point.y;
                transform.mapPoints(xy);
                result.add(new Sample(xy[0], xy[1], point.width * widthScale));
            }
            if (outline != null) {
                result.outline = outline;
                result.outlineTransform = new Matrix(transform);
                if (outlineTransform != null) result.outlineTransform.preConcat(outlineTransform);
                RectF outlineBounds = new RectF(bounds);
                transform.mapRect(outlineBounds);
                result.bounds.union(outlineBounds);
            }
            return result;
        }
    }
}
