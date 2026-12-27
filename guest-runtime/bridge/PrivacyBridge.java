// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.bridge;

import android.app.AppOpsManager;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Base64;
import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/*
 * 客体内的独立进程。只接受父进程管道中的纯文本和坐标，失去管道即撤销监听和定位源。
 * 所有系统服务均取自本次启动的客体框架。
 */
public final class PrivacyBridge {
    private final PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true);
    private final Handler main = new Handler(Looper.getMainLooper());
    private ClipboardManager clipboard;
    private LocationManager location;
    private final Context system;
    private final ArrayList<String> providers = new ArrayList<>();
    private final ArrayList<String> submitted = new ArrayList<>();
    private final ClipboardManager.OnPrimaryClipChangedListener listener = this::send;
    private boolean toHost;
    private boolean toGuest;
    private String previous;
    private Location fix;
    private ProviderDemand demand;

    private PrivacyBridge(Context context) {
        system = context;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || Integer.parseInt(args[0]) != Build.VERSION.SDK_INT ||
                Process.myUid() != 1000 || System.getenv("A10VM_ROOTFS") == null) return;
        if (Looper.myLooper() == null) Looper.prepareMainLooper();
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Context context = (Context) thread.getMethod("getSystemContext")
                .invoke(thread.getMethod("systemMain").invoke(null));
        PrivacyBridge bridge = new PrivacyBridge(context);
        new Thread(bridge::receive, "privacy-input").start();
        bridge.out.println("VB1 READY");
        Looper.loop();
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
                command("C 0");
                command("P");
                System.exit(0);
            });
        }
    }

    private void command(String line) {
        try {
            if (line.startsWith("C ")) {
                toGuest = line.equals("C BOTH") || line.equals("C TO_GUEST");
                boolean enable = line.equals("C BOTH") || line.equals("C TO_HOST");
                if ((enable || toGuest) && clipboard == null)
                    clipboard = system.getSystemService(ClipboardManager.class);
                if ((enable || toGuest) && clipboard == null) {
                    out.println("VB1 UNAVAILABLE C service");
                    return;
                }
                if (enable == toHost) return;
                if (enable) clipboard.addPrimaryClipChangedListener(listener);
                else clipboard.removePrimaryClipChangedListener(listener);
                previous = null;
                toHost = enable;
            } else if (line.startsWith("T ") && toGuest) {
                String value = new String(Base64.decode(line.substring(2), Base64.NO_WRAP), StandardCharsets.UTF_8);
                if (value.length() > 0 && !value.equals(previous)) {
                    previous = value;
                    clipboard.setPrimaryClip(ClipData.newPlainText("VerseBox", value));
                }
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

    private void send() {
        if (!toHost) return;
        try {
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() != 1 ||
                    !clip.getDescription().hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)) return;
            if (clip.getDescription().getExtras() != null &&
                    clip.getDescription().getExtras().getBoolean("android.content.extra.IS_SENSITIVE")) return;
            CharSequence text = clip.getItemAt(0).getText();
            if (text == null || text.length() == 0 || text.length() > 65536 || text.toString().equals(previous)) return;
            byte[] data = text.toString().getBytes(StandardCharsets.UTF_8);
            if (data.length > 65536) return;
            previous = text.toString();
            out.println("VB1 T " + Base64.encodeToString(data, Base64.NO_WRAP));
        } catch (RuntimeException denied) {
            unavailable('C', "read", denied);
        }
    }
}
