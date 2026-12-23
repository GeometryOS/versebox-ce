// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.audit.android

import android.content.Context
import android.util.Log
import io.a10vm.ui.settings.AppPreferences
import me.kanadex.geometryos.audit.AuditEngine
import me.kanadex.geometryos.prompts.VmPrompts
import me.kanadex.geometryos.audit.DefaultAuditEngine
import me.kanadex.geometryos.audit.DeviceLayout
import me.kanadex.geometryos.audit.LogBufferCapacity
import me.kanadex.geometryos.audit.LogBufferStore
import me.kanadex.geometryos.audit.model.AuditEvent
import me.kanadex.geometryos.audit.model.AuditPolicy
import me.kanadex.geometryos.audit.model.SessionId
import me.kanadex.geometryos.audit.port.AuditClock
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch

/**
 * 进程内审计引擎的单例装配（docs/log-audit/04 §2 的最后一项）。
 *
 * 为什么是单例 + 独立单线程：
 * 1. 触发点唯一（服务启动 / 会话结束 / 用户显式操作），但调用方可能在主线程、服务线程或
 *    worker 线程上，必须有一条自己的串行通道，避免两次 maintain 交叉删同一批文件；
 * 2. 这条通道不能跟着 Service 生命周期走：Service 被杀时清理还要能继续收尾；
 * 3. 所有 IO 都在这一条线程上，主线程永远等不到一次 6 GB 的 `du`。
 */
object AuditBootstrap {
    private const val TAG = "A10VM_AUDIT"
    private const val AUDIT_DIR = "audit"
    private const val AUDIT_LOG = "audit.log"
    private const val BUFFER_DIR = "logbuf"

    private class Components(
        val filesDir: String,
        val fs: AndroidAuditFileSystem,
        val clock: AuditClock,
        val store: AuditPolicyStore,
        val sink: AuditEventFile,
        val engine: AuditEngine,
        val buffers: LogBufferStore,
        val capture: GuestLogCapture,
    )

    @Volatile private var components: Components? = null

    private val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            // 首次维护可能要删掉几个 GB 的旧日志：降到 background 优先级，
            // 免得和客体开机抢 IO（这条线程永远不在主线程上）。
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            runnable.run()
        }, "a10vm-audit")
    }.asCoroutineDispatcher()

    /** 审计自己的工作线程；`maintain` 内部还会再 `withContext(IO)`，两者不冲突。 */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatcher)

    fun engine(context: Context): AuditEngine = components(context).engine

    fun policy(context: Context): AuditPolicy = components(context).store.read()

    fun policyStore(context: Context): AuditPolicyStore = components(context).store

    fun fileSystem(context: Context): AndroidAuditFileSystem = components(context).fs

    /** 审计日志原文（最近 [maxBytes] 字节），给审计页/导出用。 */
    fun auditLogTail(context: Context, maxBytes: Long): String =
        components(context).sink.tail(maxBytes)

    /** 审计事件出口：清理之外的动作（.trash 删不掉、用户手动删记录）也要留痕。 */
    fun emit(context: Context, kind: String, fields: Map<String, Any>) {
        runCatching {
            components(context).sink.emit(AuditEvent(System.currentTimeMillis(), kind, fields))
        }
        val title = when (kind) {
            "network_adb_auto_connect" -> "网络 ADB 已连接"
            "network_adb_exit" -> "网络 ADB 意外停止"
            else -> return
        }
        val id = fields["vmId"] as? String ?: return
        val name = fields["vmName"] as? String ?: return
        val message = fields["detail"] as? String ?: return
        runCatching {
            VmPrompts.get(context).audit(id, name, kind, title, message, fields["recordId"] as? Long)
        }.onFailure { android.util.Log.w("Audit", "无法投递审计通知", it) }
    }

    /**
     * 进程内单例。夹具与真机都会换 filesDir，换了就重建，
     * 否则测试之间会互相读到对方的缓冲与归档索引。
     */
    private fun components(context: Context): Components {
        val app = context.applicationContext
        val root = app.filesDir.absolutePath
        components?.takeIf { it.filesDir == root }?.let { return it }
        return synchronized(this) {
            components?.takeIf { it.filesDir == root } ?: create(app).also { components = it }
        }
    }

    private fun create(context: Context): Components {
        val fs = AndroidAuditFileSystem()
        val clock = object : AuditClock {
            override fun now(): Long = System.currentTimeMillis()
        }
        val store = AuditPolicyStore(context)
        // 不在这里 mkdirs：AppState 是在组合期构造的，构造函数里做磁盘操作会卡首帧。
        // 目录由 AuditEventFile 第一次 appendText 时创建。
        val logPath = File(File(context.filesDir, AUDIT_DIR), AUDIT_LOG).absolutePath
        val sink = AuditEventFile(fs, clock, logPath) { store.read().auditLogBytesCap }
        val engine = DefaultAuditEngine(fs, clock, sink) { store.read() }
        val buffers = LogBufferStore(
            fs = fs,
            baseDir = File(context.filesDir, BUFFER_DIR).absolutePath,
            capacityProvider = { AppPreferences.get(context).logBufferCapacity.value.bytes },
        )
        return Components(
            filesDir = context.filesDir.absolutePath,
            fs = fs,
            clock = clock,
            store = store,
            sink = sink,
            engine = engine,
            buffers = buffers,
            capture = GuestLogCapture(
                fs = fs,
                buffers = buffers,
                capacityBytes = { AppPreferences.get(context).logBufferCapacity.value.bytes },
                policy = { store.read() },
            ),
        )
    }

    /** 各通道缓冲的唯一入口；记录采集与手动收集都从这里拿。 */
    fun logBuffers(context: Context): LogBufferStore = components(context).buffers

    /**
     * 会话开始：缓冲换成本次会话的目录，客体日志泵从这一刻开始读增量。
     * 上一轮的缓冲目录在 [LogBufferStore.beginSession] 里删掉，磁盘占用不会随运行次数增长。
     */
    fun beginCapture(context: Context, layout: DeviceLayout, session: SessionId) {
        val parts = components(context)
        runCatching {
            parts.buffers.beginSession(layout.vmId, session)
            parts.capture.begin(layout.vmId, layout.runtimeDir, layout.windowLogPath)
        }.onFailure { Log.w(TAG, "客体日志捕获启动失败：" + it.message) }
    }

    fun endCapture(context: Context, vmId: String) {
        runCatching { components(context).capture.end(vmId) }
            .onFailure { Log.w(TAG, "客体日志捕获收尾失败：" + it.message) }
    }

    /** 归档前补一次增量，避免最后几行落在缓冲外面。 */
    fun flushGuestLogs(context: Context, vmId: String) {
        runCatching { components(context).capture.flush(vmId) }
            .onFailure { Log.w(TAG, "客体日志补读失败：" + it.message) }
    }

    /** 虚拟机删除：缓冲目录、会话态与在跑的泵一并丢掉。 */
    fun forgetVm(context: Context, vmId: String) {
        val parts = components(context)
        parts.capture.end(vmId)
        parts.buffers.remove(vmId)
    }

    /** 设置页改了容量：在审计自己的线程上收缩已有缓冲，不在主线程搬文件。 */
    fun applyCapacity(context: Context, value: LogBufferCapacity) {
        val parts = components(context)
        scope.launch { runCatching { parts.buffers.setCapacity(value.bytes) } }
    }
}
