// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import io.a10vm.core.ApplicationSingleton
import io.a10vm.records.RecordCollector
import io.a10vm.records.RecordKind
import io.a10vm.records.RecordStatus
import kotlinx.coroutines.CancellationException
import me.kanadex.geometryos.audit.android.AuditBootstrap
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kanadex.geometryos.rom.RomTexts

/*
 * The private library indexes verified ZIPs for the list and owns their staging area.
 * Callers run file operations off the UI thread. UUIDs are the only disk keys.
 */
internal class BackupLibrary(context: Context) {
    data class Row(val id: UUID, val name: String, val romName: String, val bytes: Long,
        val romBytes: Long?, val createdAt: Long, val romId: String) {
        fun summary(zone: java.time.ZoneId): String = romName.ifBlank { romId } + "(" +
            me.kanadex.geometryos.shared.BackupDateGrouping.format(createdAt, zone).ifEmpty { "未知" } + "/" + romId + ")"
        val sizeLabel get() = me.kanadex.geometryos.rom.RomTexts.bytes(bytes) +
            (romBytes?.let { " / 含 ROM " + me.kanadex.geometryos.rom.RomTexts.bytes(it) } ?: "")
    }

    private val app = context.applicationContext
    private val home get() = File(app.filesDir, "backups")
    private val archives get() = File(home, "archives")
    private val lock = Any()
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    private val database = object : SQLiteOpenHelper(app, "vm-backups.db", null, 2) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE backup (
                    id TEXT PRIMARY KEY NOT NULL,
                    name TEXT NOT NULL,
                    rom_name TEXT NOT NULL,
                    bytes INTEGER NOT NULL,
                    rom_bytes INTEGER,
                    created_at INTEGER NOT NULL,
                    rom_id TEXT NOT NULL
                )
            """.trimIndent())
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) db.execSQL("ALTER TABLE backup ADD COLUMN rom_id TEXT NOT NULL DEFAULT ''")
        }
    }

    fun rows(): List<Row> = synchronized(lock) {
        database.readableDatabase.query("backup", null, null, null, null, null, "created_at DESC, id").use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(Row(UUID.fromString(cursor.getString(0)), cursor.getString(1), cursor.getString(2),
                        cursor.getLong(3), if (cursor.isNull(4)) null else cursor.getLong(4), cursor.getLong(5), cursor.getString(6).ifEmpty {
                            val id = UUID.fromString(cursor.getString(0))
                            runCatching { BackupArchive.readHeader(archive(id)).settings.rom.id }.getOrDefault("未知")
                        }))
                }
            }
        }
    }

    private fun stagingRoot(): java.nio.file.Path {
        val root = app.filesDir.canonicalFile.toPath()
        val staging = root.resolve("backups/staging")
        check(staging.toFile().canonicalFile.toPath() == staging) { "备份临时区路径异常" }
        return staging
    }

    fun newWorkspace(recordId: Long): File {
        require(recordId > 0)
        val staging = stagingRoot()
        Files.createDirectories(staging)
        return Files.createDirectory(staging.resolve("record-$recordId")).toFile()
    }

    fun discardInterruptedWorkspace(recordId: Long): String {
        require(recordId > 0)
        val target = stagingRoot().resolve("record-$recordId")
        val label = "backups/staging/record-$recordId"
        if (Files.notExists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return "$label 已不存在"
        check(Files.isDirectory(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "$label 不是操作工作目录" }
        discardWorkspace(target.toFile())
        return "$label 已清理"
    }

    fun discardWorkspace(work: File) {
        val target = work.toPath()
        check(target.parent == stagingRoot() && Files.isDirectory(target, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        Files.walk(target).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
    }

    fun cleanupWorkspace(work: File, record: Long?, vmId: String) {
        val problem = runCatching { discardWorkspace(work) }.exceptionOrNull()
        RecordCollector.appendHostOperation(app, record, vmId, "backup", "cleanup",
            if (problem == null) "备份临时工作区已清理" else "备份临时工作区清理失败", problem)
        if (problem != null) AuditBootstrap.emit(app, "vm_backup_staging_cleanup_failed",
            mapOf("record" to (record ?: 0L), "reason" to problem.javaClass.simpleName))
    }

    fun archive(id: UUID): File = File(archives, "$id.zip").also {
        require(it.isFile) { "备份文件不存在" }
    }

    fun publish(staged: File, metadata: BackupManifest): UUID = synchronized(lock) {
        val id = metadata.id
        val db = database.writableDatabase
        db.query("backup", arrayOf("id"), "id=?", arrayOf(id.toString()), null, null, null).use {
            require(!it.moveToFirst()) { "该备份已在列表中" }
        }
        Files.createDirectories(archives.toPath())
        val finalFile = File(archives, "$id.zip")
        Files.move(staged.toPath(), finalFile.toPath())
        try {
            db.insertOrThrow("backup", null, ContentValues().apply {
                put("id", id.toString())
                put("name", metadata.settings.name)
                put("rom_name", metadata.settings.rom.name)
                put("bytes", finalFile.length())
                put("rom_bytes", metadata.romArchive?.bytes)
                put("created_at", metadata.createdAtMillis)
                put("rom_id", metadata.settings.rom.id)
            })
        } catch (failure: Exception) {
            try { Files.move(finalFile.toPath(), staged.toPath()) } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
        changes.value++
        id
    }

    fun import(
        uri: Uri,
        progress: (BackupArchive.Progress) -> Unit,
        checkActive: () -> Unit,
        onStage: (String) -> Unit = {},
    ): UUID {
        val record = checkNotNull(RecordCollector.beginHostOperation(
            app, "backups", "导入虚拟机备份", "", RecordKind.IMPORT_VM_BACKUP, force = true,
        )) { "无法登记导入操作" }
        fun stage(text: String) {
            RecordCollector.appendHostOperation(app, record, "backups", "backup", "step", text)
            onStage(text)
        }
        var work: File? = null
        var failure: Exception? = null
        try {
            val workspace = newWorkspace(record).also { work = it }
            val staged = File(workspace, "incoming.zip")
            val total = runCatching {
                app.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
            }.getOrNull() ?: -1L
            stage(backupCopyStage("正在复制备份文件", 0L, total))
            requireNotNull(app.contentResolver.openInputStream(uri)) { "无法读取备份文件" }.use { input ->
                staged.outputStream().buffered().use { output ->
                    val bytes = ByteArray(DEFAULT_BUFFER_SIZE * 8)
                    var copied = 0L
                    var reported = 0L
                    while (true) {
                        checkActive()
                        val read = input.read(bytes)
                        if (read < 0) break
                        output.write(bytes, 0, read)
                        copied += read
                        val now = System.nanoTime()
                        if (now - reported >= 500_000_000L) {
                            reported = now
                            onStage(backupCopyStage("正在复制备份文件", copied, total))
                        }
                    }
                    onStage(backupCopyStage("正在复制备份文件", copied, total))
                }
            }
            stage("正在校验备份内容")
            val metadata = BackupArchive.verify(staged, progress, checkActive)
            checkActive()
            stage("正在登记备份")
            return publish(staged, metadata)
        } catch (problem: Exception) {
            failure = problem
            throw problem
        } finally {
            work?.let { cleanupWorkspace(it, record, "backups") }
            finishOperation(record, failure, "备份已导入")
        }
    }

    data class EmbeddedRom(
        val properties: me.kanadex.geometryos.rom.RomProperties,
        /** 归档内 ROM 条目的实测字节数，展示与占用都以它为准。 */
        val bytes: Long,
    )

    fun readEmbeddedRom(id: UUID, checkActive: () -> Unit): EmbeddedRom =
        BackupArchive.readEmbeddedRomMetadata(archive(id)) { manifest, bytes, input ->
            require(bytes > 0L) { "备份内 ROM 为空" }
            val properties = me.kanadex.geometryos.rom.RomPackage.readMetadata(input, checkActive)
            require(properties.key == manifest.settings.rom.key &&
                properties.payloadSha256 == manifest.settings.rom.payloadSha256) { "备份 ROM 与所选版本不一致" }
            EmbeddedRom(properties, bytes)
        }

    fun export(id: UUID, uri: Uri) {
        val record = RecordCollector.beginHostOperation(app, id.toString(), "导出虚拟机备份", "", RecordKind.EXPORT_VM_BACKUP)
        var failure: Exception? = null
        try {
            RecordCollector.appendHostOperation(app, record, id.toString(), "backup", "step", "正在写入所选导出文件")
            synchronized(lock) {
                archive(id).inputStream().buffered().use { input ->
                    requireNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "无法写入导出文件" }.use { output ->
                        input.copyTo(output)
                    }
                }
            }
        } catch (problem: Exception) {
            failure = problem
            throw problem
        } finally {
            finishOperation(record, failure, "备份已导出")
        }
    }

    private fun finishOperation(record: Long?, failure: Exception?, success: String) {
        val status = when (failure) {
            null -> RecordStatus.SUCCESS
            is CancellationException -> RecordStatus.CANCELLED
            else -> RecordStatus.FAILED
        }
        RecordCollector.finishHostOperation(app, record, status, failure?.message ?: success, failure)
    }

    fun share(id: UUID) {
        val uri = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", archive(id))
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            clipData = android.content.ClipData.newUri(app.contentResolver, "备份", uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        app.startActivity(android.content.Intent.createChooser(intent, "分享备份")
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun delete(id: UUID) = synchronized(lock) {
        val original = File(archives, "$id.zip").toPath()
        val removed = File(archives, "$id.removing").toPath()
        val db = database.writableDatabase
        val moved = Files.exists(original)
        if (moved) Files.move(original, removed)
        try {
            check(db.delete("backup", "id=?", arrayOf(id.toString())) == 1) { "找不到该备份" }
        } catch (failure: Exception) {
            if (moved) try { Files.move(removed, original) } catch (rollback: Exception) {
                failure.addSuppressed(rollback)
            }
            throw failure
        }
        changes.value++
        Files.deleteIfExists(removed)
        Unit
    }

    companion object {
        private val shared = ApplicationSingleton { BackupLibrary(it) }

        fun get(context: Context): BackupLibrary = shared.of(context)
    }
}

// 复制阶段的进度文案：已复制字节总在，总量未知时只报已复制
internal fun backupCopyStage(label: String, done: Long, total: Long): String {
    val suffix = if (total > 0L) " / " + RomTexts.bytes(total) else ""
    return label + " " + RomTexts.bytes(done) + suffix
}
