package com.infinicanvas.nomad;

import android.graphics.RectF;

import java.util.List;

import static com.infinicanvas.nomad.CanvasFile.Sample;
import static com.infinicanvas.nomad.CanvasFile.Stroke;

final class InkGeometry {
    private InkGeometry() {}

    static float distance(float x, float y) {
        return (float) Math.hypot(x, y);
    }

    static float distanceToSegment(float x, float y, float ax, float ay, float bx, float by) {
        float dx = bx - ax;
        float dy = by - ay;
        float lengthSquared = dx * dx + dy * dy;
        float t = lengthSquared == 0 ? 0 :
                Math.max(0, Math.min(1, ((x - ax) * dx + (y - ay) * dy) / lengthSquared));
        return distance(x - (ax + t * dx), y - (ay + t * dy));
    }

    static final class Sweep {
        private final Sample start;
        private final Sample end;
        private final float radius;
        private final RectF bounds;

        Sweep(Sample start, Sample end, float radius) {
            this.start = start;
            this.end = end;
            this.radius = radius;
            bounds = new RectF(Math.min(start.x, end.x) - radius, Math.min(start.y, end.y) - radius,
                    Math.max(start.x, end.x) + radius, Math.max(start.y, end.y) + radius);
        }

        boolean hits(Stroke stroke) {
            if (!RectF.intersects(stroke.bounds, bounds)) return false;
            Sample a = stroke.points.get(0);
            if (gap(a, a, 0) <= 0) return true;
            for (int i = 1; i < stroke.points.size(); i++) {
                Sample b = stroke.points.get(i);
                if (gap(a, b, 1) <= 0 || !Float.isNaN(interiorHit(a, b))) return true;
                a = b;
            }
            return false;
        }

        private float gap(Sample a, Sample b, float t) {
            float x = a.x + (b.x - a.x) * t;
            float y = a.y + (b.y - a.y) * t;
            float width = a.width + (b.width - a.width) * t;
            return distanceToSegment(x, y, start.x, start.y, end.x, end.y) - radius - width / 2;
        }

        private float interiorHit(Sample a, Sample b) {
            float r = Math.max(a.width, b.width) / 2;
            if (Math.max(a.x, b.x) + r < bounds.left || Math.min(a.x, b.x) - r > bounds.right
                    || Math.max(a.y, b.y) + r < bounds.top || Math.min(a.y, b.y) - r > bounds.bottom) {
                return Float.NaN;
            }
            // Distance to the sweep segment is convex along each ink segment.
            float left = 0, right = 1;
            for (int i = 0; i < 22; i++) {
                float third = (right - left) / 3;
                if (gap(a, b, left + third) < gap(a, b, right - third)) right -= third;
                else left += third;
            }
            float t = (left + right) / 2;
            return gap(a, b, t) <= 0 ? t : Float.NaN;
        }

    }

    static boolean isScribble(Stroke stroke, float unit) {
        List<Sample> points = stroke.points;
        if (points.size() < 12) return false;
        Sample origin = points.get(0);
        float xx = 0, yy = 0, xy = 0;
        for (Sample p : points) {
            float x = p.x - origin.x, y = p.y - origin.y;
            xx += x * x;
            yy += y * y;
            xy += x * y;
        }
        double angle = Math.atan2(2 * xy, xx - yy) / 2;
        float ux = (float) Math.cos(angle), uy = (float) Math.sin(angle);
        float threshold = 16 * unit;
        float extreme = 0, min = 0, max = 0, length = 0;
        float sideMin = 0, sideMax = 0;
        int direction = 0, reversals = 0;
        Sample previous = origin;
        for (Sample p : points) {
            float x = p.x - origin.x, y = p.y - origin.y;
            float projected = x * ux + y * uy;
            float side = -x * uy + y * ux;
            sideMin = Math.min(sideMin, side);
            sideMax = Math.max(sideMax, side);
            min = Math.min(min, projected);
            max = Math.max(max, projected);
            length += distance(p.x - previous.x, p.y - previous.y);
            previous = p;
            if (direction == 0 && Math.abs(projected) >= threshold) {
                direction = projected > 0 ? 1 : -1;
                extreme = projected;
            } else if (direction != 0) {
                float progress = (projected - extreme) * direction;
                if (progress > 0) extreme = projected;
                else if (progress <= -threshold) {
                    reversals++;
                    direction = -direction;
                    extreme = projected;
                }
            }
        }
        float span = max - min;
        return reversals >= 3 && span >= 26 * unit && length >= 2.8f * span
                && sideMax - sideMin <= 0.85f * span;
    }

    static boolean intersectsLasso(Stroke stroke, Stroke lasso) {
        if (!RectF.intersects(stroke.bounds, lasso.bounds)) return false;
        List<Sample> polygon = lasso.points;
        Sample previous = null;
        for (Sample point : stroke.points) {
            if (contains(polygon, point.x, point.y)) return true;
            if (previous != null) {
                Sample a = polygon.get(polygon.size() - 1);
                for (Sample b : polygon) {
                    if (!Float.isNaN(crossing(previous, point, a, b))) return true;
                    a = b;
                }
            }
            previous = point;
        }
        return false;
    }

    private static boolean contains(List<Sample> polygon, float x, float y) {
        boolean inside = false;
        Sample a = polygon.get(polygon.size() - 1);
        for (Sample b : polygon) {
            if ((a.y > y) != (b.y > y) && x < a.x + (y - a.y) * (b.x - a.x) / (b.y - a.y)) {
                inside = !inside;
            }
            a = b;
        }
        return inside;
    }

    private static float crossing(Sample a, Sample b, Sample c, Sample d) {
        float abX = b.x - a.x, abY = b.y - a.y;
        float cdX = d.x - c.x, cdY = d.y - c.y;
        float determinant = abX * cdY - abY * cdX;
        if (determinant == 0) return Float.NaN;
        float x = c.x - a.x, y = c.y - a.y;
        float t = (x * cdY - y * cdX) / determinant;
        float u = (x * abY - y * abX) / determinant;
        return t >= 0 && t <= 1 && u >= 0 && u <= 1 ? t : Float.NaN;
    }
}
