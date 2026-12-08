package com.infinicanvas.nomad;

import java.util.ArrayList;

/** Calibrates saved outlines to the Nomad's live Calligraphy pressure response. */
final class CalligraphyPressure {
    private static final int LIGHT_PRESSURE = 350;
    private static final int HEAVY_PRESSURE = 1550;
    private static final float LIGHT_WIDTH_GAIN = -0.17f;
    private static final float HEAVY_WIDTH_GAIN = 0.43f;
    private static final int BUCKET_SIZE = 24;

    private CalligraphyPressure() {}

    static void adjust(float[] outline, float[] positions, short[] pressures) {
        float minX = positions[0], maxX = minX;
        float minY = positions[1], maxY = minY;
        for (int i = 2; i < positions.length; i += 2) {
            minX = Math.min(minX, positions[i]);
            maxX = Math.max(maxX, positions[i]);
            minY = Math.min(minY, positions[i + 1]);
            maxY = Math.max(maxY, positions[i + 1]);
        }

        // Index segments along the longer dimension of the stroke.
        int axis = maxX - minX >= maxY - minY ? 0 : 1;
        float min = axis == 0 ? minX : minY;
        float span = axis == 0 ? maxX - minX : maxY - minY;
        int bucketCount = 1 + Math.min(PenReplayService.HEIGHT, (int) span) / BUCKET_SIZE;
        ArrayList<ArrayList<Integer>> buckets = new ArrayList<>(bucketCount);
        for (int i = 0; i < bucketCount; i++) buckets.add(new ArrayList<>());
        int last = pressures.length - 1;
        for (int i = 0; i < Math.max(1, last); i++) {
            float start = positions[i * 2 + axis];
            float end = positions[Math.min(i + 1, last) * 2 + axis];
            int firstBucket = bucketFor(Math.min(start, end) - BUCKET_SIZE, min, bucketCount);
            int lastBucket = bucketFor(Math.max(start, end) + BUCKET_SIZE, min, bucketCount);
            for (int b = firstBucket; b <= lastBucket; b++) buckets.get(b).add(i);
        }

        for (int i = 0; i < outline.length;) {
            int end = i + 1 + (int) outline[i];
            for (i++; i < end; i += 2) {
                int bucket = bucketFor(outline[i + axis], min, bucketCount);
                adjustVertex(outline, i, positions, pressures, buckets.get(bucket));
            }
        }
    }

    private static int bucketFor(float position, float min, int count) {
        return Math.max(0, Math.min(count - 1, (int) ((position - min) / BUCKET_SIZE)));
    }

    private static void adjustVertex(float[] outline, int index, float[] positions, short[] pressures,
                                     ArrayList<Integer> segments) {
        float x = outline[index], y = outline[index + 1];
        float nearest = Float.POSITIVE_INFINITY;
        float centerX = x, centerY = y, pressure = LIGHT_PRESSURE;
        for (int start : segments) {
            int end = Math.min(start + 1, pressures.length - 1);
            float startX = positions[start * 2], startY = positions[start * 2 + 1];
            float dx = positions[end * 2] - startX, dy = positions[end * 2 + 1] - startY;
            float lengthSquared = dx * dx + dy * dy;
            float t = lengthSquared == 0 ? 0 : ((x - startX) * dx + (y - startY) * dy) / lengthSquared;
            t = Math.max(0, Math.min(1, t));
            float midX = startX + t * dx, midY = startY + t * dy;
            float offX = x - midX, offY = y - midY;
            float distanceSquared = offX * offX + offY * offY;
            if (distanceSquared < nearest) {
                nearest = distanceSquared;
                centerX = midX;
                centerY = midY;
                pressure = pressures[start] + t * (pressures[end] - pressures[start]);
            }
        }
        // Notes makes light marks wider and heavy marks narrower than DrawPath.
        float response = (pressure - LIGHT_PRESSURE) / (HEAVY_PRESSURE - LIGHT_PRESSURE);
        float gain = LIGHT_WIDTH_GAIN + (HEAVY_WIDTH_GAIN - LIGHT_WIDTH_GAIN)
                * Math.max(0, Math.min(1, response));
        outline[index] = x + gain * (x - centerX);
        outline[index + 1] = y + gain * (y - centerY);
    }
}
