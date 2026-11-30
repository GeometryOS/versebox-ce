// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.backup

import android.content.Context
import android.net.Uri
import io.a10vm.records.RecordCollector
import io.a10vm.records.RecordKind
import io.a10vm.records.RecordStatus
import io.a10vm.runtime.VmDevice
import io.a10vm.runtime.VmRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import me.kanadex.geometryos.audit.android.AuditBootstrap
import me.kanadex.geometryos.rom.RomPackage
import me.kanadex.geometryos.rom.RomRepository

/*
 * Restoration stages verified files and hands the embedded ROM to the ROM management flow.
 * The registry publishes the new instance only after that flow returns successfully.
 */
internal class BackupRestore(context: Context) {
    private val app = context.applicationContext
    private val library = BackupLibrary.get(app)
    private val registry by lazy { VmRegistry.get(app) }

    class Prepared internal constructor(
        internal val work: File,
        internal val archive: File,
        internal val tree: File,
        internal val manifest: BackupManifest,
        val romUri: Uri?,
        internal val recordId: Long,
    )

    fun prepare(
        id: UUID,
        publish: (BackupArchive.Progress) -> Unit,
        checkActive: () -> Unit,
        onStage: (String) -> Unit = {},
    ): Prepared {
        val recordId = checkNotNull(RecordCollector.beginHostOperation(
            app, id.toString(), "恢复虚拟机", "", RecordKind.RESTORE_VM, force = true,
        )) { "无法登记恢复操作" }
        fun step(message: String) = append(recordId, id, message)
        var workspace: File? = null
        try {
            step("读取备份 " + id)
            onStage("正在读取备份清单")
            val work = library.newWorkspace(recordId).also { workspace = it }
            val archive = library.archive(id)
            val meta = BackupArchive.readManifest(archive).also { require(it.id == id) }
            val tree = work.resolve("instance")
            var last: BackupArchive.Progress? = null
            var lastRecorded = 0L
            val progress: (BackupArchive.Progress) -> Unit = { value ->
                val now = System.nanoTime()
                if (last?.phase != value.phase || now - lastRecorded >= 1_000_000_000L ||
                    (value.files == value.totalFiles && last?.files != value.files)) {
                    step("phase=" + value.phase + " files=" + value.files + "/" + value.totalFiles + " bytes=" + value.bytes)
                    lastRecorded = now
                }
                last = value
                publish(value)
            }
            onStage("正在校验备份内容")
            val verified = BackupArchive.verify(
                archive, progress = progress, checkActive = checkActive, onOmitted = { omitted ->
                    step("备份内省略运行期端点 " + omitted.runtimeEntries + " 个，按原文保存链接 " +
                        omitted.literalLinks + " 个")
                },
            )
            check(verified == meta)
            step("备份条目已逐项校验")
            val romUri = meta.romArchive?.let {
                onStage("正在提取备份中的 ROM")
                step("正在提取备份中的 ROM")
                val rom = work.resolve("rom.zip")
                check(BackupArchive.extractRom(archive, rom, progress, checkActive) == meta)
                val selected = meta.settings.rom
                val properties = RomPackage.read(rom)
                require(!properties.placeholder && properties.key == selected.key &&
                    properties.payloadSha256 == selected.payloadSha256) { "备份 ROM 与所选版本不一致" }
                step("ROM 原包已验证，等待 ROM 管理导入 " + properties.key)
                Uri.fromFile(rom)
            }
            return Prepared(work, archive, tree, meta, romUri, recordId)
        } catch (failure: Exception) {
            workspace?.let { library.cleanupWorkspace(it, recordId, id.toString()) }
            finish(id, recordId, null, failure)
            throw failure
        }
    }

    fun commit(prepared: Prepared, name: String?, imported: RomRepository.Outcome?,
        publish: (BackupArchive.Progress) -> Unit = {}, checkActive: () -> Unit = {},
        onStage: (String) -> Unit = {},
    ): VmDevice {
        val manifest = prepared.manifest
        fun step(message: String) = append(prepared.recordId, manifest.id, message)
        var restored: VmDevice? = null
        var issue: Exception? = null
        try {
            val source = manifest.settings
            val selection = source.rom
            val binding = if (prepared.romUri != null) {
                val outcome = requireNotNull(imported) { "ROM 导入尚未完成" }
                val row = outcome.row
                require(row.key == selection.key && row.payloadSha256 == selection.payloadSha256) {
                    "ROM 导入返回了不同的版本"
                }
                step("ROM 管理导入返回 source=" + row.source.name + " duplicate=" + outcome.duplicate)
                selection.copy(source = row.source.name)
            } else {
                require(imported == null)
                step("备份未携带 ROM 原包，保留所选版本")
                selection
            }
            var lastReport = 0L
            onStage("正在恢复虚拟机文件")
            check(BackupArchive.restoreTree(prepared.archive, prepared.tree, { progress ->
                val now = System.nanoTime()
                if (now - lastReport >= 1_000_000_000L || progress.files == progress.totalFiles) {
                    step("恢复实例文件 " + progress.files + "/" + progress.totalFiles + " bytes=" + progress.bytes)
                    lastReport = now
                    publish(progress)
                }
            }, checkActive) == manifest)
            checkActive()
            onStage("正在登记新虚拟机")
            step("正在登记新虚拟机")
            val device = registry.commitRestored(
                source.copy(name = name?.ifBlank { source.name } ?: source.name, rom = binding),
                prepared.tree,
                ::step,
            )
            restored = device
            step("新实例设置写入并读回成功 id=" + device.id)
            return device
        } catch (failure: Exception) {
            issue = failure
            throw failure
        } finally {
            library.cleanupWorkspace(prepared.work, prepared.recordId, manifest.id.toString())
            finish(manifest.id, prepared.recordId, restored, issue)
        }
    }

    fun abort(prepared: Prepared, failure: Exception) {
        library.cleanupWorkspace(prepared.work, prepared.recordId, prepared.manifest.id.toString())
        finish(prepared.manifest.id, prepared.recordId, null, failure)
    }

    private fun append(recordId: Long, backupId: UUID, message: String) =
        RecordCollector.appendHostOperation(app, recordId, backupId.toString(), "restore", "step", message)

    private fun finish(id: UUID, recordId: Long, device: VmDevice?, failure: Exception?) {
        val status = when (failure) {
            null -> RecordStatus.SUCCESS
            is CancellationException -> RecordStatus.CANCELLED
            else -> RecordStatus.FAILED
        }
        RecordCollector.finishHostOperation(app, recordId, status, failure?.message ?: "已恢复虚拟机", failure, device)
        AuditBootstrap.emit(app, "vm_backup_restore", mapOf("backup" to id.toString(),
            "vm" to device?.id.orEmpty(), "status" to status.name, "reason" to failure?.message.orEmpty()))
    }
}
