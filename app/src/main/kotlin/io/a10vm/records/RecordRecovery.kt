// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.records

import android.content.ContentValues
import android.content.Context
import android.util.Log
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.kanadex.geometryos.audit.ArchiveResult
import me.kanadex.geometryos.audit.OperationLogText
import me.kanadex.geometryos.audit.android.AuditBootstrap
import me.kanadex.geometryos.audit.json.ManifestJson
import me.kanadex.geometryos.backup.BackupLibrary

/*
 * 主进程负责上一进程遗留的操作记录。归档发布后才提交终态，
 * 发布前保留原始关键日志，发布后依据已验证的归档补交索引。
 */
object RecordRecovery {
    internal val processOwner = UUID.randomUUID().toString()
    private val lock = Mutex()
    private const val KEY_LOG = "key/operation.log"
    private val sequencePattern = Regex("seq=([0-9]+)]")

    suspend fun reconcile(context: Context): Int = reconcile(context, processOwner)

    internal enum class Checkpoint { CLEANED, PUBLISHED }

    internal suspend fun reconcile(
        context: Context, owner: String, checkpoint: (Checkpoint) -> Unit = {},
    ): Int = lock.withLock {
        val store = RecordStore.get(context)
        val pending = try {
            store.interruptedOperations(owner)
        } catch (failure: Exception) {
            Log.w("A10VM_RECORDS", "查询待恢复记录失败", failure)
            return@withLock 0
        }
        var count = 0
        for (entry in pending) {
            try {
                if (recover(context, store, entry, checkpoint)) count++
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w("A10VM_RECORDS", "记录 ${entry.record.id} 恢复未完成", failure)
                AuditBootstrap.emit(context, "operation_recovery_pending", mapOf("record" to entry.record.id,
                    "reason" to failure.javaClass.simpleName))
            }
        }
        count
    }

    private suspend fun recover(
        context: Context, store: RecordStore, entry: RecordStore.Interrupted, checkpoint: (Checkpoint) -> Unit,
    ): Boolean {
        val record = entry.record
        val at = entry.at ?: System.currentTimeMillis().also { time ->
            check(store.updateRunning(record.id, ContentValues().apply { put("interrupted_at", time) }))
        }
        val cleanup = entry.cleanup ?: when (record.kind) {
            RecordKind.BACKUP_VM, RecordKind.RESTORE_VM, RecordKind.IMPORT_VM_BACKUP ->
                BackupLibrary.get(context).discardInterruptedWorkspace(record.id)
            RecordKind.PREPARE_GUEST_EXPORT ->
                me.kanadex.geometryos.transfer.GuestExportWorkspace(context, record.vmId).discardInterrupted(record.id)
            else -> "此操作没有登记可回收的临时目录"
        }.also { message ->
            check(store.updateRunning(record.id, ContentValues().apply { put("recovery_cleanup", message) }))
            checkpoint(Checkpoint.CLEANED)
        }
        val detail = "应用未正常关闭，「${record.kind.label}」操作中断"
        val original = RecordCollector.pendingOperationLog(context, record.id)
        val source = File(original.parentFile, "recovery")
        val request = RecordCollector.hostArchiveRequest(context, record, RecordStatus.FAILED, source)
        val target = File(request.targetDir)
        val published = File(target, KEY_LOG)
        val terminal = "[recovery/failed] $detail"
        if (!isPublished(target, record, published, terminal)) {
            source.mkdirs()
            val input = original.takeIf(File::isFile)?.readText().orEmpty()
            val complete = input.substringBeforeLast('\n', "")
            var sequence = complete.lineSequence().mapNotNull {
                sequencePattern.find(it)?.groupValues?.get(1)?.toIntOrNull()
            }.maxOrNull()?.plus(1) ?: 0
            File(source, "operation.log").bufferedWriter().use { writer ->
                if (complete.isNotEmpty()) { writer.write(complete); writer.newLine() }
                if (input.isEmpty() || !input.endsWith('\n')) {
                    writer.write(OperationLogText.event(at, record.id, sequence++, "recovery", "evidence",
                        "原操作日志缺失或末行未写完，已保留可读取的完整行"))
                }
                writer.write(OperationLogText.event(at, record.id, sequence++, "recovery", "cleanup", cleanup))
                writer.write(OperationLogText.event(at, record.id, sequence, "recovery", "failed", detail))
            }
            val result = AuditBootstrap.engine(context).archive(request)
            check(result is ArchiveResult.Success && isPublished(target, record, published, terminal)) {
                "失败归档未发布：$result"
            }
        }
        checkpoint(Checkpoint.PUBLISHED)
        java.nio.file.Files.deleteIfExists(original.toPath())
        java.nio.file.Files.deleteIfExists(source.resolve("operation.log").toPath())
        java.nio.file.Files.deleteIfExists(source.toPath())
        original.parentFile?.let { java.nio.file.Files.deleteIfExists(it.toPath()) }
        val finished = store.updateRunning(record.id, ContentValues().apply {
            put("status", RecordStatus.FAILED.name)
            put("failure", detail)
            putNull("summary")
            put("finished_at", at)
            put("duration_ms", (at - record.startedAt).coerceAtLeast(0))
            put("log_dir", target.relativeTo(context.filesDir).invariantSeparatorsPath)
            put("event_count", published.useLines { lines -> lines.count { !it.contains("] | ") } })
        })
        if (finished) {
            AuditBootstrap.emit(context, "operation_interrupted", mapOf("record" to record.id, "kind" to record.kind.name))
        }
        return finished
    }

    private fun isPublished(target: File, record: VmRecord, log: File, terminal: String): Boolean {
        val manifest = try {
            ManifestJson.decode(File(target, "manifest.json").readText())
        } catch (_: java.io.FileNotFoundException) { null } ?: return false
        return manifest.recordId == record.id && manifest.vmId == record.vmId &&
            manifest.kind == record.kind.name && manifest.status == RecordStatus.FAILED.name &&
            manifest.files.any { it.path == KEY_LOG && log.isFile && log.length() == it.stored } &&
            log.useLines { lines -> lines.lastOrNull()?.endsWith(terminal) == true }
    }
}
