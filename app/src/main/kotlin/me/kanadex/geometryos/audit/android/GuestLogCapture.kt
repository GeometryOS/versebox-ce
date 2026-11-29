// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.audit.android

import me.kanadex.geometryos.audit.GuestLogPump
import me.kanadex.geometryos.audit.LogBufferStore
import me.kanadex.geometryos.audit.model.AuditPolicy
import me.kanadex.geometryos.audit.port.AuditFileSystem
import me.kanadex.geometryos.audit.policy.SourceLogRetention
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/*
 * 每台运行中的虚拟机一个客体日志泵，全部跑在一条后台线程上。
 *
 * 读增量跑得快是必须的，崩溃前最后几行要能立刻进缓冲；枚举目录跑得慢也没关系，
 * 一台跑久的实例有几百个日志文件，每一拍都给它们做一次 stat 没有意义。
 * 关闭时先补一次增量，再把泵丢掉，否则最后一段日志会落在缓冲外面。
 */
internal class GuestLogCapture(
    private val fs: AuditFileSystem,
    private val buffers: LogBufferStore,
    /** 源文件上限跟着缓冲容量走，设置里只有一个容量键。 */
    private val capacityBytes: () -> Int,
    private val policy: () -> AuditPolicy,
) {
    private class Capture(val pump: GuestLogPump, val directory: String, val windowLogPath: String) {
        var ticks = 0
    }

    private val captures = HashMap<String, Capture>()
    private var scheduler: ScheduledExecutorService? = null

    @Synchronized
    fun begin(vmId: String, directory: String, windowLogPath: String) {
        if (captures.containsKey(vmId)) return
        val pump = GuestLogPump(fs)
        pump.seal(directory)
        captures[vmId] = Capture(pump, directory, windowLogPath)
        startScheduler()
    }

    fun end(vmId: String) {
        flush(vmId)
        synchronized(this) { captures.remove(vmId) }
    }

    /** 收尾前补一次增量：归档必须包含关闭前最后写进文件的那几行。 */
    fun flush(vmId: String) {
        val capture = synchronized(this) { captures[vmId] } ?: return
        drain(vmId, capture)
    }

    private fun startScheduler() {
        if (scheduler != null) return
        val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "a10vm-guest-log")
        }
        scheduler = executor
        executor.scheduleWithFixedDelay({ tick() }, 0L, POLL_MILLIS, TimeUnit.MILLISECONDS)
    }

    private fun tick() {
        val active = synchronized(this) { captures.mapValues { it.value } }
        for ((vmId, capture) in active) drain(vmId, capture)
    }

    private fun drain(vmId: String, capture: Capture) {
        val batch = runCatching { capture.pump.poll(capture.directory, System.currentTimeMillis()) }
            .getOrNull() ?: return
        for ((channel, text) in batch.channels) buffers.append(vmId, channel, text)
        capSourceFiles(capture)
        trimWindowLog(capture)
    }

    /**
     * 客体进程的日志文件只当缓冲的输入用：缓冲读完且到了上限就清零。
     *
     * 上限就是该通道的缓冲容量，所以改设置里的容量，文件与缓冲一起变，不存在第二个旋钮。
     * 清零而不是取尾，是因为取尾之后泵会从头重读，把已经进过缓冲的行再灌一遍，
     * 归档里就会出现重复行。清零后泵的游标自动回到 0，新写入照样接得上。
     */
    private fun capSourceFiles(capture: Capture) {
        val capBytes = runCatching { capacityBytes().toLong() }.getOrDefault(0L)
        if (capBytes <= 0L) return
        for (cursor in runCatching { capture.pump.cursors() }.getOrDefault(emptyList())) {
            if (SourceLogRetention.decide(cursor.size, cursor.consumed, capBytes) != SourceLogRetention.Action.RESET) continue
            runCatching { fs.writeText(cursor.path, "") }
        }
    }

    /** 显示日志只追加写，每 2 秒看一次大小，超过上限裁到一半。 */
    private fun trimWindowLog(capture: Capture) {
        capture.ticks++
        if (capture.ticks % WINDOW_CHECK_TICKS != 0) return
        val capBytes = runCatching { policy().windowLogTailBytes }.getOrDefault(0L)
        if (capture.windowLogPath.isEmpty() || capBytes <= 0L) return
        val size = runCatching { fs.size(capture.windowLogPath) }.getOrDefault(0L)
        if (!SourceLogRetention.exceedsWindow(size, capBytes)) return
        runCatching { fs.truncateToTail(capture.windowLogPath, capBytes / 2) }
    }

    private companion object {
        const val POLL_MILLIS = 500L
        const val WINDOW_CHECK_TICKS = 4
    }
}