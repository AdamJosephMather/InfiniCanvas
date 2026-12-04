package com.infinicanvas.nomad;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.SparseArray;

import java.util.Arrays;
import java.util.function.Consumer;

final class PenReplay implements ServiceConnection {
    private static final int MAX_PENDING = 8;
    private static final long REPLAY_TIMEOUT_MS = 900;
    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Messenger replies = new Messenger(new Handler(Looper.getMainLooper(), this::receive));
    private final SparseArray<Request> pending = new SparseArray<>();
    private Messenger worker;
    private boolean bound;
    private boolean failed;
    private int nextId;
    private Runnable afterPending;

    static PenReplay forNomad(Context context) {
        return "Supernote Nomad".equalsIgnoreCase(Build.MODEL) ? new PenReplay(context) : null;
    }

    private PenReplay(Context context) { this.context = context; }

    void prepare() {
        if (bound || failed) return;
        bound = context.bindService(new Intent(context, PenReplayService.class), this,
                Context.BIND_AUTO_CREATE);
        failed = !bound;
    }

    @Override public void onServiceConnected(ComponentName component, IBinder service) {
        if (!bound) return;
        worker = new Messenger(service);
        try {
            worker.send(Message.obtain(null, PenReplayService.PREPARE));
            for (int i = 0; i < pending.size(); i++) worker.send(pending.valueAt(i).message);
        } catch (RemoteException | RuntimeException error) {
            onServiceDisconnected(component);
        }
    }

    @Override public void onServiceDisconnected(ComponentName component) {
        if (!bound) return;
        // Keep the sampled stroke if this firmware's renderer fails in its own process.
        worker = null;
        failed = true;
        context.unbindService(this);
        bound = false;
        while (pending.size() != 0) complete(pending.keyAt(0), null);
    }

    @Override public void onBindingDied(ComponentName component) { onServiceDisconnected(component); }
    @Override public void onNullBinding(ComponentName component) { onServiceDisconnected(component); }

    void submit(Trace trace, PenSettings settings, Consumer<float[]> callback) {
        if (!bound || trace.size == 0 || trace.overflowed || pending.size() >= MAX_PENDING) {
            callback.accept(null);
            return;
        }
        int id = ++nextId;
        Message message = Message.obtain(null, PenReplayService.REPLAY, id, settings.firmwareWidth());
        message.replyTo = replies;
        Bundle data = trace.packet();
        data.putInt("penType", settings.style.id);
        message.setData(data);
        Runnable timeout = () -> complete(id, null);
        pending.put(id, new Request(message, callback, timeout));
        handler.postDelayed(timeout, REPLAY_TIMEOUT_MS);
        if (worker == null) return;
        try {
            worker.send(message);
        } catch (RemoteException | RuntimeException error) {
            complete(id, null);
        }
    }

    private boolean receive(Message reply) {
        if (reply.what != PenReplayService.REPLAY) return false;
        complete(reply.arg1, reply.getData().getFloatArray("outline"));
        return true;
    }

    private void complete(int id, float[] outline) {
        Request request = pending.get(id);
        if (request == null) return;
        pending.remove(id);
        handler.removeCallbacks(request.timeout);
        request.callback.accept(outline);
        if (pending.size() == 0 && afterPending != null) {
            Runnable action = afterPending;
            afterPending = null;
            action.run();
        }
    }

    void afterPending(Runnable action) {
        if (pending.size() == 0) action.run();
        else afterPending = action;
    }

    void close() {
        if (bound) context.unbindService(this);
        bound = false;
        worker = null;
        afterPending = null;
        pending.clear();
        handler.removeCallbacksAndMessages(null);
    }

    private static final class Request {
        final Message message;
        final Consumer<float[]> callback;
        final Runnable timeout;

        Request(Message message, Consumer<float[]> callback, Runnable timeout) {
            this.message = message;
            this.callback = callback;
            this.timeout = timeout;
        }
    }

    static final class Trace {
        private static final int MAX_SAMPLES = 4096;
        private float[] positions = new float[256];
        private short[] pressures = new short[128];
        private float[] angles = new float[256];
        private long[] times = new long[128];
        private int size;
        private boolean overflowed;

        void add(float x, float y, float pressure, float tilt, float orientation, long time) {
            if (overflowed) return;
            if (size == MAX_SAMPLES) {
                overflowed = true;
                return;
            }
            if (size == pressures.length) {
                positions = Arrays.copyOf(positions, size * 4);
                pressures = Arrays.copyOf(pressures, size * 2);
                angles = Arrays.copyOf(angles, size * 4);
                times = Arrays.copyOf(times, size * 2);
            }
            positions[size * 2] = x;
            positions[size * 2 + 1] = y;
            pressures[size] = (short) Math.round(4095 * Math.max(0, Math.min(1, pressure)));
            angles[size * 2] = tilt;
            angles[size * 2 + 1] = orientation;
            times[size] = time;
            size++;
        }

        private Bundle packet() {
            Bundle data = new Bundle();
            data.putFloatArray("positions", Arrays.copyOf(positions, size * 2));
            data.putShortArray("pressures", Arrays.copyOf(pressures, size));
            data.putFloatArray("angles", Arrays.copyOf(angles, size * 2));
            data.putLongArray("times", Arrays.copyOf(times, size));
            return data;
        }
    }
}
