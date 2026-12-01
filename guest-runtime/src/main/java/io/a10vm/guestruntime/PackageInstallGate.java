package io.a10vm.guestruntime;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 安装会话的取消闸门。宿主在“强制终止”时先置取消标记，再销毁安装子进程；
 * 安装流程在每个命令边界检查它，失败后按既有路径 abandon 会话。
 */
public final class PackageInstallGate {
    private final AtomicBoolean cancelled = new AtomicBoolean();

    public void reset() { cancelled.set(false); }

    public void cancel() { cancelled.set(true); }

    public boolean isCancelled() { return cancelled.get(); }

    /** 只销毁安装角色，框架核心进程不在此列。返回销毁数量，0 表示当时没有在跑的安装。 */
    public int cancelChildren(Map<String, Process> children) {
        int destroyed = 0;
        synchronized (children) {
            for (Map.Entry<String, Process> child : children.entrySet()) {
                if (!child.getKey().startsWith("install-")) continue;
                child.getValue().destroyForcibly();
                destroyed++;
            }
        }
        return destroyed;
    }
}
