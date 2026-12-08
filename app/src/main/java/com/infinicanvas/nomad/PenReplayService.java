package com.infinicanvas.nomad;

import android.app.Service;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import dalvik.system.DexClassLoader;

/** Runs the on-device Notes renderer away from the UI, including its native code. */
public final class PenReplayService extends Service {
    static final int PREPARE = 1;
    static final int REPLAY = 2;
    static final int WIDTH = 1404;
    static final int HEIGHT = 1872;
    private static final String NOTES = "com.ratta.supernote.note";
    private static final Object RENDERER_LOCK = new Object();
    // Android can recreate the service within the same process. JNI keeps its class loader.
    private static Renderer renderer;
    private static boolean unavailable;
    private HandlerThread thread;
    private Messenger messenger;

    @Override public void onCreate() {
        super.onCreate();
        thread = new HandlerThread("Pen replay", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        thread.start();
        messenger = new Messenger(new Handler(thread.getLooper(), this::handle));
    }

    @Override public IBinder onBind(Intent intent) { return messenger.getBinder(); }

    @Override public void onDestroy() {
        thread.quitSafely();
        super.onDestroy();
    }

    private boolean handle(Message request) {
        if (request.what != PREPARE && request.what != REPLAY) return false;
        float[] outline;
        synchronized (RENDERER_LOCK) {
            outline = render(request);
        }
        if (request.what == REPLAY) {
            Message reply = Message.obtain(null, REPLAY, request.arg1, 0);
            if (outline != null) reply.getData().putFloatArray("outline", outline);
            try {
                request.replyTo.send(reply);
            } catch (RemoteException ignored) {
                // The canvas may have closed while the stroke was being rendered.
            }
        }
        return true;
    }

    private float[] render(Message request) {
        if (unavailable) return null;
        try {
            if (renderer == null) {
                ApplicationInfo info = getPackageManager().getApplicationInfo(NOTES, 0);
                if ((info.flags & ApplicationInfo.FLAG_SYSTEM) == 0) {
                    throw new IllegalStateException("Notes is unavailable as a system app");
                }
                renderer = new Renderer(info, getClassLoader());
            }
            return request.what == REPLAY ? renderer.replay(request.getData(), request.arg2) : null;
        } catch (Exception | LinkageError error) {
            unavailable = true;
            Log.w("InfiniCanvasReplay", "Notes replay unavailable", error);
            return null;
        }
    }

    private static final class Renderer {
        private static final int DEVICE_NOMAD = 4;
        private static final int PORTRAIT = 0;
        private static final int DIGITIZER_MAX_X = 15819;
        private static final int DIGITIZER_MAX_Y = 11864;
        private static final int RAW_DIGITIZER_AXES = 1;
        private static final double NOMAD_ORIENTATION_OFFSET = Math.PI / 2;
        private final Constructor<?> trailConstructor;
        private final Object notesRenderer;
        private final Method renderPageTrails;
        private final Map<String, Field> fields = new HashMap<>();

        Renderer(ApplicationInfo notes, ClassLoader parent) throws ReflectiveOperationException {
            ClassLoader loader = new DexClassLoader(notes.sourceDir, null, notes.nativeLibraryDir, parent);
            Class<?> engine = loader.loadClass("com.example.libsupernote.SuperNoteNote");
            Class<?> trail = loader.loadClass("com.example.libsupernote.JniTrailData");
            trailConstructor = trail.getConstructor();
            renderPageTrails = engine.getMethod("renderPageTrails", List.class, int.class, int.class, int.class);
            for (Field field : trail.getDeclaredFields()) {
                field.setAccessible(true);
                fields.put(field.getName(), field);
            }
            notesRenderer = engine.getMethod("createSuperNoteNote").invoke(null);
        }

        float[] replay(Bundle input, int thickness) throws ReflectiveOperationException {
            float[] positions = input.getFloatArray("positions");
            short[] pressures = input.getShortArray("pressures");
            float[] penAngles = input.getFloatArray("angles");
            long[] times = input.getLongArray("times");
            int penType = input.getInt("penType");
            boolean calligraphy = penType == PenSettings.Style.CALLIGRAPHY.id;
            int count = times.length;
            int[] points = new int[count * 2];
            short[] angles = new short[count * 2];
            boolean[] draw = new boolean[count];
            for (int i = 0; i < count; i++) {
                int x = i * 2;
                int y = x + 1;
                if (calligraphy) {
                    // Notes converts raw positions to screen coordinates but uses the supplied
                    // tilt as-is. DrawPath rotates the tilt by -90 degrees for Nomad portrait.
                    points[x] = Math.min(DIGITIZER_MAX_X,
                            Math.round(positions[y] * (DIGITIZER_MAX_X + 1) / HEIGHT));
                    points[y] = Math.min(DIGITIZER_MAX_Y,
                            Math.round((WIDTH - positions[x]) * (DIGITIZER_MAX_Y + 1) / WIDTH));
                    angles[x] = tiltHundredths(penAngles[x]);
                    angles[y] = (short) -nomadTiltX(penAngles[y]);
                } else {
                    points[x] = Math.round(positions[x] * DIGITIZER_MAX_Y / WIDTH);
                    points[y] = Math.round(positions[y] * DIGITIZER_MAX_X / HEIGHT);
                    double tilt = Math.toDegrees(penAngles[x]) * 100;
                    float orientation = penAngles[y];
                    angles[x] = (short) Math.round(Math.sin(orientation) * tilt);
                    angles[y] = (short) Math.round(-Math.cos(orientation) * tilt);
                }
                draw[i] = true;
            }
            Object trail = trailConstructor.newInstance();
            set(trail, "pen_type", penType);
            set(trail, "m_thickness", thickness);
            set(trail, "flag_penup", -1);
            set(trail, "rec_mod", 10);
            set(trail, "m_draw_version", 3);
            set(trail, "walcom_emr_type", 26);
            if (calligraphy) set(trail, "m_emr_point_axis", RAW_DIGITIZER_AXES);
            set(trail, "max_x", calligraphy ? DIGITIZER_MAX_X : DIGITIZER_MAX_Y);
            set(trail, "max_y", calligraphy ? DIGITIZER_MAX_Y : DIGITIZER_MAX_X);
            set(trail, "m_redraw_width", WIDTH);
            set(trail, "m_redraw_height", HEIGHT);
            set(trail, "points", points);
            set(trail, "pressures", pressures);
            set(trail, "angles", angles);
            set(trail, "flag_draw", draw);
            set(trail, "timestamp", times);
            // The native method dispatches through ArrayList's JNI methods.
            ArrayList<Object> inputTrails = new ArrayList<>(1);
            inputTrails.add(trail);
            List<?> result = (List<?>) renderPageTrails.invoke(notesRenderer, inputTrails, PORTRAIT,
                    DEVICE_NOMAD, 1);
            if (result == null || result.size() != 1) return null;
            float[][] rings = (float[][]) fields.get("contours").get(result.get(0));
            if (rings == null || rings.length == 0) return null;
            int size = 0;
            for (float[] ring : rings) {
                if (ring.length < 6) continue;
                size += 1 + ring.length;
                if (size > CanvasFile.Stroke.MAX_OUTLINE_SIZE) return null;
            }
            float[] outline = new float[size];
            int offset = 0;
            for (float[] ring : rings) {
                if (ring.length < 6) continue;
                outline[offset++] = ring.length;
                System.arraycopy(ring, 0, outline, offset, ring.length);
                offset += ring.length;
            }
            if (!CanvasFile.Stroke.validOutline(outline)) return null;
            if (calligraphy) CalligraphyPressure.adjust(outline, positions, pressures);
            return outline;
        }

        private static short nomadTiltX(float orientation) {
            // Android adds pi/2 to the Nomad's tilt in degrees, then subtracts 2*pi
            // once if it exceeds pi. Both branches overlap between -pi and pi.
            double degrees = orientation - NOMAD_ORIENTATION_OFFSET;
            double wrapped = degrees + 2 * Math.PI;
            if (orientation > Math.PI || (orientation > -Math.PI
                    && hundredthsError(wrapped) < hundredthsError(degrees))) {
                degrees = wrapped;
            }
            return tiltHundredths(degrees);
        }

        private static double hundredthsError(double degrees) {
            // Recover the branch that lands on the digitizer's hundredth-degree grid.
            double units = degrees * 100;
            return Math.abs(units - Math.rint(units));
        }

        private static short tiltHundredths(double degrees) {
            return (short) Math.round(100 * Math.max(-90, Math.min(90, degrees)));
        }

        private void set(Object trail, String name, Object value) throws IllegalAccessException {
            fields.get(name).set(trail, value);
        }
    }
}
