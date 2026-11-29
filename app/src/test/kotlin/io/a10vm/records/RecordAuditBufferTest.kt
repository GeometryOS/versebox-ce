// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.records

import android.content.Context
import io.a10vm.runtime.VmDevice
import java.io.File
import kotlinx.coroutines.runBlocking
import me.kanadex.geometryos.audit.LogChannel
import me.kanadex.geometryos.audit.android.AuditBootstrap
import me.kanadex.geometryos.audit.model.SessionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordAuditBufferTest {
    private fun context(): Context = RuntimeEnvironment.getApplication()

    private fun device(id: String) = VmDevice(
        id = id,
        name = "vm-" + id,
        romId = "android15",
        root = "devices/" + id,
        runtimeDir = "devices/" + id + "/vm",
        windowDir = "devices/" + id + "/native-window",
    )

    private fun archives(context: Context, record: VmRecord): File =
        File(context.filesDir, requireNotNull(record.logDir))

    @Test
    fun `manual collect archives the buffers of that instance only`() = runBlocking {
        val context = context()
        val buffers = AuditBootstrap.logBuffers(context)
        buffers.beginSession("vm-a", SessionId("s-a"))
        val guestLine = "[2026-01-01T00:00:00.000Z] [guest/system] [framework-server.log] boot ok\n"
        buffers.append("vm-a", LogChannel.SYSTEM, guestLine)
        buffers.beginSession("vm-b", SessionId("s-b"))
        buffers.append("vm-b", LogChannel.APP, "[2026-01-01T00:00:00.000Z] [guest/app] [application-1-1.log] other\n")

        val record = RecordCollector.collectRecent(context, device("vm-a"), null)

        assertEquals(RecordStatus.SUCCESS, record.status)
        val dir = archives(context, record)
        assertEquals(guestLine, File(dir, "buffers/system.log").readText())
        assertFalse(File(dir, "buffers/app.log").exists())
        val manifest = requireNotNull(RecordArchive.manifest(context, record))
        val entry = manifest.buffers.single { it.path == "buffers/system.log" }
        assertEquals(0L, entry.evictedBytes)
        assertEquals(entry.bytes, entry.stored)
    }

    @Test
    fun `key log stops at the cap by keeping its tail and says so in the manifest`() = runBlocking {
        val context = context()
        val target = device("vm-key")
        val id = requireNotNull(RecordCollector.begin(context, target, null, RecordKind.LAUNCH))
        val message = "阶段事件".repeat(120)
        repeat(1400) { index ->
            RecordCollector.appendOperation(context, id, target, "startup", "stage-" + index, message)
        }
        RecordCollector.finish(
            context = context,
            recordId = id,
            device = target,
            kind = RecordKind.LAUNCH,
            status = RecordStatus.SUCCESS,
            detail = "启动完成",
        )
        val record = requireNotNull(RecordStore.get(context).find(id))
        val manifest = requireNotNull(RecordArchive.manifest(context, record))
        val key = manifest.files.single { it.path == "key/operation.log" }
        assertEquals("tail@256KiB", key.truncated)
        assertTrue(key.bytes <= 640L * 1024)
        assertFalse(manifest.complete)
        // 裁剪之后文件仍然从整行开始，归档里的关键日志不能从半行起头。
        val archived = File(archives(context, record), "key/operation.log").readLines()
        assertTrue(archived.first().startsWith("["))
        assertTrue(archived.last().startsWith("["))
    }
}
