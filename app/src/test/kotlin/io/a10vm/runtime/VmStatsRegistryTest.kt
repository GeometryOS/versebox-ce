// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.runtime

import io.a10vm.records.RecordCollector
import io.a10vm.ui.vm.vmRuntimeDuration
import io.a10vm.records.RecordFilter
import io.a10vm.records.RecordStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/*
 * 运行统计只依赖注册表：记录归档被清掉之后，创建与启动时间仍然可读。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VmStatsRegistryTest {
    @Test fun nonDefaultSortSurvivesSettingsExportAndRestore() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = io.a10vm.ui.settings.AppPreferences.get(context)
        val original = prefs.vmListOrder.value
        val custom = me.kanadex.geometryos.shared.VmListOrder(
            me.kanadex.geometryos.shared.VmListOrder.Field.Name,
            me.kanadex.geometryos.shared.VmListOrder.Direction.Ascending,
        )
        val backup = io.a10vm.ui.settings.SettingsBackup
        try {
            prefs.setVmListOrder(custom)
            val preview = backup.parse(backup.exportPayload(context, "test", 1L))
            prefs.setVmListOrder(me.kanadex.geometryos.shared.VmListOrder())
            backup.apply(context, preview)
            prefs.reload()
            assertEquals(custom, prefs.vmListOrder.value)
        } finally {
            prefs.setVmListOrder(original)
        }
    }

    @Test fun formatsRunningCompletedAndInterruptedSessions() {
        val start = 1_700_000_000_000L
        val duration = ::vmRuntimeDuration
        assertEquals("0 秒", duration(start, start, false, start))
        assertEquals("1 分 5 秒", duration(start, start + 65_000, false, start + 100_000))
        assertEquals("1 小时 1 分 1 秒（运行中）", duration(start, 0, true, start + 3_661_000))
        assertEquals("未知", duration(start, 0, false, start + 3_661_000))
    }

    @Test fun taskWindowRetainsStoppedCycleAndExcludesOtherInstances() {
        val context = RuntimeEnvironment.getApplication()
        val registry = VmRegistry.get(context)
        val first = registry.create("android15@1.0.0", "", "Builtin", "First VM")
        val second = registry.create("android15@1.0.0", "", "Builtin", "Second VM")
        val store = RecordStore.get(context)
        val kind = io.a10vm.records.RecordKind.IMPORT_FILES
        val status = io.a10vm.records.RecordStatus.SUCCESS
        fun record(device: VmDevice, at: Long) = RecordCollector.recordMeta(
            context, device.id, device.name, device.romId, null, 35, kind, status, at.toString(), startedAt = at,
        )
        fun visible() = registry.taskWindow(first.id)?.let { (start, end) ->
            store.query(RecordFilter(vmId = first.id, kind = kind, status = status, from = start, to = end)).map { it.startedAt }
        }.orEmpty()

        assertTrue(visible().isEmpty())
        record(first, 9)
        registry.beginTaskWindow(first.id, 10)
        record(first, 10)
        record(second, 11)
        record(first, 19)
        assertEquals(listOf(19L, 10L), visible())
        registry.endTaskWindow(first.id, 20)
        record(first, 21)
        registry.endTaskWindow(first.id, 23)
        assertEquals(10L to 20L, registry.taskWindow(first.id))
        assertEquals(listOf(19L, 10L), visible())
        registry.beginTaskWindow(first.id, 30)
        assertTrue(visible().isEmpty())
        record(first, 31)
        assertEquals(listOf(31L), visible())
        runBlocking {
            RecordCollector.awaitOperationArchives(first.id)
            RecordCollector.awaitOperationArchives(second.id)
        }
    }

    @Test fun statsSurviveRecordCleanup() {
        val context = RuntimeEnvironment.getApplication()
        val registry = VmRegistry.get(context)
        val device = registry.create("android15@1.0.0", "", "Builtin", "Android 15")
        assertTrue(device.createdAt > 0L)
        assertEquals(0L, device.bootAt)

        val started = 1_700_000_000_000L
        assertTrue(registry.markSessionStarted(device.id, started))
        val running = checkNotNull(registry.find(device.id))
        assertEquals(started, running.bootAt)
        assertEquals(started, running.sessionStartedAt)
        assertEquals(0L, running.sessionEndedAt)

        val ended = started + 65_000L
        assertTrue(registry.markSessionEnded(device.id, ended))
        // 重复收尾不覆盖第一次结束时间
        registry.markSessionEnded(device.id, ended + 1_000L)
        val finished = checkNotNull(registry.find(device.id))
        assertEquals(ended, finished.sessionEndedAt)
        assertEquals(65_000L, finished.sessionEndedAt - finished.sessionStartedAt)

        RecordCollector.recordMeta(context, device.id, device.name, device.romId, null, 35,
            io.a10vm.records.RecordKind.LAUNCH, io.a10vm.records.RecordStatus.SUCCESS, "fixture launch")
        runBlocking { RecordCollector.awaitOperationArchives(device.id) }
        val store = RecordStore.get(context)
        val records = store.query(RecordFilter(vmId = device.id))
        assertTrue(records.isNotEmpty())
        RecordCollector.deleteArchives(context, records)
        store.delete(records.map { it.id })
        assertTrue(store.query(RecordFilter(vmId = device.id)).isEmpty())
        val afterCleanup = checkNotNull(registry.find(device.id))
        assertEquals(device.createdAt, afterCleanup.createdAt)
        assertEquals(started, afterCleanup.bootAt)
        assertEquals(ended, afterCleanup.sessionEndedAt)
    }
}
