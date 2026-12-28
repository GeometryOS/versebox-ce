// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.bridge;

import android.app.AppOpsManager;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import me.kanadex.geometryos.privacy.ClipboardSync;

/*
 * 客体内的独立进程。只接受父进程管道中的纯文本和坐标，失去管道即撤销监听和定位源。
 * 所有系统服务均取自本次启动的客体框架。
 */
public final class PrivacyBridge {
    private final PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true);
    private final Handler main = new Handler(Looper.getMainLooper());
    private ClipboardSync clipboard;
    private LocationManager location;
    private final Context system;
    private final ArrayList<String> providers = new ArrayList<>();
    private final ArrayList<String> submitted = new ArrayList<>();
    private Location fix;
    private ProviderDemand demand;

    private PrivacyBridge(Context context) {
        system = context;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || Integer.parseInt(args[0]) != Build.VERSION.SDK_INT ||
                System.getenv("A10VM_ROOTFS") == null) return;
        boolean sharing = "clipboard".equals(args[1]);
        boolean useShell = sharing && Build.VERSION.SDK_INT >= 29;
        if ((!sharing && !"location".equals(args[1])) || Process.myUid() != (useShell ? 2000 : 1000)) return;
        if (Looper.myLooper() == null) Looper.prepareMainLooper();
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object runtime = thread.getMethod("systemMain").invoke(null);
        Context context = (Context) thread.getMethod("getSystemContext").invoke(runtime);
        PrivacyBridge bridge = new PrivacyBridge(context);
        if (sharing) {
            try {
                bridge.attachClipboard(useShell ? shellContext(thread, runtime) : context);
            } catch (Exception failure) {
                bridge.unavailable('C', "context", failure);
                return;
            }
        }
        new Thread(bridge::receive, "privacy-input").start();
        bridge.out.println("VB1 READY");
        Looper.loop();
    }

    // createPackageContext 会继承系统上下文的 AppOps 归属。按本进程的客体 UID 创建独立应用上下文。
    private static Context shellContext(Class<?> thread, Object runtime) throws Exception {
        String pkg = "com.android.shell";
        Class<?> compatibility = Class.forName("android.content.res.CompatibilityInfo");
        Object loaded = thread.getMethod("getPackageInfo", String.class, compatibility, int.class)
                .invoke(runtime, pkg, compatibility.getField("DEFAULT_COMPATIBILITY_INFO").get(null), 0);
        if (loaded == null) throw new PackageManager.NameNotFoundException(pkg);
        Method create = Class.forName("android.app.ContextImpl").getDeclaredMethod(
                "createAppContext", thread, Class.forName("android.app.LoadedApk"));
        create.setAccessible(true);
        Context context = (Context) create.invoke(null, runtime, loaded);
        if (context.getApplicationInfo().uid != Process.myUid() || !pkg.equals(context.getOpPackageName()))
            throw new SecurityException("Guest clipboard identity mismatch");
        return context;
    }

    private void attachClipboard(Context context) {
        ClipboardManager service = context.getSystemService(ClipboardManager.class);
        if (service == null) throw new IllegalStateException("Clipboard unavailable");
        boolean readable = Build.VERSION.SDK_INT < 29 ||
                context.checkSelfPermission("android.permission.READ_CLIPBOARD_IN_BACKGROUND")
                        == PackageManager.PERMISSION_GRANTED;
        if (!readable) out.println("VB1 UNAVAILABLE C permission");
        clipboard = new ClipboardSync(service, false, new ClipboardSync.Port() {
            public boolean allowed(boolean read) { return !read || readable; }
            public void send(String frame) { out.println("VB1 " + frame); }
            public void event(String state) { out.println("VB1 CLIP " + state); }
        });
    }

    private void receive() {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(FileDescriptor.in), StandardCharsets.US_ASCII))) {
            for (;;) {
                String line = reader.readLine();
                if (line == null || line.length() > 90000) break;
                main.post(() -> command(line));
            }
        } catch (Exception closed) {
            out.println("VB1 CLOSED");
        } finally {
            main.post(() -> {
                if (clipboard != null) clipboard.close();
                else command("P");
                System.exit(0);
            });
        }
    }

    private void command(String line) {
        try {
            if (clipboard != null) {
                clipboard.receive(line);
            } else if (line.equals("S")) {
                new Thread(this::reportSensors, "privacy-sensors").start();
            } else if (line.equals("P")) {
                resetPosition();
            } else if (line.startsWith("H ")) {
                String[] parts = line.split(" ");
                long token = Long.parseLong(parts[1]);
                if (parts.length == 2) {
                    preparePosition(token);
                } else if (parts.length == 6 && demand != null && demand.accepts(token, parts[2])) {
                    Location sample = sample(parts[2], parts, 3);
                    withLocationSource(() -> publish(sample));
                }
            } else if (line.startsWith("P ")) {
                if (!preparePosition(0)) return;
                fix = sample(LocationManager.GPS_PROVIDER, line.split(" "), 1);
                tick.run();
            }
        } catch (RuntimeException denied) {
            unavailable(line.startsWith("H ") ? 'P' : line.charAt(0), "command", denied);
        }
    }

    private void reportSensors() {
        try {
            SensorManager manager = system.getSystemService(SensorManager.class);
            java.util.Set<Integer> types = new java.util.TreeSet<>();
            for (Sensor sensor : manager.getSensorList(Sensor.TYPE_ALL)) types.add(sensor.getType());
            StringBuilder result = new StringBuilder("VB1 SENSORS");
            for (int type : types) result.append(' ').append(type);
            out.println(result);
        } catch (RuntimeException failure) {
            unavailable('S', "enumerate", failure);
        }
    }

    private void resetPosition() {
        if (demand != null) demand.close();
        demand = null;
        fix = null;
        main.removeCallbacks(tick);
        submitted.clear();
        if (providers.isEmpty()) return;
        withLocationSource(() -> {
            for (String name : providers) {
                try { location.removeTestProvider(name); }
                catch (RuntimeException failure) { unavailable('P', "remove_" + name, failure); }
            }
        });
        providers.clear();
    }

    // 先发布客体定位源，再等待应用请求。注册定位源本身不采样、不生成坐标。
    private boolean preparePosition(long token) {
        resetPosition();
        if (location == null) location = system.getSystemService(LocationManager.class);
        if (location == null) {
            out.println("VB1 UNAVAILABLE P service");
            return false;
        }
        withLocationSource(() -> {
            addSource(LocationManager.GPS_PROVIDER);
            addSource(LocationManager.NETWORK_PROVIDER);
        });
        if (providers.isEmpty()) return false;
        if (token > 0) {
            demand = new ProviderDemand(location, system.getSystemService(AppOpsManager.class),
                    main, token, providers, this::withLocationSource, out);
            try {
                demand.start();
            } catch (Exception failure) {
                unavailable('P', "observe", failure);
                resetPosition();
                return false;
            }
        }
        withLocationSource(() -> {
            for (String source : providers) {
                try { location.setTestProviderEnabled(source, true); }
                catch (RuntimeException failure) { unavailable('P', "enable_" + source, failure); }
            }
        });
        return true;
    }

    private static Location sample(String name, String[] fields, int start) {
        Location value = new Location(name);
        value.setLatitude(Double.parseDouble(fields[start]));
        value.setLongitude(Double.parseDouble(fields[start + 1]));
        value.setAccuracy(Float.parseFloat(fields[start + 2]));
        return value;
    }

    private void unavailable(char service, String stage, Throwable failure) {
        Throwable cause = failure;
        for (int i = 0; i < 4 && cause.getCause() != null; i++) cause = cause.getCause();
        out.println("VB1 UNAVAILABLE " + service + " " + stage + " " + cause.getClass().getSimpleName());
    }

    // 模拟位置仅作用于当前客体的系统包，发布结束立即恢复原模式
    private void withLocationSource(Runnable publish) {
        String pkg = system.getOpPackageName();
        int uid = Process.myUid();
        if (!"android".equals(pkg) || uid != 1000 || System.getenv("A10VM_ROOTFS") == null)
            throw new SecurityException("Not the guest system");
        AppOpsManager ops = system.getSystemService(AppOpsManager.class);
        String op = "android:mock_location";
        int mode = Build.VERSION.SDK_INT >= 29 ? ops.unsafeCheckOpRawNoThrow(op, uid, pkg)
                : ops.checkOpNoThrow(op, uid, pkg);
        if (mode == AppOpsManager.MODE_ALLOWED) {
            publish.run();
            return;
        }
        try {
            int code = AppOpsManager.class.getField("OP_MOCK_LOCATION").getInt(null);
            Method set = AppOpsManager.class.getMethod("setMode", int.class, int.class, String.class, int.class);
            set.invoke(ops, code, uid, pkg, AppOpsManager.MODE_ALLOWED);
            try {
                publish.run();
            } finally {
                set.invoke(ops, code, uid, pkg, mode);
            }
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private void addSource(String name) {
        try {
            location.addTestProvider(name, false, false, false, false, true, true, true,
                    Criteria.POWER_LOW, Criteria.ACCURACY_FINE);
            providers.add(name);
        } catch (RuntimeException denied) {
            unavailable('P', "register_" + name, denied);
        }
    }

    private void publish(Location sample) {
        String name = sample.getProvider();
        sample.setTime(System.currentTimeMillis());
        sample.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        try {
            location.setTestProviderLocation(name, sample);
            if (!submitted.contains(name)) {
                submitted.add(name);
                out.println("VB1 LOCATION " + name);
            }
        } catch (RuntimeException denied) {
            unavailable('P', "submit_" + name, denied);
        }
    }

    // 只有自定义固定坐标需要定期发布。真机位置只转发本次请求收到的新样本。
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (fix == null) return;
            try {
                withLocationSource(() -> {
                    for (String name : providers) {
                        Location sample = new Location(fix);
                        sample.setProvider(name);
                        publish(sample);
                    }
                });
            } catch (RuntimeException denied) {
                unavailable('P', "publish", denied);
                return;
            }
            main.postDelayed(this, 2000);
        }
    };
}
