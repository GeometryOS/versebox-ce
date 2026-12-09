// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import io.a10vm.records.RecordCollector
import io.a10vm.records.RecordKind
import io.a10vm.records.RecordStatus
import io.a10vm.runtime.NativeGraphicsSession
import io.a10vm.runtime.VmDevice
import me.kanadex.geometryos.audit.android.ActiveRecordTasks
import me.kanadex.geometryos.file.GuestFileSelection
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/* The instance worker serializes preparation, SAF publication, selection changes and deletion. */
internal class GuestExportOperation(
    private val context: Context,
    private val device: VmDevice,
    private val directoryProvider: () -> GuestDirectory,
) {
    val workspace = GuestExportWorkspace(context, device.id)
    private val archive = GuestExportArchive()

    data class App(
        val source: ImportDraft.Source, val version: String?, val apk: String, val system: Boolean?,
        val icon: () -> android.graphics.drawable.Drawable?,
    )

    fun draft(): GuestExportWorkspace.Draft = workspace.load().draft

    /** 选择器读写草稿的唯一入口：文件与文件夹分别保存，键就是客体里的绝对路径。 */
    fun selection(): GuestFileSelection {
        val draft = draft()
        return GuestFileSelection.of(draft.files.map { it.key }, draft.folders.map { it.key })
    }

    fun applySelection(selection: GuestFileSelection) {
        val current = draft()
        val files = selection.files.map { key ->
            current.files.firstOrNull { it.key == key } ?: ImportDraft.Source(key, key.substringAfterLast('/'))
        }
        val folders = selection.folders.map { key ->
            current.folders.firstOrNull { it.key == key } ?: ImportDraft.Source(key, key.substringAfterLast('/'))
        }
        updateDraft(current.copy(files = files, folders = folders))
    }

    fun createDirectory(key: String, name: String): String = directoryProvider().createDirectory(key, name)

    fun updateDraft(draft: GuestExportWorkspace.Draft) {
        val current = workspace.load().draft
        if (draft == current) return
        if (draft.selection.isEmpty() && current.selection.isNotEmpty()) {
            clear()
            return
        }
        audited(RecordKind.UPDATE_GUEST_EXPORT_DRAFT, "已更新待导出选择") { _, check ->
            check()
            workspace.updateDraft(draft)
        }
    }

    fun directory(key: String): List<GuestDirectory.Entry> = directoryProvider().list(key)

    @Suppress("DEPRECATION")
    fun apps(session: NativeGraphicsSession): List<App> {
        val files = GuestDirectory(session.guestRoot().toPath())
        return GuestPackageCatalog(session::listInstalledPackages).list().map { item ->
            val path = try { files.packageFile(item.apk).toString() } catch (_: java.io.IOException) { null }
            val metadata = path?.let { context.packageManager.getPackageArchiveInfo(it, 0) }
                ?.takeIf { it.packageName == item.name }
            val application = metadata?.applicationInfo
            val label = application?.let {
                it.sourceDir = path
                it.publicSourceDir = path
                it.loadLabel(context.packageManager).toString()
            } ?: item.name
            App(ImportDraft.Source(item.name, label), metadata?.versionName, item.apk,
                application?.let { it.flags and ApplicationInfo.FLAG_SYSTEM != 0 }) {
                application?.loadIcon(context.packageManager)
            }
        }
    }

    fun prepare(session: NativeGraphicsSession, progress: (GuestExportArchive.Progress) -> Unit): GuestExportWorkspace.Ready {
        val state = workspace.load()
        val selected = state.draft.selection
        require(selected.isNotEmpty()) { "请先选择要导出的内容" }
        return audited(RecordKind.PREPARE_GUEST_EXPORT, "导出文件已准备，等待保存") { record, check ->
            val groups = selected.groupBy { if (it.kind == GuestExportArchive.Kind.Application) it else null }
            val records = linkedMapOf<GuestExportArchive.Selection?, Long>()
            val handles = mutableListOf<AutoCloseable>()
            val groupCancelled = AtomicBoolean()
            fun checkBatch() {
                check()
                if (groupCancelled.get()) throw CancellationException("导出已中止")
            }
            var prepared: GuestExportWorkspace.Ready? = null
            var failure: Exception? = null
            try {
                for ((key, entries) in groups) {
                    checkBatch()
                    val id = begin(if (key == null) RecordKind.EXPORT_GUEST_FILES else RecordKind.EXPORT_GUEST_APP)
                    records[key] = id
                    handles += ActiveRecordTasks.register(id) { groupCancelled.set(true) }
                    event(id, "selected", if (key == null) {
                        "已选择 " + entries.count { it.kind == GuestExportArchive.Kind.File } + " 个文件、" +
                            entries.count { it.kind == GuestExportArchive.Kind.Folder } + " 个文件夹"
                    } else key.key)
                }
                val root = session.guestRoot().toPath()
                val catalog = if (state.draft.apps.isEmpty()) emptyMap() else apps(session).associateBy { it.source.key }
                val packages = if (catalog.isEmpty()) null else GuestDirectory(root)
                val storage = if (state.draft.files.isEmpty()) null else directoryProvider()
                val target = workspace.newStage(record)
                val lastPhase = mutableMapOf<Long, Pair<GuestExportArchive.Phase, Int>>()
                val result = archive.prepare(target, device.name, selected, { key ->
                    when (key.kind) {
                        GuestExportArchive.Kind.Application -> catalog[key.key]?.let { app ->
                            val name = GuestExportArchive.applicationName(app.source.label, app.version.orEmpty())
                            val paths = GuestPackageCatalog(session::listInstalledPackages, session::packagePaths)
                                .paths(app.source.key)
                            val base = paths.firstOrNull { it.substringAfterLast('/') == "base.apk" } ?: paths.first()
                            if (paths.size == 1) {
                                listOf(GuestExportArchive.Source(name) {
                                    checkNotNull(packages).open(base.removePrefix("/"))
                                })
                            } else {
                                val directory = name.removeSuffix(".APK")
                                paths.map { path ->
                                    GuestExportArchive.Source(directory + "/" + path.substringAfterLast('/')) {
                                        checkNotNull(packages).open(path.removePrefix("/"))
                                    }
                                }
                            }
                        }.orEmpty()
                        GuestExportArchive.Kind.File -> listOf(GuestExportArchive.Source(key.key) { checkNotNull(storage).open(key.key) })
                        // 文件夹按整棵子树展开：保留文件夹自身的名字与内部结构，任何情况下都不走单文件直出。
                        GuestExportArchive.Kind.Folder -> checkNotNull(storage).walk(key.key, checkCancelled = ::checkBatch)
                            .files.map { entry ->
                                GuestExportArchive.Source(entry.key) { checkNotNull(storage).open(entry.key) }
                            }
                    }
                }, state.ready?.artifact, checkCancelled = ::checkBatch) { step ->
                    progress(step)
                    val id = if (step.selection?.kind == GuestExportArchive.Kind.Application) records[step.selection] else records[null]
                    for (targetId in listOfNotNull(record, id)) {
                        val phase = step.phase to step.index
                        if (lastPhase.put(targetId, phase) != phase) event(targetId, step.phase.name, "" + step.index + "/" + step.count)
                    }
                }
                checkBatch()
                workspace.publish(record, state.draft, result).also { prepared = it }
            } catch (error: Exception) {
                failure = error
                runCatching { workspace.discardInterrupted(record) }.onFailure(error::addSuppressed)
                throw error
            } finally {
                handles.forEach { it.close() }
                val manifest = prepared?.artifact?.manifest ?: (failure as? GuestExportArchive.NothingToExport)?.manifest
                for ((key, id) in records) {
                    val missing = manifest?.missing.orEmpty().count { if (key == null) it.kind == GuestExportArchive.Kind.File else it == key }
                    val count = groups.getValue(key).size
                    val status = when {
                        missing == count -> RecordStatus.FAILED
                        else -> outcome(failure)
                    }
                    val detail = when {
                        missing == count -> "未找到待导出的内容"
                        failure != null -> failure.message ?: "准备导出失败"
                        missing > 0 -> "已准备 " + (count - missing) + " 项，另有 $missing 项未找到"
                        else -> "已准备 $count 项，等待保存"
                    }
                    RecordCollector.finishHostOperation(context, id, status, detail, failure)
                }
            }
        }
    }

    fun save(readyRecord: Long, uri: Uri?, progress: (GuestExportArchive.Progress) -> Unit) {
        if (uri == null) {
            val record = begin(RecordKind.SAVE_GUEST_EXPORT)
            RecordCollector.finishHostOperation(context, record, RecordStatus.CANCELLED, "已取消选择保存位置，保留待导出文件")
            return
        }
        audited(RecordKind.SAVE_GUEST_EXPORT, "已保存到所选位置") { record, check ->
            val ready = checkNotNull(workspace.load().ready?.takeIf { it.record == readyRecord }) { "待保存的导出已失效" }
            event(record, "saving", "正在写入所选文件")
            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")) { "无法写入所选文件" }.use { output ->
                archive.save(ready.artifact, output, check, progress)
                output.flush()
            }
            workspace.clear()
            event(record, "cleanup", "已清理待导出内容和临时产物")
        }
    }

    fun clear() = audited(RecordKind.CLEAR_GUEST_EXPORT, "已清空待导出内容") { _, check ->
        check()
        workspace.clear()
    }

    private fun begin(kind: RecordKind) = checkNotNull(RecordCollector.beginHostOperation(
        context, device.id, device.name, device.romId, kind, force = true,
    )) { "无法登记导出操作" }

    private fun event(id: Long, phase: String, detail: String) =
        RecordCollector.appendOperation(context, id, device, "export", phase, detail)

    private fun outcome(failure: Exception?): RecordStatus = when (failure) {
        null -> RecordStatus.SUCCESS
        is CancellationException, is InterruptedException -> RecordStatus.CANCELLED
        else -> RecordStatus.FAILED
    }

    private fun <T> audited(kind: RecordKind, success: String, operation: (Long, () -> Unit) -> T): T {
        val record = begin(kind)
        val cancelled = AtomicBoolean()
        val handle = ActiveRecordTasks.register(record) { cancelled.set(true) }
        var error: Exception? = null
        try {
            return operation(record) { if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException("导出已中止") }
        } catch (failure: Exception) {
            error = failure
            throw failure
        } finally {
            handle.close()
            RecordCollector.finishHostOperation(context, record, outcome(error), error?.message ?: success, error)
        }
    }
}
