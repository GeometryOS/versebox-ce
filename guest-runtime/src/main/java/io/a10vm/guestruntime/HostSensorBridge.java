package io.a10vm.guestruntime;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener2;
import android.hardware.SensorManager;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.HandlerThread;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import me.kanadex.geometryos.privacy.Capability;
import me.kanadex.geometryos.privacy.InstancePrivacy;

/** Host sensor subscriptions shared by the guest Sensors HAL command and polling channels. */
public final class HostSensorBridge implements AutoCloseable {
    private final SensorManager manager;
    private final Context context;
    private volatile InstancePrivacy privacy = new InstancePrivacy();

    private boolean allowed(int type) {
        return privacy.allowsSensor(type) && ((type != Sensor.TYPE_STEP_COUNTER && type != Sensor.TYPE_STEP_DETECTOR)
                || privacy.permits(context, Capability.STEPS));
    }

    public synchronized void applyPrivacy(InstancePrivacy next) {
        privacy = next;
        for (int handle : requested) {
            boolean permit = allowed(sensors.get(handle - 1).getType());
            if (permit != enabled.containsKey(handle)) subscribe(handle, permit);
        }
    }
    private final HostStreamServer server;
    private final java.io.File capabilityFile;
    private final List<Sensor> sensors = new ArrayList<>();
    private final Map<Integer, Long> periods = new HashMap<>();
    private final Map<Integer, Long> latencies = new HashMap<>();
    // Keep guest demand while the owner temporarily suspends the physical subscription.
    private final Set<Integer> requested = new HashSet<>();
    private final Map<Integer, Registration> enabled = new HashMap<>();
    private final ArrayDeque<Sample> events = new ArrayDeque<>();
    private HandlerThread thread;
    private Handler handler;
    private boolean running;
    private volatile boolean listed;
    private volatile List<Integer> offered = java.util.Collections.emptyList();

    public boolean wasEnumerated() { return listed; }
    public List<Integer> offeredTypes() { return offered; }

    private static final class Sample {
        final long timestamp;
        final int handle, type, accuracy;
        final float[] values;
        Sample(long timestamp, int handle, int type, int accuracy, float[] values) {
            this.timestamp = timestamp; this.handle = handle; this.type = type;
            this.accuracy = accuracy; this.values = values;
        }
    }

    public HostSensorBridge(Context context) throws IOException {
        this(context, context.getFilesDir());
    }

    public HostSensorBridge(Context context, java.io.File stateRoot) throws IOException {
        this.context = context.getApplicationContext();
        manager = context.getSystemService(SensorManager.class);
        capabilityFile = new java.io.File(stateRoot, "host-device-capabilities.json");
        sensors.addAll(availableSensors(manager));
        server = new HostStreamServer(context, stateRoot, "sensors", this::serve);
    }

    public static List<Sensor> availableSensors(SensorManager manager) {
        List<Sensor> result = new ArrayList<>();
        if (manager == null) return result;
        for (Sensor sensor : manager.getSensorList(Sensor.TYPE_ALL)) {
            int mode = sensor.getReportingMode();
            if (sensor.isWakeUpSensor() || mode == Sensor.REPORTING_MODE_ONE_SHOT ||
                    sensor.getType() == Sensor.TYPE_HEART_RATE || sensor.getType() == 32 /* dynamic meta */)
                continue;
            result.add(sensor);
        }
        return result;
    }

    public synchronized void start() throws IOException {
        thread = new HandlerThread("host-sensors");
        thread.start();
        handler = new Handler(thread.getLooper());
        running = true;
        try {
            offered = types();
            org.json.JSONArray types = new org.json.JSONArray(offered);
            java.nio.file.Files.write(capabilityFile.toPath(),
                    ("{\"sensorTypes\":" + types + "}\n").getBytes(StandardCharsets.UTF_8));
            server.start();
        } catch (IOException error) { close(); throw error; }
    }

    public List<Integer> types() {
        List<Integer> result = new ArrayList<>();
        for (Sensor sensor : sensors) if (allowed(sensor.getType()) && !result.contains(sensor.getType())) result.add(sensor.getType());
        return result;
    }

    private static void text(DataOutputStream output, String value) throws IOException {
        byte[] bytes = value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
        output.writeInt(bytes.length); output.write(bytes);
    }

    private void serve(LocalSocket socket) throws Exception {
        DataInputStream input = new DataInputStream(socket.getInputStream());
        DataOutputStream output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 2048));
        exchange(input, output);
    }

    void exchange(DataInputStream input, DataOutputStream output) throws IOException, InterruptedException {
        if (input.readInt() != 0x41313053 || input.readInt() != 1) throw new IOException("Sensor protocol");
        switch (input.readInt()) {
            case 1:
                List<Integer> visible = new ArrayList<>();
                for (int i = 0; i < sensors.size(); ++i) if (allowed(sensors.get(i).getType())) visible.add(i);
                List<Integer> exposed = new ArrayList<>();
                for (int index : visible) exposed.add(sensors.get(index).getType());
                offered = exposed;
                listed = true;
                output.writeInt(visible.size());
                for (int index : visible) {
                    Sensor sensor = sensors.get(index);
                    output.writeInt(index + 1); output.writeInt(sensor.getType());
                    text(output, sensor.getName()); text(output, sensor.getVendor());
                    text(output, sensor.getStringType());
                    output.writeInt(sensor.getVersion()); output.writeFloat(sensor.getMaximumRange());
                    output.writeFloat(sensor.getResolution()); output.writeFloat(sensor.getPower());
                    output.writeInt(sensor.getMinDelay() > 0 ? Math.max(5000, sensor.getMinDelay()) : 0);
                    output.writeInt(sensor.getMaxDelay());
                    output.writeInt(sensor.getReportingMode() << 1);
                }
                break;
            case 2: output.writeInt(activate(input.readInt(), input.readInt() != 0)); break;
            case 3: output.writeInt(batch(input.readInt(), input.readLong(), input.readLong())); break;
            case 4:
                // A10 closes after one reply. A15 can request another batch on the same stream.
                while (true) {
                    int count;
                    try { count = input.readInt(); } catch (EOFException closed) { return; }
                    if (count < 1 || count > 256) throw new IOException("Sensor poll count");
                    List<Sample> samples = poll(count);
                    output.writeInt(samples.size());
                    for (Sample sample : samples) {
                        output.writeLong(sample.timestamp); output.writeInt(sample.handle);
                        output.writeInt(sample.type); output.writeInt(sample.accuracy);
                        output.writeInt(sample.values.length);
                        for (float value : sample.values) output.writeFloat(value);
                    }
                    output.flush();
                    if (samples.isEmpty()) return;
                }
            case 5: output.writeInt(flush(input.readInt())); break;
            default: throw new IOException("Sensor command");
        }
        output.flush();
    }

    private synchronized int activate(int handle, boolean active) {
        if (!running || handle < 1 || handle > sensors.size()) return -22;
        int result = subscribe(handle, active);
        if (result == 0) {
            if (active) requested.add(handle); else requested.remove(handle);
        }
        return result;
    }

    private int subscribe(int handle, boolean active) {
        if (!active) {
            Registration previous = enabled.remove(handle);
            if (previous != null) manager.unregisterListener(previous);
            events.removeIf(sample -> sample.handle == handle);
            return 0;
        }
        return register(handle, periods.getOrDefault(handle, 20_000_000L), latencies.getOrDefault(handle, 0L));
    }

    // An existing listener/sensor pair cannot be registered twice. Install the new
    // rate before retiring the old listener so a rejected change leaves it intact.
    private int register(int handle, long period, long latency) {
        Sensor sensor = sensors.get(handle - 1);
        if (!allowed(sensor.getType())) return -13;
        Registration old = enabled.get(handle);
        if (old != null && old.period == period && old.latency == latency) return 0;
        Registration next = new Registration(handle, period, latency);
        try {
            if (!manager.registerListener(next, sensor, (int) Math.min(Integer.MAX_VALUE, period / 1000),
                    (int) Math.min(Integer.MAX_VALUE, latency / 1000), handler)) return -19;
            if (old != null) {
                for (int i = 0; i < old.pending; i++) {
                    if (!manager.flush(next)) {
                        manager.unregisterListener(next);
                        return -19;
                    }
                    next.pending++;
                }
                manager.unregisterListener(old);
            }
            enabled.put(handle, next);
            return 0;
        } catch (SecurityException error) {
            manager.unregisterListener(next);
            return -13;
        }
    }

    private synchronized int batch(int handle, long period, long latency) {
        if (handle < 1 || handle > sensors.size() || period < 0 || latency < 0) return -22;
        period = Math.max(5_000_000L, period);
        if (enabled.containsKey(handle)) {
            int result = register(handle, period, latency);
            if (result != 0) return result;
        }
        periods.put(handle, period);
        latencies.put(handle, latency);
        return 0;
    }

    private synchronized int flush(int handle) {
        Registration current = enabled.get(handle);
        if (current == null || !manager.flush(current)) return -22;
        current.pending++;
        return 0;
    }

    private synchronized List<Sample> poll(int count) throws InterruptedException {
        while (events.isEmpty() && running) wait();
        List<Sample> result = new ArrayList<>();
        while (!events.isEmpty() && result.size() < count) result.add(events.removeFirst());
        return result;
    }

    private void enqueue(Sample sample) {
        if (events.size() >= 256) events.removeFirst();
        events.addLast(sample); notifyAll();
    }

    private final class Registration implements SensorEventListener2 {
        final int handle;
        final long period, latency;
        int pending;

        Registration(int handle, long period, long latency) {
            this.handle = handle;
            this.period = period;
            this.latency = latency;
        }

        @Override public void onSensorChanged(SensorEvent event) {
            synchronized (HostSensorBridge.this) {
                if (!running || enabled.get(handle) != this) return;
                int type = event.sensor.getType();
                if (!allowed(type)) { subscribe(handle, false); return; }
                float[] values = SensorEventValues.copy(type, event.values);
                if (values != null) enqueue(new Sample(event.timestamp, handle, type, event.accuracy, values));
            }
        }

        @Override public void onFlushCompleted(Sensor sensor) {
            synchronized (HostSensorBridge.this) {
                if (!running || enabled.get(handle) != this || pending == 0) return;
                pending--;
                enqueue(new Sample(android.os.SystemClock.elapsedRealtimeNanos(), handle, 0, 0, new float[0]));
            }
        }

        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }
    }

    @Override public synchronized void close() {
        running = false; notifyAll();
        for (Registration registration : enabled.values()) manager.unregisterListener(registration);
        requested.clear(); enabled.clear(); periods.clear(); latencies.clear(); events.clear();
        server.close();
        if (thread != null) { thread.quitSafely(); thread = null; }
        handler = null;
    }
}
