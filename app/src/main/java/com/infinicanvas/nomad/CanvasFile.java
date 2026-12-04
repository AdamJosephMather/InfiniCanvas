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
    private static final int FORMAT = 0x49434631;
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
                for (Sample point : stroke.points) {
                    out.writeFloat(point.x);
                    out.writeFloat(point.y);
                    out.writeFloat(point.width);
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
                Stroke stroke = new Stroke();
                for (int j = 0; j < points; j++) {
                    stroke.add(new Sample(in.readFloat(), in.readFloat(), in.readFloat()));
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
                entries.add(new Entry(path, in.readUTF()));
            } catch (IOException ignored) {
                entries.add(new Entry(path, path.getName()));
            }
        }
        entries.sort(Comparator.comparingLong((Entry entry) -> entry.path.lastModified()).reversed());
        return entries;
    }

    private static DataInputStream open(File path) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(new AtomicFile(path).openRead()));
        try {
            if (in.readInt() != FORMAT) throw new IOException("Unknown canvas format");
            return in;
        } catch (IOException error) {
            in.close();
            throw error;
        }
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
        final ArrayList<Sample> points = new ArrayList<>();
        final RectF bounds = new RectF();
        private boolean uniformWidth = true;
        private volatile Path uniformPath;

        void add(Sample point) {
            if (!points.isEmpty() && points.get(0).width != point.width) uniformWidth = false;
            uniformPath = null;
            points.add(point);
            float r = point.width / 2;
            bounds.union(point.x - r, point.y - r, point.x + r, point.y + r);
        }

        void draw(Canvas canvas, Paint paint) {
            Sample previous = points.get(0);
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
                Paint.Style style = paint.getStyle();
                Paint.Join join = paint.getStrokeJoin();
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStrokeWidth(previous.width);
                canvas.drawPath(path, paint);
                paint.setStrokeJoin(join);
                paint.setStyle(style);
                return;
            }
            for (int i = 1; i < points.size(); i++) {
                Sample point = points.get(i);
                paint.setStrokeWidth((previous.width + point.width) / 2);
                canvas.drawLine(previous.x, previous.y, point.x, point.y, paint);
                previous = point;
            }
        }

        Stroke transformed(Matrix transform, float widthScale) {
            Stroke result = new Stroke();
            float[] xy = new float[2];
            for (Sample point : points) {
                xy[0] = point.x;
                xy[1] = point.y;
                transform.mapPoints(xy);
                result.add(new Sample(xy[0], xy[1], point.width * widthScale));
            }
            return result;
        }
    }
}
