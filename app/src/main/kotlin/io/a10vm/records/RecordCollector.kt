package io.a10vm.records

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.util.Log
import me.kanadex.geometryos.audit.ArchiveRequest
import me.kanadex.geometryos.audit.ArchiveResult
import me.kanadex.geometryos.audit.model.ArchiveOutcome
import me.kanadex.geometryos.audit.policy.ScanRoot
import me.kanadex.geometryos.audit.android.AuditBootstrap
import me.kanadex.geometryos.audit.android.AuditIndex
import me.kanadex.geometryos.audit.model.SessionId
import io.a10vm.runtime.RomSpec
import io.a10vm.runtime.VmDevice
import io.a10vm.runtime.VmRegistry
import io.a10vm.ui.settings.AppPreferences
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.launch
import me.kanadex.geometryos.audit.BufferDump
import me.kanadex.geometryos.audit.LogChannel
import me.kanadex.geometryos.audit.OperationLogText
import me.kanadex.geometryos.audit.policy.SnapshotPlan

/**
 * 把一次操作「归档成一条记录」的采集器。
 *
 * 职责边界（docs/log-audit/04 §3）：
 * 1. 开始时写一条 RUNNING 索引（[begin]）；
 * 2. 结束时只组装 [me.kanadex.geometryos.audit.ArchiveRequest] 交给 `AuditEngine.archive`，
 *    白名单、2 MB 取尾、12 MB 预算、manifest.json、原子 rename 全部在 `:log-audit` 里；
 * 3. 全程只读运行时的日志，绝不篡改 vm 目录下任何日志文件。
 *
 * 旧实现把 `wanted()` / `MAX_FILE_BYTES` / `MAX_TOTAL_BYTES` / `archiveLogs()` 写在这里，
 * 于是"超过 2 MB 就整份跳过、超预算静默丢弃"成了产品行为（01 §4 P0-2）。
 * 这些现在已经删掉：阈值只允许存在于 `AuditPolicy`。
 */
object RecordCollector {
    private const val TAG = "A10VM_RECORDS"
    private const val MAX_RUNTIME_OPERATION_LOG_BYTES = 512 * 1024
    private val operationSequences = java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicInteger>()
    /** 关键流被上限裁过的记录：归档时要在清单里标出来，不许静默少一截。 */
    private val keyLogTrimmed = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
    private val liveChanges = MutableSharedFlow<Long>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal val operationChanges = liveChanges.asSharedFlow()
    private val pendingMetaArchives = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedQueue<Job>>()

    suspend fun awaitOperationArchives(vmId: String) {
        val queue = pendingMetaArchives[vmId] ?: return
        while (true) {
            val job = queue.poll() ?: break
            job.join()
        }
        if (queue.isEmpty()) pendingMetaArchives.remove(vmId, queue)
    }

    internal fun pendingOperationLog(context: Context, recordId: Long): File =
        File(context.filesDir, "records/.live-$recordId/operation.log")

    private fun writeOperationEvent(
        context: Context,
        file: File,
        vmId: String,
        recordId: Long,
        sequence: Int,
        stage: String,
        event: String,
        message: String,
        failure: Throwable? = null,
    ) {
        runCatching {
            file.parentFile?.mkdirs()
            val line = OperationLogText.event(
                System.currentTimeMillis(), recordId, sequence, stage, event, message, failure,
            )
            val channel = if (stage == "startup") LogChannel.STARTUP else LogChannel.OPERATION
            appendBounded(file, recordId, line.toByteArray(Charsets.UTF_8))
            liveChanges.tryEmit(recordId)
            AuditBootstrap.logBuffers(context).append(vmId, channel, line)
        }.onFailure { Log.w(TAG, "操作日志写入失败 record=$recordId stage=$stage", it) }
    }

    /**
     * 关键流落盘有上限，写满之后只保留尾部。
     *
     * 旧实现是"到 512 KiB 就不再追加"：文件停在半空，归档里那条关键日志比详情里看到的少一截，
     * 而且没有任何标记。现在改成取尾，并把裁剪记在 [keyLogTrimmed] 里，收尾写进清单。
     */
    private fun appendBounded(file: File, recordId: Long, frame: ByteArray) {
        if (file.length() + frame.size > MAX_RUNTIME_OPERATION_LOG_BYTES) {
            trimToTail(file, MAX_RUNTIME_OPERATION_LOG_BYTES.toLong() / 2)
            keyLogTrimmed[recordId] = true
        }
        file.appendBytes(frame)
    }

    /** 只保留最后 [keepBytes] 字节，并从整行开始，归档里的关键日志不能从半行起头。 */
    private fun trimToTail(file: File, keepBytes: Long) {
        val length = file.length()
        if (length <= keepBytes) return
        val bytes = java.io.RandomAccessFile(file, "r").use { input ->
            input.seek(length - keepBytes)
            val buffer = ByteArray(keepBytes.toInt())
            input.readFully(buffer)
            buffer
        }
        val firstBreak = bytes.indexOfFirst { it == '\n'.code.toByte() }
        file.writeBytes(if (firstBreak < 0) ByteArray(0) else bytes.copyOfRange(firstBreak + 1, bytes.size))
    }

    fun appendOperation(
        context: Context,
        recordId: Long?,
        device: VmDevice,
        stage: String,
        event: String,
        message: String,
        failure: Throwable? = null,
    ) {
        appendHostOperation(context, recordId, device.id, stage, event, message, failure)
    }

    internal fun appendHostOperation(
        context: Context, recordId: Long?, vmId: String, stage: String, event: String, message: String,
        failure: Throwable? = null,
    ) {
        val id = recordId?.takeIf { it > 0L } ?: return
        val sequence = operationSequences[id]?.getAndIncrement() ?: return
        writeOperationEvent(context, pendingOperationLog(context, id), vmId, id, sequence, stage, event, message, failure)
    }

    /** 记录总开关。键名唯一来源在 AppPreferences.KEY_COLLECT_RECORDS。 */
    private fun enabled(context: Context): Boolean = context
        .getSharedPreferences(AppPreferences.FILE_NAME, Context.MODE_PRIVATE)
        .getBoolean(AppPreferences.KEY_COLLECT_RECORDS, true)

    fun begin(context: Context, device: VmDevice, rom: RomSpec?, kind: RecordKind): Long? =
        beginHostOperation(context, device.id, device.name, device.romId, kind, rom)

    internal fun beginHostOperation(
        context: Context, vmId: String, vmName: String, romId: String, kind: RecordKind,
        rom: RomSpec? = null, force: Boolean = false,
    ): Long? = runCatching {
        if (!force && !enabled(context)) return@runCatching null
        val store = RecordStore.get(context)
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val values = ContentValues().apply {
            put("vm_id", vmId)
            put("vm_name", vmName)
            put("rom_id", romId)
            put("rom_name", rom?.name)
            put("android_version", rom?.androidVersion)
            put("api_level", rom?.apiLevel ?: 0)
            put("kind", kind.name)
            put("status", RecordStatus.RUNNING.name)
            put("process_owner", RecordRecovery.processOwner)
            put("started_at", System.currentTimeMillis())
            put("app_version", "${info.versionName} (${info.longVersionCode})")
            put("host_release", "Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
            put("host_model", "${Build.MANUFACTURER} ${Build.MODEL}")
        }
        val id = store.insert(values)
        if (id > 0L) {
            operationSequences[id] = java.util.concurrent.atomic.AtomicInteger(1)
            runCatching {
                val operationFile = pendingOperationLog(context, id)
                operationFile.parentFile?.mkdirs()
                operationFile.writeText("", Charsets.UTF_8)
                writeOperationEvent(context, operationFile, vmId, id, 0, kind.name, "accepted", "操作已登记")
            }.onFailure { Log.w(TAG, "操作日志初始化失败 record=$id", it) }
        }
        Log.i(TAG, "RECORD_BEGIN id=$id vm=${vmId} kind=$kind")
        id.takeIf { it > 0 }
    }.onFailure { Log.w(TAG, "RECORD_BEGIN 失败：${it.message}") }.getOrNull()

    /**
     * 写一条「没有客体日志」的记录（创建虚拟机、ROM 导入 / 删除）。
     *
     * 为什么一次写完而不是 begin + finish：这些动作在返回时成败已经确定，没有中间态；
     * 而且它们**不归档**（没有 vm/ 日志可收），只写索引行。归档只服务「能落出日志的运行过程」，
     * 见 docs/log-audit/04 §3。
     *
     * 状态由调用方给：**不许用界面状态反推**（见 2026-11-06 的两条检讨）。
     */
    fun recordMeta(
        context: Context,
        vmId: String,
        vmName: String,
        romId: String,
        romName: String?,
        apiLevel: Int,
        kind: RecordKind,
        status: RecordStatus,
        detail: String,
        startedAt: Long = System.currentTimeMillis(),
        operationEvents: List<String> = emptyList(),
        failure: Throwable? = null,
        onRecorded: ((Long) -> Unit)? = null,
    ) {
        if (!enabled(context)) return
        runCatching {
            val store = RecordStore.get(context)
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val now = System.currentTimeMillis()
            val headline = detail.lineSequence().firstOrNull { it.isNotBlank() }?.take(160)
            val values = ContentValues().apply {
                put("vm_id", vmId)
                put("vm_name", vmName)
                put("rom_id", romId)
                put("rom_name", romName)
                put("api_level", apiLevel)
                put("kind", kind.name)
                put("status", status.name)
                put("failure", if (status == RecordStatus.FAILED) headline ?: "未给出原因" else null)
                put("summary", if (status == RecordStatus.FAILED) null else headline)
                put("started_at", startedAt)
                put("finished_at", now)
                put("duration_ms", (now - startedAt).coerceAtLeast(0))
                put("app_version", info.versionName + " (" + info.longVersionCode + ")")
                put("host_release", "Android " + Build.VERSION.RELEASE + " / API " + Build.VERSION.SDK_INT)
                put("host_model", Build.MANUFACTURER + " " + Build.MODEL)
                put("event_count", operationEvents.size + 3)
            }
            val id = store.insert(values)
            if (id > 0L) {
                val job = AuditBootstrap.scope.launch(Dispatchers.IO) {
                    archiveMetaOperation(context.applicationContext, id, vmId, kind, status, startedAt, detail, operationEvents, failure)
                }
                pendingMetaArchives.getOrPut(vmId) { java.util.concurrent.ConcurrentLinkedQueue() }.add(job)
                onRecorded?.invoke(id)
            }
            Log.i(TAG, "RECORD_META id=$id vm=$vmId kind=$kind status=$status")
        }.onFailure { Log.w(TAG, "RECORD_META 失败：${it.message}") }
    }

    private suspend fun archiveMetaOperation(
        context: Context,
        id: Long,
        vmId: String,
        kind: RecordKind,
        status: RecordStatus,
        startedAt: Long,
        detail: String,
        events: List<String>,
        failure: Throwable?,
    ) {
        val recordsDir = File(context.filesDir, "records")
        val source = File(recordsDir, ".operation-$id")
        val target = File(recordsDir, archivePart(vmId) + "/" + id)
        try {
            source.deleteRecursively()
            check(source.mkdirs()) { "无法创建操作日志目录" }
            val log = File(source, "operation.log")
            val eventCount = log.bufferedWriter(Charsets.UTF_8).use { writer ->
                var sequence = 0
                fun event(name: String, message: String, at: Long, error: Throwable? = null) {
                    writer.write(OperationLogText.event(at, id, sequence++, kind.name, name, message, error))
                }
                event("accepted", "操作已登记", startedAt)
                events.forEach { event("step", it, System.currentTimeMillis()) }
                event(status.name.lowercase(), detail, System.currentTimeMillis(), failure)
                sequence
            }
            val result = AuditBootstrap.engine(context).archive(
                ArchiveRequest(
                    vmId = vmId,
                    recordId = id,
                    sessionId = SessionId.Legacy,
                    kind = kind.name,
                    status = status.name,
                    outcome = AuditIndex.outcome(status, kind),
                    targetDir = target.absolutePath,
                    roots = listOf(ScanRoot(source.absolutePath, "")),
                    expected = listOf("operation.log"),
                ),
            )
            when (result) {
                is ArchiveResult.Success -> {
                    RecordStore.get(context).update(id, ContentValues().apply {
                        put("log_dir", relativeToFiles(context, target.absolutePath))
                        put("event_count", eventCount)
                    })
                    AuditBootstrap.emit(context, "operation_archive_written", mapOf("record" to id, "kind" to kind.name))
                }
                is ArchiveResult.Failed -> {
                    AuditBootstrap.emit(context, "operation_archive_failed", mapOf("record" to id, "reason" to result.message))
                    Log.w(TAG, "操作日志归档失败 id=$id：${result.message}")
                }
            }
        } catch (problem: Throwable) {
            AuditBootstrap.emit(context, "operation_archive_failed", mapOf("record" to id, "reason" to (problem.message ?: problem.javaClass.simpleName)))
            Log.w(TAG, "操作日志归档失败 id=$id", problem)
        } finally {
            source.deleteRecursively()
        }
    }

    internal fun hostArchiveRequest(context: Context, record: VmRecord, status: RecordStatus, source: File) =
        ArchiveRequest(
            vmId = record.vmId,
            recordId = record.id,
            sessionId = SessionId.Legacy,
            kind = record.kind.name,
            status = status.name,
            outcome = AuditIndex.outcome(status, record.kind),
            targetDir = File(context.filesDir, "records/" + archivePart(record.vmId) + "/" + record.id).absolutePath,
            roots = listOf(ScanRoot(source.absolutePath, "key/")),
            expected = listOf("key/operation.log"),
        )

    internal fun finishHostOperation(
        context: Context, id: Long?, status: RecordStatus, detail: String, failure: Throwable? = null,
        restoredDevice: VmDevice? = null,
    ) {
        if (id == null) return
        try {
            val store = RecordStore.get(context)
            val original = store.find(id) ?: return
            val record = restoredDevice?.let { original.copy(vmId = it.id, vmName = it.name, romId = it.romId) } ?: original
            val pending = pendingOperationLog(context, id)
            appendHostOperation(context, id, original.vmId, "operation", status.name.lowercase(), detail, failure)
            val request = hostArchiveRequest(context, record, status, checkNotNull(pending.parentFile)).copy(
                keyTruncated = operationTruncation(id),
            )
            val result = kotlinx.coroutines.runBlocking { AuditBootstrap.engine(context).archive(request) }
            check(result is ArchiveResult.Success && result.manifest.files.any { it.path == "key/operation.log" }) {
                "操作关键日志未归档：$result"
            }
            val now = System.currentTimeMillis()
            if (store.updateRunning(id, ContentValues().apply {
                put("vm_id", record.vmId)
                put("vm_name", record.vmName)
                put("rom_id", record.romId)
                put("status", status.name)
                put(if (status == RecordStatus.FAILED) "failure" else "summary", detail.take(160))
                put("finished_at", now)
                put("duration_ms", (now - record.startedAt).coerceAtLeast(0))
                put("log_dir", relativeToFiles(context, request.targetDir))
                put("event_count", operationSequences[id]?.get() ?: 0)
            })) {
                pending.delete()
                pending.parentFile?.delete()
            }
        } catch (problem: Exception) {
            Log.w(TAG, "操作归档未完成 id=$id", problem)
        } finally {
            operationSequences.remove(id)
            keyLogTrimmed.remove(id)
        }
    }

    private fun operationTruncation(id: Long): String? =
        if (keyLogTrimmed[id] == true) SnapshotPlan.byteLabel(MAX_RUNTIME_OPERATION_LOG_BYTES.toLong() / 2) else null

    private fun archivePart(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).takeUnless { it.isBlank() || it == "." || it == ".." } ?: "unknown"

    /**
     * 收尾：归档 + 摘要 + 索引。
     *
     * @param session 本次运行所属的会话；没有会话的动作（改名等）用 [SessionId.Legacy]。
     */
    suspend fun finish(
        context: Context,
        recordId: Long?,
        device: VmDevice,
        kind: RecordKind,
        status: RecordStatus,
        detail: String,
        session: SessionId = SessionId.Legacy,
        /** 调用方已经取过快照时传进来，省一次最多 16 MB 的重读；null 表示现在取。 */
        dump: BufferDump? = null,
    ) {
        if (recordId == null || recordId <= 0) return
        runCatching {
            val store = RecordStore.get(context)
            val record = store.find(recordId) ?: return@runCatching
            appendOperation(context, recordId, device, "operation", status.name.lowercase(), detail)
            val pending = pendingOperationLog(context, recordId)
            AuditBootstrap.flushGuestLogs(context, device.id)
            val buffers = dump ?: AuditBootstrap.logBuffers(context).snapshot(device.id)
            val keyTruncated = if (keyLogTrimmed.remove(recordId) == true) {
                SnapshotPlan.byteLabel(MAX_RUNTIME_OPERATION_LOG_BYTES.toLong() / 2)
            } else {
                null
            }
            val baseRequest = AuditIndex.archiveRequest(context, device, recordId, session, kind, status)
            val request = baseRequest.copy(
                roots = baseRequest.roots.takeUnless { kind == RecordKind.COLLECT_LOGS }.orEmpty() +
                    ScanRoot(pending.parentFile!!.absolutePath, "key/"),
                expected = listOf("key/operation.log") + baseRequest.expected.filter { it != "operation.log" },
                buffers = buffers,
                keyTruncated = keyTruncated,
            )
            val result = AuditBootstrap.engine(context).archive(request)
            val archiveFailure = when (result) {
                is ArchiveResult.Failed -> result.message
                is ArchiveResult.Success -> result.manifest.missing.firstOrNull {
                    it.path.startsWith("buffers/") || it.path == "key/operation.log"
                }?.let { "${it.path} (${it.reason})" }
            }
            val finalStatus = if (kind == RecordKind.COLLECT_LOGS && archiveFailure != null) RecordStatus.FAILED else status
            val digest = if (kind == RecordKind.LAUNCH || kind == RecordKind.RECOVERY) {
                readDigest(File(request.targetDir))
            } else Digest(null, null, false, 0)
            val failure = if (finalStatus == RecordStatus.FAILED) {
                if (kind == RecordKind.COLLECT_LOGS && archiveFailure != null) "日志归档失败：$archiveFailure" else
                    digest.failure ?: detail.lineSequence().firstOrNull { it.isNotBlank() }?.take(160) ?: "未给出原因"
            } else {
                null
            }
            val summary = if (finalStatus == RecordStatus.FAILED) {
                null
            } else {
                val head = detail.lineSequence().firstOrNull()?.take(160).orEmpty()
                val base = when {
                    head.isNotBlank() -> head
                    digest.complete -> "${kind.label}完成"
                    digest.lastEvent != null -> "${kind.label}完成，但未走完启动：${digest.lastEvent}"
                    else -> "${kind.label}完成"
                }
                // 归档失败不改写操作状态：那会把"启动成功"说成"启动失败"，
                // 让记录列表说谎、也盖掉真正的失败原因。把结论写进这一行里。
                if (archiveFailure != null) "$base（归档失败：$archiveFailure）" else base
            }
            val now = System.currentTimeMillis()
            store.update(recordId, ContentValues().apply {
                put("status", finalStatus.name)
                put("failure", failure)
                put("summary", summary)
                put("finished_at", now)
                put("duration_ms", (now - record.startedAt).coerceAtLeast(0))
                put("log_dir", relativeToFiles(context, request.targetDir))
                put("event_count", digest.count)
            })
            Log.i(
                TAG,
                "RECORD_END id=$recordId vm=${device.id} kind=$kind status=$status " +
                    "files=${digest.count} archive=${if (archiveFailure == null) "ok" else archiveFailure}",
            )
            operationSequences.remove(recordId)
            if (result is ArchiveResult.Success && result.manifest.files.any { it.path == "key/operation.log" }) {
                pending.delete()
                pending.parentFile?.delete()
            }
        }.onFailure { Log.w(TAG, "RECORD_END 失败：${it.message}") }
    }

    /**
     * 手动收集：把此刻各通道缓冲里还活着的内容原样落成一条记录。
     *
     * 只取缓冲，不重新扫描实例目录，所以"收集"与"当时缓冲区里有什么"永远一致；
     * 客体通道也在里面（system/app），不再只有宿主事件。
     */
    suspend fun collectRecent(context: Context, device: VmDevice, rom: RomSpec?): VmRecord {
        AuditBootstrap.flushGuestLogs(context, device.id)
        val buffers = AuditBootstrap.logBuffers(context).snapshot(device.id)
        val kind = RecordKind.COLLECT_LOGS
        val id = checkNotNull(begin(context, device, rom, kind)) { "记录采集未开启或无法创建记录" }
        val detail = if (buffers.isEmpty) {
            "当前实例缓冲区里没有可收集的日志"
        } else {
            "已收集当前实例缓冲区日志（" + buffers.describe() + "）"
        }
        finish(
            context = context,
            recordId = id,
            device = device,
            kind = kind,
            status = RecordStatus.SUCCESS,
            detail = detail,
            session = AuditBootstrap.logBuffers(context).sessionOf(device.id),
            dump = buffers,
        )
        val record = checkNotNull(RecordStore.get(context).find(id))
        check(record.status == RecordStatus.SUCCESS) { record.failure ?: "日志归档未完成" }
        return record
    }

    /** 记录被删除时顺带清掉它的归档目录（索引与文件不同步会越长越胖）。 */
    fun deleteArchives(context: Context, records: List<VmRecord>) {
        for (record in records) {
            if (record.status == RecordStatus.RUNNING) continue
            val pending = pendingOperationLog(context, record.id)
            pending.delete()
            pending.parentFile?.delete()
            val dir = record.logDir ?: continue
            runCatching { File(context.filesDir, dir).deleteRecursively() }
            AuditBootstrap.emit(
                context,
                "archive_user_delete",
                mapOf("record" to record.id, "vm" to record.vmId),
            )
        }
    }

    private fun relativeToFiles(context: Context, absolute: String): String? =
        runCatching { File(absolute).relativeTo(context.filesDir).path }.getOrNull()

    private data class Digest(val failure: String?, val lastEvent: String?, val complete: Boolean, val count: Int)

    private fun readDigest(archive: File): Digest {
        val file = archive.walkTopDown().firstOrNull {
            it.isFile && it.name == "startup-events.log" &&
                !it.relativeTo(archive).invariantSeparatorsPath.startsWith("buffers/")
        }
            ?: return Digest(null, null, false, 0)
        val lines = LogDigest.parse(runCatching { file.readText() }.getOrDefault(""))
        return Digest(
            failure = LogDigest.failure(lines),
            lastEvent = LogDigest.lastEvent(lines),
            complete = LogDigest.bootComplete(lines),
            count = lines.size,
        )
    }
}
