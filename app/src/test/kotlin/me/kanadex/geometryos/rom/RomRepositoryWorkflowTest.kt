// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.rom

import android.content.Context
import android.net.Uri
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import io.a10vm.ui.verse.AppState
import io.a10vm.ui.vm.CreateVmAction
import io.a10vm.ui.vm.CreateVmViewModel
import me.kanadex.geometryos.backup.BackupViewModel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import io.a10vm.records.RecordArchive
import io.a10vm.records.RecordCollector
import io.a10vm.records.RecordFilter
import io.a10vm.records.RecordKind
import io.a10vm.records.RecordStatus
import io.a10vm.records.RecordStore
import io.a10vm.runtime.VmRegistry
import io.a10vm.runtime.VmRomResolutionCache
import io.a10vm.runtime.romBinding
import me.kanadex.geometryos.backup.BackupArchive
import me.kanadex.geometryos.backup.BackupClient
import me.kanadex.geometryos.backup.BackupLibrary
import me.kanadex.geometryos.backup.BackupRestore
import me.kanadex.geometryos.backup.BackupRomSelection
import me.kanadex.geometryos.backup.BackupVmSettings
import me.kanadex.geometryos.boot.BootGateSequence

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RomRepositoryWorkflowTest {
    @Test
    fun importsListsRepairsAndReextractsUsingIsolatedData() {
        val context = RuntimeEnvironment.getApplication() as Context
        val work = Files.createTempDirectory(context.cacheDir.toPath(), "rom-workflow-").toFile()
        val payloadFile = File(work, "payload/rootfs/system/build.prop")
        payloadFile.parentFile!!.mkdirs()
        payloadFile.writeText("ro.build.version.release=15\n", Charsets.UTF_8)
        val payloadRoot = File(work, "payload")
        val payloadSha = RomHash.payloadSha256(payloadRoot).first
        val inputsText = JSONObject()
            .put("guestSdk", 35)
            .put("data", JSONArray().put(JSONObject()
                .put("name", "payload/rootfs/system/build.prop")
                .put("bytes", payloadFile.length())
                .put("sha256", RomHash.fileSha256(payloadFile))))
            .put("files", JSONArray())
            .toString()
        val propertiesText = listOf(
            "schema: versebox-rom/2",
            "id: android15",
            "romVersion: 9.8.7",
            "name: Android 15 Fixture",
            "androidVersion: 15",
            "apiLevel: 35",
            "description: Repository fixture",
            "inputs: versebox_inputs.json",
            "payloadRoot: payload/",
            "payloadBytes: " + payloadFile.length(),
            "payloadSha256: " + payloadSha,
            "libMode: rom",
            "packedBy: app-unit-test",
            "packedAt: test",
        ).joinToString("\n")
        val sourceZip = File(work, "android15-9.8.7.zip")
        ZipOutputStream(sourceZip.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(RomLayout.PROPERTIES))
            zip.write(propertiesText.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(RomLayout.INPUTS))
            zip.write(inputsText.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("payload/"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("payload/rootfs/system/build.prop"))
            zip.write(payloadFile.readBytes())
            zip.closeEntry()
        }
        val uri = Uri.fromFile(sourceZip)
        org.robolectric.shadows.ShadowStatFs.registerStats(context.filesDir, 1_000_000, 1_000_000, 1_000_000)
        val repository = RomRepository.get(context)
        val imported = repository.importFromUri(uri) {}
        assertFalse(imported.duplicate)
        runBlocking { RecordCollector.awaitOperationArchives("rom") }
        val backupRom = File(work, "backup-rom.zip")
        repository.openBackupArchive(RomRef(imported.row.key, imported.row.source, imported.row.payloadSha256)).use { input ->
            backupRom.outputStream().use(input::copyTo)
        }
        assertEquals(sourceZip.length(), backupRom.length())
        assertEquals(payloadSha, RomPackage.read(backupRom).payloadSha256)

        val device = VmRegistry.get(context).create(imported.row.key, payloadSha, RomSource.Imported.name)
        val rows = repository.rows()
        val row = rows.single { it.rowId == imported.row.rowId }
        assertEquals(sourceZip.length(), row.archiveBytes)
        assertTrue(row.extractedBytes > 0L)
        assertEquals(1, row.usedByVms)
        assertEquals(
            RomTexts.bytes(row.archiveBytes) + " / 已解包 " + RomTexts.bytes(row.extractedBytes) + " / 1 台虚拟机使用",
            RomTexts.meta(row),
        )
        assertTrue(device.id.isNotBlank())
        assertEquals(1, rows.sumOf { it.usedByVms })

        val layout = RomStorage.layout(context)
        val romDir = layout.dirFor(imported.row.key, payloadSha)
        val missing = File(romDir, "payload/rootfs/system/build.prop")
        missing.delete()
        repository.ensureUsable(imported.row.key, payloadSha, {})
        assertTrue(missing.isFile)
        runBlocking { RecordCollector.awaitOperationArchives("rom") }
        romDir.deleteRecursively()
        repository.ensureUsable(imported.row.key, payloadSha, {})
        assertTrue(missing.isFile)
        runBlocking { RecordCollector.awaitOperationArchives("rom") }

        RecordCollector.recordMeta(
            context = context,
            vmId = "rom",
            vmName = "ROM 管理",
            romId = imported.row.key,
            romName = imported.row.displayName,
            apiLevel = imported.row.apiLevel,
            kind = RecordKind.ROM_CHECK,
            status = RecordStatus.FAILED,
            detail = "CI异常堆栈夹具",
            failure = IllegalStateException("fixture failure"),
        )
        runBlocking { RecordCollector.awaitOperationArchives("rom") }
        val records = RecordStore.get(context).query(RecordFilter(vmId = "rom"))
        val importedRecord = records.single { it.kind == RecordKind.ROM_IMPORT }
        val repair = records.single { it.kind == RecordKind.ROM_REPAIR }
        val reextract = records.single { it.kind == RecordKind.ROM_REEXTRACT }
        assertTrue(repair.startedAt <= reextract.startedAt)
        assertNotNull(importedRecord.logDir)
        assertTrue(RecordArchive.entries(context, repair).any { it.path == "operation.log" })
        val failed = records.single { it.kind == RecordKind.ROM_CHECK }
        val operation = RecordArchive.readText(context, failed, "operation.log")
        assertTrue(operation.lineSequence().filter(String::isNotBlank).all {
            it.startsWith("[") && it.contains("[record=${failed.id} seq=")
        })
        assertTrue(operation.contains("[ERROR]"))
        assertTrue(operation.contains("| java.lang.IllegalStateException: fixture failure"))
        assertTrue(operation.lineSequence().any { it.contains("| \tat ") })

        val second = repository.importFromUri(Uri.fromFile(createRomFixture(work, "different same-version payload"))) {}
        assertEquals(imported.row.key, second.row.key)
        assertTrue(imported.row.payloadSha256 != second.row.payloadSha256)
        assertTrue(VmRegistry.get(context).setRomId(
            device.id, second.row.key, second.row.payloadSha256, second.row.source.name,
        ))
        repository.delete(second.row.rowId)

        val selected = RomRef(second.row.key, second.row.source, second.row.payloadSha256)
        val decision = RomVersionPolicy.decision(repository.versionEntries()[second.row.id].orEmpty(), selected)
        assertTrue(decision is RomVersionDecision.CurrentMissing)
        assertTrue(repository.resolve(second.row.key, second.row.payloadSha256) == null)
        assertTrue(repository.resolve(imported.row.key, payloadSha) != null)
        assertFalse(repository.hasArchive(second.row.key, second.row.payloadSha256))

        val registry = VmRegistry.get(context)
        val cache = VmRomResolutionCache()
        val revision = repository.revision.value
        fun resolve() = cache.resolve(checkNotNull(registry.find(device.id)).romBinding(), repository.revision.value) {
            repository.resolve(it.key, it.payload)
        }
        assertEquals(null, resolve())
        assertTrue(registry.setRomId(device.id, imported.row.key, payloadSha, imported.row.source.name))
        assertEquals(revision, repository.revision.value)
        assertEquals(romDir.canonicalFile, resolve()?.romRoot?.canonicalFile)
    }

    @Test
    fun operationStreamKeepsSameVmRecordsIndependentThroughArchive() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val device = VmRegistry.get(context).create("android15")
        val store = RecordStore.get(context)
        val first = checkNotNull(RecordCollector.begin(context, device, null, RecordKind.IMPORT_FILES))
        val second = checkNotNull(RecordCollector.begin(context, device, null, RecordKind.IMPORT_FILES))
        assertEquals(RecordStatus.RUNNING, store.find(first)?.status)
        val before = checkNotNull(RecordArchive.operationLog(context, checkNotNull(store.find(first)))).length()
        RecordCollector.appendOperation(context, first, device, "copy", "step", "first marker")
        RecordCollector.appendOperation(context, second, device, "copy", "step", "second marker")
        val running = checkNotNull(store.find(first))
        assertTrue(RecordArchive.keyEntries(context, running).single().bytes > before)
        assertFalse(checkNotNull(RecordArchive.operationLog(context, running)).readText().contains("second marker"))
        RecordCollector.finish(context, first, device, RecordKind.IMPORT_FILES, RecordStatus.FAILED, "first failure")
        RecordCollector.finish(context, second, device, RecordKind.IMPORT_FILES, RecordStatus.SUCCESS, "second success")
        val archived = checkNotNull(store.find(first))
        assertEquals(RecordStatus.FAILED, archived.status)
        assertEquals("first failure", archived.headline)
        assertTrue(RecordArchive.entries(context, archived).none { it.path.startsWith("key/") })
        val text = checkNotNull(RecordArchive.operationLog(context, archived)).readText()
        assertTrue(text.contains("first marker"))
        assertTrue(text.contains("first failure"))
        assertFalse(text.contains("second marker"))
        assertFalse(RecordCollector.pendingOperationLog(context, first).exists())
    }

    @Test
    fun logBufferCapacityRoundTripsAndCollectsHostEvidence() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val preferences = io.a10vm.ui.settings.AppPreferences.get(context)
        val backup = io.a10vm.ui.settings.SettingsBackup
        val capacity = me.kanadex.geometryos.audit.LogBufferCapacity.K256
        preferences.setLogBufferCapacity(capacity)
        val saved = backup.parse(backup.exportPayload(context, "fixture", 1L))
        preferences.setLogBufferCapacity(me.kanadex.geometryos.audit.LogBufferCapacity.M8)
        backup.apply(context, saved)
        preferences.reload()
        assertEquals(capacity, preferences.logBufferCapacity.value)
        val device = VmRegistry.get(context).create("android15")
        val id = checkNotNull(RecordCollector.begin(context, device, null, RecordKind.IMPORT_FILES))
        RecordCollector.appendOperation(context, id, device, "copy", "step", "fixture source")
        RecordCollector.finish(context, id, device, RecordKind.IMPORT_FILES, RecordStatus.SUCCESS, "fixture done")
        val collected = RecordCollector.collectRecent(context, device, null)
        assertEquals(RecordKind.COLLECT_LOGS, collected.kind)
        assertTrue(RecordArchive.readText(context, collected, "buffers/operation.log").contains("fixture source"))
    }

    @Test
    fun backupDetailReportsMeasuredRomSize() {
        val context = RuntimeEnvironment.getApplication()
        val work = Files.createTempDirectory(context.cacheDir.toPath(), "rom-size-").toFile()
        org.robolectric.shadows.ShadowStatFs.registerStats(context.filesDir, 1_000_000, 1_000_000, 1_000_000)
        val archive = createRomFixture(work, "measured size fixture")
        val properties = RomPackage.read(archive)
        val registry = VmRegistry.get(context)
        val device = registry.create(properties.key, properties.payloadSha256, RomSource.Imported.name)
        val root = registry.rootOf(device)
        root.resolve("vm/rootfs/data/local/sentinel").apply { checkNotNull(parentFile).mkdirs(); writeText("keep") }
        val settings = BackupVmSettings(device.name, "", BackupRomSelection(
            properties.id, properties.romVersion, properties.payloadSha256, RomSource.Imported.name, properties.name,
        ))
        val staged = work.resolve("size.zip")
        val manifest = BackupArchive.write(staged, root, settings, BackupClient(context.packageName, "test", 1), archive)
        val library = BackupLibrary.get(context)
        val id = library.publish(staged, manifest)
        val embedded = library.readEmbeddedRom(id) {}
        assertEquals(archive.length(), embedded.bytes)
        assertEquals(properties.key, embedded.properties.key)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val backup = BackupViewModel(context, AppState(context), scope)
            backup.dispatch(me.kanadex.geometryos.backup.BackupAction.ShowDetail(id))
            runBlocking {
                withTimeout(15_000) {
                    val detail = backup.state.first { !it.isLoadingDetail && it.detail != null }
                    assertEquals(archive.length(), detail.detailRomBytes)
                    assertTrue(checkNotNull(detail.detailRomTitle).contains(properties.romVersion))
                    assertTrue(detail.detailDate.isNotBlank())
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun romManagementPreselectsExactRowAndCreatesOnlyAfterConfirmation() {
        val context = RuntimeEnvironment.getApplication()
        val work = Files.createTempDirectory(context.cacheDir.toPath(), "create-from-rom-").toFile()
        org.robolectric.shadows.ShadowStatFs.registerStats(context.filesDir, 1_000_000, 1_000_000, 1_000_000)
        val repository = RomRepository.get(context)
        val row = repository.importFromUri(Uri.fromFile(createRomFixture(work, "create fixture"))) {}.row
        val registry = VmRegistry.get(context)
        val name = row.displayName + " 虚拟机"
        val source = registry.create(row.key, row.payloadSha256, row.source.name, row.displayName)
        assertEquals(name, source.name)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val app = AppState(context)
            val backup = BackupViewModel(context, app, scope)
            val roms = RomListViewModel(context, app, scope, RomListMode.Manage)
            runBlocking {
                withTimeout(15_000) {
                    roms.state.first { state -> state.rows.any { it.rowId == row.rowId } }
                    roms.dispatch(RomListAction.Create(row.rowId))
                    val route = checkNotNull(roms.state.first { it.createRoute != null }.createRoute)
                    assertEquals(row.rowId, route.romRowId)
                    val form = CreateVmViewModel(app, scope, backup, route)
                    form.state.first { it.rowId == row.rowId }
                    assertEquals(listOf(source), registry.list())
                    form.dispatch(CreateVmAction.SetName(name))
                    form.dispatch(CreateVmAction.Create)
                    val result = form.state.first { it.createdId != null || it.error != null }
                    val created = checkNotNull(registry.find(result.createdId)) { result.error.orEmpty() }
                    assertEquals("Android 15 Fixtur 虚拟机(1)", created.name)
                    assertEquals(row.key, created.romId)
                    assertEquals(row.payloadSha256, created.romPayload)
                    assertEquals(row.source.name, created.romSource)
                    RecordCollector.awaitOperationArchives(created.id)
                    val record = RecordStore.get(context).query(RecordFilter(vmId = created.id)).single { it.kind == RecordKind.CREATE_VM }
                    assertTrue(RecordArchive.readText(context, record, "operation.log").contains("虚拟机名称重复"))
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun restoreRoutesEmbeddedRomThroughImportEvenWhenAlreadyInstalled() {
        val context = RuntimeEnvironment.getApplication()
        val work = Files.createTempDirectory(context.cacheDir.toPath(), "backup-rom-workflow-").toFile()
        val archive = createRomFixture(work, "guest boot fixture")
        val properties = RomPackage.read(archive)
        val repository = RomRepository.get(context)
        val registry = VmRegistry.get(context)
        val library = BackupLibrary.get(context)
        val restore = BackupRestore(context)
        org.robolectric.shadows.ShadowStatFs.registerStats(context.filesDir, 1_000_000, 1_000_000, 1_000_000)
        val original = registry.create(properties.key, properties.payloadSha256, RomSource.Imported.name)
        val root = registry.rootOf(original)
        val sentinel = "vm/rootfs/data/local/backup-sentinel"
        root.resolve(sentinel).apply { checkNotNull(parentFile).mkdirs(); writeText("original data") }
        val settings = BackupVmSettings(original.name, "480x800@240", BackupRomSelection(
            properties.id, properties.romVersion, properties.payloadSha256, RomSource.Imported.name, properties.name,
        ))
        val staged = work.resolve("backup.zip")
        val manifest = BackupArchive.write(staged, root, settings, BackupClient(context.packageName, "test", 1), archive)
        val id = library.publish(staged, manifest)
        assertEquals(id, library.rows().single().id)
        assertTrue(repository.rowFor(RomRef(properties.key, RomSource.Imported, properties.payloadSha256)) == null)
        val vmIds = mutableSetOf(original.id)
        repeat(2) { index ->
            val prepared = restore.prepare(id, {}, {})
            val outcome = repository.importFromUri(checkNotNull(prepared.romUri)) {}
            assertEquals(index == 1, outcome.duplicate)
            val instance = restore.commit(prepared, "备份恢复 " + (index + 1), outcome)
            assertTrue(vmIds.add(instance.id))
            assertEquals(settings.displayMode, instance.displayMode)
            assertEquals(properties.payloadSha256, instance.romPayload)
            assertEquals("original data", registry.rootOf(instance).resolve(sentinel).readText())
            if (index == 1) runBlocking {
                val binding = RomRef(instance.romId, outcome.row.source, instance.romPayload)
                val extracted = repository.specOf(outcome.row).romRoot!!
                assertTrue(extracted.resolve("payload/rootfs/system/build.prop").delete())
                val sequence = BootGateSequence(context.resources)
                suspend fun gate() = sequence.run(
                    binding = { binding },
                    entries = { repository.versionEntries()[properties.id].orEmpty() },
                    inspect = { ref -> repository.rowFor(ref)?.let { row ->
                        BootGateSequence.Inspection(repository.gate(row), row.key, row.rowId)
                    } },
                    ask = { false },
                )
                assertEquals(BootGateSequence.Result.Repair(outcome.row.key, outcome.row.rowId), gate())
                repository.ensureUsable(outcome.row.key, outcome.row.payloadSha256, {})
                assertEquals(BootGateSequence.Result.Start, gate())
                assertEquals("original data", registry.rootOf(instance).resolve(sentinel).readText())
            }
        }
        assertEquals("original data", root.resolve(sentinel).readText())
        runBlocking { RecordCollector.awaitOperationArchives("rom") }
    }

    private fun createRomFixture(work: File, payloadText: String): File {
        val payload = File(work, "payload-" + payloadText.hashCode() + "/rootfs/system/build.prop")
        payload.parentFile!!.mkdirs()
        payload.writeText(payloadText, Charsets.UTF_8)
        val payloadRoot = payload.parentFile!!.parentFile!!.parentFile!!
        val sha = RomHash.payloadSha256(payloadRoot).first
        val inputs = JSONObject()
            .put("guestSdk", 35)
            .put("data", JSONArray().put(JSONObject()
                .put("name", "payload/rootfs/system/build.prop")
                .put("bytes", payload.length())
                .put("sha256", RomHash.fileSha256(payload))))
            .put("files", JSONArray())
            .toString()
        val properties = listOf(
            "schema: versebox-rom/2", "id: android15", "romVersion: 9.8.7",
            "name: Android 15 Fixture", "androidVersion: 15", "apiLevel: 35",
            "description: Repository fixture", "inputs: versebox_inputs.json", "payloadRoot: payload/",
            "payloadBytes: " + payload.length(), "payloadSha256: " + sha, "libMode: rom",
            "packedBy: app-unit-test", "packedAt: test",
        ).joinToString("\n")
        val zipFile = File(work, "fixture-" + payloadText.hashCode() + ".zip")
        ZipOutputStream(zipFile.outputStream()).use { zip ->
            val entries = linkedMapOf(
                RomLayout.PROPERTIES to properties.toByteArray(Charsets.UTF_8),
                RomLayout.INPUTS to inputs.toByteArray(Charsets.UTF_8),
                "payload/" to ByteArray(0),
                "payload/rootfs/system/build.prop" to payload.readBytes(),
            )
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return zipFile
    }
}
