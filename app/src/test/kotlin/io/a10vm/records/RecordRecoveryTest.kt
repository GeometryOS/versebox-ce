// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.records

import io.a10vm.runtime.VmRegistry
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import me.kanadex.geometryos.backup.BackupLibrary
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/* Tests the SQLite and archive boundary by interrupting the production recovery path between durable steps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordRecoveryTest {
    private val app = RuntimeEnvironment.getApplication()
    private val store = RecordStore.get(app)
    private val library = BackupLibrary.get(app)

    @Test fun retriesAfterCleanupAndPublicationWithoutRepeatingEvidence() = runBlocking {
        val id = begin(RecordKind.BACKUP_VM)
        val work = library.newWorkspace(id)
        File(work, "backup.zip").writeText("partial")
        RecordCollector.appendHostOperation(app, id, "fixture", "backup", "step", "正在写入备份包")
        val pending = RecordCollector.pendingOperationLog(app, id)
        pending.appendText("partial line")

        assertEquals(0, RecordRecovery.reconcile(app))
        assertTrue(work.isDirectory)
        assertEquals(0, RecordRecovery.reconcile(app, "next-process") {
            if (it == RecordRecovery.Checkpoint.CLEANED) error("fixture interruption after cleanup")
        })
        assertFalse(work.exists())
        assertEquals(RecordStatus.RUNNING, store.find(id)?.status)
        assertTrue(pending.isFile)
        assertEquals(0, RecordRecovery.reconcile(app, "third-process") {
            if (it == RecordRecovery.Checkpoint.PUBLISHED) error("fixture interruption after publish")
        })
        assertEquals(RecordStatus.RUNNING, store.find(id)?.status)
        val published = File(app.filesDir, "records/fixture/" + id + "/key/operation.log")
        val bytes = published.readBytes()
        assertEquals(1, RecordRecovery.reconcile(app, "fourth-process"))
        assertEquals(0, RecordRecovery.reconcile(app, "fifth-process"))
        val record = checkNotNull(store.find(id))
        assertEquals(RecordStatus.FAILED, record.status)
        assertTrue(record.failure.orEmpty().contains("应用未正常关闭"))
        assertArrayEquals(bytes, published.readBytes())
        val log = published.readText()
        assertTrue(log.contains("正在写入备份包"))
        assertTrue(log.contains("已清理"))
        assertFalse(log.contains("partial line"))
        assertTrue(RecordArchive.canExport(app, record))
        assertTrue(RecordArchive.entries(app, record).isEmpty())
        assertFalse(RecordArchive.keyEntries(app, record).isEmpty())
        assertEquals(1, log.lineSequence().count { it.contains("[recovery/failed]") })
        assertFalse(pending.exists())
    }

    @Test fun interruptedLaunchPreservesInstanceAndOtherBackupFiles() = runBlocking {
        val registry = VmRegistry.get(app)
        val vm = registry.create("android10")
        val guest = registry.rootOf(vm).resolve("vm/rootfs/data/sentinel")
        guest.parentFile!!.mkdirs()
        guest.writeText("guest data")
        val id = checkNotNull(RecordCollector.begin(app, vm, null, RecordKind.LAUNCH))
        RecordCollector.appendOperation(app, id, vm, "startup", "PREPARE", "准备客体")
        val unrelated = library.newWorkspace(id)
        val backup = File(app.filesDir, "backups/archives/backup.zip")
        backup.parentFile!!.mkdirs()
        backup.writeText("published backup")
        store.delete(listOf(id))
        assertEquals(RecordStatus.RUNNING, store.find(id)?.status)
        assertEquals(1, RecordRecovery.reconcile(app, "next-process"))
        assertEquals("guest data", guest.readText())
        assertTrue(unrelated.isDirectory)
        assertEquals("published backup", backup.readText())
        val row = checkNotNull(store.find(id))
        assertEquals(RecordStatus.FAILED, row.status)
        assertTrue(File(app.filesDir, row.logDir + "/key/operation.log").readText().contains("准备客体"))
    }

    @Test fun archivesMissingLiveLogAndRetriesIfPublicationIsBlocked() = runBlocking {
        val id = begin(RecordKind.BACKUP_VM)
        val pending = RecordCollector.pendingOperationLog(app, id)
        assertTrue(pending.delete())
        val blocked = File(app.filesDir, "records/fixture").apply { writeText("fixture") }
        assertEquals(0, RecordRecovery.reconcile(app, "next-process"))
        assertEquals(RecordStatus.RUNNING, store.find(id)?.status)
        assertTrue(blocked.delete())
        assertEquals(1, RecordRecovery.reconcile(app, "next-process"))
        val row = checkNotNull(store.find(id))
        assertEquals(RecordStatus.FAILED, row.status)
        assertTrue(File(app.filesDir, row.logDir + "/key/operation.log").readText().contains("原操作日志缺失"))
    }

    @Test fun unexpectedWorkspaceTypeKeepsRecordPendingAndPreservesTheFile() = runBlocking {
        val id = begin(RecordKind.BACKUP_VM)
        val target = library.newWorkspace(id)
        assertTrue(target.delete())
        target.writeText("unexpected file")
        assertEquals(0, RecordRecovery.reconcile(app, "next-process"))
        assertEquals(RecordStatus.RUNNING, store.find(id)?.status)
        assertEquals("unexpected file", target.readText())
        assertTrue(target.delete())
        assertEquals(1, RecordRecovery.reconcile(app, "next-process"))
        assertEquals(RecordStatus.FAILED, store.find(id)?.status)
    }

    @Test fun manifestOnlyArchiveIsPresentButNotShareable() {
        val id = 910001L
        val root = File(app.filesDir, "records/fixture/$id").apply { mkdirs() }
        File(root, "manifest.json").writeText(
            """{"schema":"versebox-record-manifest/1","recordId":$id,"vmId":"fixture","sessionId":"legacy","kind":"BACKUP_VM","status":"SUCCESS","createdAt":1,"complete":false,"files":[],"missing":[],"buffers":[]}""",
        )
        store.insert(android.content.ContentValues().apply {
            put("id", id)
            put("vm_id", "fixture")
            put("vm_name", "Fixture")
            put("rom_id", "android10")
            put("api_level", 29)
            put("kind", RecordKind.BACKUP_VM.name)
            put("status", RecordStatus.SUCCESS.name)
            put("summary", "fixture")
            put("started_at", 1L)
            put("finished_at", 2L)
            put("duration_ms", 1L)
            put("app_version", "fixture")
            put("host_release", "fixture")
            put("host_model", "fixture")
            put("log_dir", "records/fixture/$id")
            put("event_count", 0)
        })
        val record = checkNotNull(store.find(id))
        assertTrue(RecordArchive.hasArchive(app, record))
        assertFalse(RecordArchive.canExport(app, record))
    }

    @Test fun workspaceCleanupDoesNotFollowDirectoryLinks() = runBlocking {
        val outside = File(app.filesDir, "protected").apply { mkdir() }
        val sentinel = File(outside, "sentinel").apply { writeText("preserve") }
        val id = begin(RecordKind.RESTORE_VM)
        val work = library.newWorkspace(id)
        try {
            Files.createSymbolicLink(work.toPath().resolve("external"), outside.toPath())
        } catch (failure: java.io.IOException) {
            org.junit.Assume.assumeNoException(failure)
        }
        assertEquals(1, RecordRecovery.reconcile(app, "next-process"))
        assertFalse(work.exists())
        assertEquals("preserve", sentinel.readText())
    }

    private fun begin(kind: RecordKind): Long = checkNotNull(
        RecordCollector.beginHostOperation(app, "fixture", "Fixture", "android10", kind),
    )
}
