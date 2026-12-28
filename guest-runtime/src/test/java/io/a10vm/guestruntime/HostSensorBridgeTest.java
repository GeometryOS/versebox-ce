// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.guestruntime;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.ArrayList;
import java.util.List;
import me.kanadex.geometryos.privacy.InstancePrivacy;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSensor;
import org.robolectric.shadows.ShadowSensorManager;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;
import static org.robolectric.shadow.api.Shadow.extract;

/**
 * Exercises the host protocol with Android sensor callbacks and no device socket.
 * A second client changes the sampling rate while the original listener is active.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class HostSensorBridgeTest {
    private ShadowSensorManager host;
    private Sensor accelerometer;
    private final List<HostSensorBridge> instances = new ArrayList<>();

    @Before public void setup() {
        Context app = RuntimeEnvironment.getApplication();
        host = extract(app.getSystemService(SensorManager.class));
        accelerometer = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER);
        host.addSensor(accelerometer);
    }

    private HostSensorBridge instance() throws Exception {
        HostSensorBridge bridge = new HostSensorBridge(RuntimeEnvironment.getApplication());
        instances.add(bridge);
        // Exercise the socket protocol in memory without binding a Unix socket.
        ReflectionHelpers.setField(bridge, "running", true);
        return bridge;
    }

    @After public void close() {
        for (HostSensorBridge bridge : instances) bridge.close();
    }

    private DataInputStream exchange(HostSensorBridge bridge, int op, long... args) throws Exception {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        DataOutputStream request = new DataOutputStream(frame);
        request.writeInt(0x41313053);
        request.writeInt(1);
        request.writeInt(op);
        for (int i = 0; i < args.length; ++i) {
            if (op == 3 && i > 0) request.writeLong(args[i]);
            else request.writeInt((int)args[i]);
        }
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        bridge.exchange(new DataInputStream(new ByteArrayInputStream(frame.toByteArray())),
                new DataOutputStream(response));
        return new DataInputStream(new ByteArrayInputStream(response.toByteArray()));
    }

    private SensorEventListener onlyListener() {
        assertEquals(1, host.getListeners().size());
        return host.getListeners().get(0);
    }

    @Test(timeout = 10000) public void changingBatchRetiresOnlyTheOldListenerAndRejectsLateEvents() throws Exception {
        HostSensorBridge bridge = instance();
        assertEquals(1, exchange(bridge, 1).readInt());
        assertTrue(bridge.wasEnumerated());
        assertTrue(host.getListeners().isEmpty());
        assertEquals(0, exchange(bridge, 3, 1, 200000000, 2000000000).readInt());
        assertEquals(0, exchange(bridge, 2, 1, 1).readInt());
        SensorEventListener old = onlyListener();
        assertEquals(0, exchange(bridge, 3, 1, 200000000, 0).readInt());
        SensorEventListener current = onlyListener();
        assertNotSame(old, current);
        assertEquals(0, exchange(bridge, 3, 1, 200000000, 0).readInt());
        assertSame(current, onlyListener());
        host.setForceListenersToFail(true);
        assertEquals(-19, exchange(bridge, 3, 1, 5000000, 0).readInt());
        assertSame(current, onlyListener());
        host.setForceListenersToFail(false);
        SensorEvent event = ShadowSensorManager.createSensorEvent(3);
        event.sensor = accelerometer;
        event.timestamp = 100;
        old.onSensorChanged(event);
        event.timestamp = 200;
        current.onSensorChanged(event);
        event.timestamp = 300;
        current.onSensorChanged(event);
        DataInputStream samples = exchange(bridge, 4, 1, 1);
        for (long timestamp : new long[]{200, 300}) {
            assertEquals(1, samples.readInt());
            assertEquals(timestamp, samples.readLong());
            assertEquals(1, samples.readInt());
            assertEquals(Sensor.TYPE_ACCELEROMETER, samples.readInt());
            samples.readInt();
            assertEquals(3, samples.readInt());
            assertEquals(12, samples.skipBytes(12));
        }
        assertEquals(0, samples.available());
    }

    @Test public void revokingAndRestoringPermissionRespectsEachGuestsDemand() throws Exception {
        HostSensorBridge left = instance(), right = instance();
        InstancePrivacy allowed = new InstancePrivacy();
        InstancePrivacy blocked = allowed.sensor(Sensor.TYPE_ACCELEROMETER, false);
        assertEquals(0, exchange(left, 2, 1, 1).readInt());
        assertEquals(0, exchange(right, 2, 1, 1).readInt());
        assertEquals(2, host.getListeners().size());
        left.applyPrivacy(blocked);
        SensorEventListener other = onlyListener();
        assertEquals(-13, exchange(left, 2, 1, 1).readInt());
        left.applyPrivacy(allowed);
        assertEquals(2, host.getListeners().size());
        assertTrue(host.hasListener(other));
        left.applyPrivacy(blocked);
        assertEquals(0, exchange(left, 2, 1, 0).readInt());
        left.applyPrivacy(allowed);
        assertSame(other, onlyListener());
        right.close();
        assertTrue(host.getListeners().isEmpty());
    }
}
