// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.bridge;

import android.app.AppOpsManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/*
 * 客体定位服务是请求的唯一来源。Android 15 直接通知各源的合并请求。
 * 9 和 10 的 AppOps 事件只负责唤醒检查，同一应用可以同时持有主动和被动监听。
 * 管道只传两个最短请求间隔，零表示该源空闲。
 */
final class ProviderDemand implements AutoCloseable {
    private static final String GPS = LocationManager.GPS_PROVIDER;
    private static final String NETWORK = LocationManager.NETWORK_PROVIDER;
    private final LocationManager location;
    private final AppOpsManager ops;
    private final Handler main;
    private final long token;
    private final List<String> providers;
    private final Consumer<Runnable> withSource;
    private final PrintStream output;
    private final Runnable refresh = this::refresh;
    private Object listener;
    private Method unregister;
    private Method requests;
    private Method interval;
    private int[] monitored;
    private boolean closed;
    private boolean failed;
    private long gps;
    private long network;

    ProviderDemand(LocationManager location, AppOpsManager ops, Handler main, long token,
            List<String> providers, Consumer<Runnable> withSource, PrintStream output) {
        this.location = location;
        this.ops = ops;
        this.main = main;
        this.token = token;
        this.providers = providers;
        this.withSource = withSource;
        this.output = output;
    }

    void start() throws ReflectiveOperationException {
        if (Build.VERSION.SDK_INT == 35) {
            Class<?> type = Class.forName("android.location.provider.ProviderRequest$ChangedListener");
            interval = Class.forName("android.location.provider.ProviderRequest").getMethod("getIntervalMillis");
            listener = callback(type, "onProviderRequestChanged");
            unregister = LocationManager.class.getMethod("removeProviderRequestChangedListener", type);
            LocationManager.class.getMethod("addProviderRequestChangedListener", Executor.class, type)
                    .invoke(location, (Executor) main::post, listener);
        } else {
            if (Build.VERSION.SDK_INT == 29) {
                requests = LocationManager.class.getMethod("getTestProviderCurrentRequests", String.class);
                interval = Class.forName("android.location.LocationRequest").getMethod("getInterval");
            } else if (Build.VERSION.SDK_INT != 28) {
                throw new UnsupportedOperationException();
            }
            Class<?> type = Class.forName("android.app.AppOpsManager$OnOpActiveChangedListener");
            monitored = new int[]{AppOpsManager.class.getField("OP_MONITOR_LOCATION").getInt(null)};
            listener = callback(type, "onOpActiveChanged");
            unregister = AppOpsManager.class.getMethod("stopWatchingActive", type);
            AppOpsManager.class.getMethod("startWatchingActive", int[].class, type).invoke(ops, monitored, listener);
        }
        main.post(refresh);
    }

    private Object callback(Class<?> type, String name) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                case "toString": return "ProviderDemand";
                default:
                    if (name.equals(method.getName())) {
                        if (monitored == null) changed((String) args[0], args[1]);
                        else main.post(refresh);
                    }
                    return null;
            }
        });
    }

    void changed(String source, Object request) {
        if (closed || !providers.contains(source)) return;
        try {
            long value = period((Long) interval.invoke(request));
            if (GPS.equals(source)) gps = value;
            if (NETWORK.equals(source)) network = value;
            refresh();
        } catch (ReflectiveOperationException failure) {
            unavailable(failure);
        }
    }

    private void refresh() {
        main.removeCallbacks(refresh);
        if (closed) return;
        try {
            boolean checking = false;
            if (monitored != null) {
                gps = network = 0;
                checking = location.isLocationEnabled() && hasMonitor();
                if (checking) {
                    if (requests != null) withSource.accept(this::readRequests);
                    else readLegacy();
                }
            }
            failed = false;
            report();
            // 同一包增减监听不一定触发 AppOps 边沿。活跃期复核并续期，空闲时只等待事件。
            if (gps > 0 || network > 0) main.postDelayed(refresh, 2000);
            else if (checking) main.postDelayed(refresh, 4000);
        } catch (Exception failure) {
            unavailable(failure);
        }
    }

    private boolean hasMonitor() throws ReflectiveOperationException {
        List<?> packages = (List<?>) AppOpsManager.class.getMethod("getPackagesForOps", int[].class)
                .invoke(ops, monitored);
        if (packages == null) return false;
        for (Object pkg : packages) {
            List<?> entries = (List<?>) pkg.getClass().getMethod("getOps").invoke(pkg);
            for (Object entry : entries) {
                if ((Boolean) entry.getClass().getMethod("isRunning").invoke(entry)) return true;
            }
        }
        return false;
    }

    private void readRequests() {
        try {
            for (String provider : providers) {
                long value = shortestPeriod((List<?>) requests.invoke(location, provider), interval);
                if (GPS.equals(provider)) gps = value;
                if (NETWORK.equals(provider)) network = value;
            }
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }

    static long shortestPeriod(List<?> requests, Method interval) throws ReflectiveOperationException {
        long minimum = Long.MAX_VALUE;
        for (Object request : requests) {
            long value = (Long) interval.invoke(request);
            if (value >= 0) minimum = Math.min(minimum, value);
        }
        return period(minimum);
    }

    // API 28 的 MockProvider 不保存请求。只解析客体服务的活跃记录区，不记录或持久化输出。
    private void readLegacy() throws Exception {
        IBinder service = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, android.content.Context.LOCATION_SERVICE);
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        try (BufferedReader input = new BufferedReader(new InputStreamReader(
                new ParcelFileDescriptor.AutoCloseInputStream(pipe[0]), StandardCharsets.UTF_8))) {
            try (ParcelFileDescriptor writer = pipe[1]) {
                service.dumpAsync(writer.getFileDescriptor(), new String[0]);
            }
            int active = activeRecords(input);
            if ((active & 1) != 0 && providers.contains(GPS) && location.isProviderEnabled(GPS)) gps = 1000;
            if ((active & 2) != 0 && providers.contains(NETWORK) && location.isProviderEnabled(NETWORK)) network = 1000;
        }
    }

    static int activeRecords(BufferedReader input) throws IOException {
        boolean section = false;
        int mask = 0;
        for (String line; (line = input.readLine()) != null;) {
            if (!section) {
                section = line.equals("  Active Records by Provider:");
            } else if (!line.startsWith("    ")) {
                return mask;
            } else if (line.startsWith("      UpdateRecord[gps ")) {
                mask |= 1;
            } else if (line.startsWith("      UpdateRecord[network ")) {
                mask |= 2;
            }
        }
        throw new IOException("Incomplete provider records");
    }

    static long period(long interval) {
        return interval == Long.MAX_VALUE || interval < 0 ? 0 : Math.max(interval, 1000);
    }

    boolean accepts(long generation, String provider) {
        return !closed && generation == token &&
                ((GPS.equals(provider) && gps > 0) || (NETWORK.equals(provider) && network > 0));
    }

    private void report() {
        output.println("VB1 DEMAND " + token + " " + gps + " " + network);
    }

    private void unavailable(Exception failure) {
        main.removeCallbacks(refresh);
        gps = network = 0;
        report();
        if (!failed) output.println("VB1 UNAVAILABLE P demand " + failure.getClass().getSimpleName());
        failed = true;
    }

    @Override public void close() {
        closed = true;
        main.removeCallbacks(refresh);
        if (unregister == null) return;
        try {
            unregister.invoke(monitored == null ? location : ops, listener);
        } catch (ReflectiveOperationException failure) {
            unavailable(failure);
        }
    }
}
