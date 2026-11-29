// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.audit.android

import me.kanadex.geometryos.audit.GuestLogPump
import me.kanadex.geometryos.audit.LogBufferStore
import me.kanadex.geometryos.audit.port.AuditFileSystem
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
) {
    private class Capture(val pump: GuestLogPump, val directory: String)

    private val captures = HashMap<String, Capture>()
    private var scheduler: ScheduledExecutorService? = null

    @Synchronized
    fun begin(vmId: String, directory: String) {
        if (captures.containsKey(vmId)) return
        val pump = GuestLogPump(fs)
        pump.seal(directory)
        captures[vmId] = Capture(pump, directory)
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
    }

    private companion object {
        const val POLL_MILLIS = 500L
    }
}
