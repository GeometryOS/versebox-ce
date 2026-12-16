package me.kanadex.geometryos.audit

import me.kanadex.geometryos.audit.json.ManifestJson
import me.kanadex.geometryos.audit.model.ArchiveOutcome
import me.kanadex.geometryos.audit.model.AuditPolicy
import me.kanadex.geometryos.audit.model.SessionId
import me.kanadex.geometryos.audit.policy.ScanRoot
import me.kanadex.geometryos.audit.testing.FakeFileSystem
import me.kanadex.geometryos.audit.testing.RecordingSink
import me.kanadex.geometryos.audit.testing.TestClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveWriterTest {
    private val fs = FakeFileSystem()
    private val sink = RecordingSink()
    private val clock = TestClock(1_762_300_000_000L)
    private val writer = ArchiveWriter(fs, clock, sink)
    private val policy = AuditPolicy()

    private fun request(recordId: Long = 73) = ArchiveRequest(
        vmId = "1793740665036",
        recordId = recordId,
        sessionId = SessionId("m4x1-abcdef12"),
        kind = "CRASH",
        status = "FAILED",
        outcome = ArchiveOutcome.PROTECTED,
        targetDir = "/records/1793740665036/$recordId",
        roots = listOf(
            ScanRoot("/dev/root", ""),
            ScanRoot("/dev/root/vm", "vm/"),
            ScanRoot("/dev/root/native-window", "native-window/"),
        ),
    )

    private fun seed() {
        fs.putText("/dev/root/startup-events.log", "[000.10s] BOOT   Android 15 startup", 10)
        fs.putText("/dev/root/session-state.log", "state=ERROR", 11)
        fs.putFile("/dev/root/vm/framework-server.log", 4L * 1024 * 1024, 12)
        fs.putFile("/dev/root/vm/application-8891-1.log", 1024, 13)
        fs.putFile("/dev/root/native-window/gpu-host.log", 4_600, 14)
    }

    @Test
    fun `writes manifest plus tail of the oversized framework log, atomically`() {
        seed()
        val result = writer.write(request(), policy)
        assertTrue(result is ArchiveResult.Success)
        val manifest = (result as ArchiveResult.Success).manifest

        assertNotNull(fs.text("/records/1793740665036/73/manifest.json"))
        assertEquals(2L * 1024 * 1024, fs.size("/records/1793740665036/73/vm/framework-server.log"))
        // 白名单之外的东西不许进归档
        assertNull(fs.text("/records/1793740665036/73/vm/application-8891-1.log"))
        // 临时目录必须已经消失
        assertFalse(fs.isDirectory("/records/1793740665036/.tmp-73"))

        val framework = manifest.files.single { it.path == "vm/framework-server.log" }
        assertEquals("tail@2MB", framework.truncated)
        assertEquals(4L * 1024 * 1024, framework.bytes)
        assertFalse(manifest.complete)

        // 清单能原样读回，且"完整性"结论一致
        val decoded = ManifestJson.decode(fs.text("/records/1793740665036/73/manifest.json")!!)
        assertNotNull(decoded)
        assertEquals(manifest, decoded)
    }

    @Test
    fun `buffer dump is written verbatim and counted in the manifest`() {
        val buffers = LogBufferStore(fs, "/logbuf") { LogBufferCapacity.K256.bytes }
        buffers.beginSession("first", SessionId("s1"))
        val line = "[2026-01-01T00:00:00.000Z] [host/operation] [record=73 seq=1] [LAUNCH/accepted] 操作已登记\n"
        repeat(4) { buffers.append("first", LogChannel.OPERATION, line) }
        val dump = buffers.snapshot("first")
        val archive = writer.write(
            request().copy(roots = emptyList(), expected = emptyList(), buffers = dump),
            policy.copy(recordBytesBudget = 1L),
        ) as ArchiveResult.Success

        assertEquals(
            dump.channels.getValue(LogChannel.OPERATION).text,
            fs.text("/records/1793740665036/73/buffers/operation.log"),
        )
        val entry = archive.manifest.files.single { it.path == "buffers/operation.log" }
        assertEquals(entry.bytes, entry.stored)
        // 缓冲预算与原文预算互不挤占：原文预算只剩 1 字节也要写全缓冲。
        assertTrue(archive.manifest.complete)
        assertEquals(0L, archive.manifest.buffers.single().evictedBytes)
    }
    @Test
    fun `expected startup log is satisfied by the same file under a scan root prefix`() {
        // 新布局把 startup-events.log 放在 vm/ 下，期望值写的是裸名，不能因此判成缺失。
        fs.putText("/dev/root/vm/startup-events.log", "[000.10s] BOOT Android 15 startup", 10)
        val result = writer.write(request(recordId = 76), policy) as ArchiveResult.Success
        assertTrue(result.manifest.missing.none { it.path == "startup-events.log" })
        assertTrue(result.manifest.files.any { it.path == "vm/startup-events.log" })
    }

    @Test
    fun `overlapping scan roots archive each source file once`() {
        seed()
        val roots = listOf(
            ScanRoot("/dev/root", ""),
            ScanRoot("/dev/root/vm", "vm/"),
            // 新布局下 runtime 目录就是 root/vm，两个根指向同一批文件。
            ScanRoot("/dev/root/vm", "runtime/"),
            ScanRoot("/dev/root/native-window", "native-window/"),
        )
        val result = writer.write(request(recordId = 77).copy(roots = roots), policy) as ArchiveResult.Success
        assertEquals(1, result.manifest.files.count { it.path.endsWith("framework-server.log") })
        assertTrue(result.manifest.files.any { it.path == "vm/framework-server.log" })
    }

    @Test
    fun `rename failure leaves no half snapshot`() {
        seed()
        fs.failRename = true
        val result = writer.write(request(recordId = 74), policy)
        assertTrue(result is ArchiveResult.Failed)
        assertFalse(fs.isDirectory("/records/1793740665036/.tmp-74"))
        assertFalse(fs.isDirectory("/records/1793740665036/74"))
    }

    @Test
    fun `missing startup log is reported instead of silently absent`() {
        fs.putFile("/dev/root/vm/framework-server.log", 10, 12)
        val result = writer.write(request(recordId = 75), policy) as ArchiveResult.Success
        assertEquals("not_created", result.manifest.missing.single { it.path == "startup-events.log" }.reason)
        assertFalse(result.manifest.complete)
    }

    @Test
    fun `recovery snapshot excludes stale guest logs and remains complete`() {
        seed()
        fs.putText("/dev/root/key/operation.log", "recovery key log", 15)
        val result = writer.write(
            request(recordId = 78).copy(
                kind = "RECOVERY",
                roots = request().roots + ScanRoot("/dev/root/key", "key/"),
                expected = listOf("startup-events.log"),
                includeGuestLogs = false,
            ),
            policy,
        ) as ArchiveResult.Success
        val paths = result.manifest.files.map { it.path }.toSet()
        assertTrue(paths.contains("startup-events.log"))
        assertTrue(paths.contains("session-state.log"))
        assertTrue(paths.contains("key/operation.log"))
        assertTrue(paths.none { it.contains("framework-") || it.endsWith("a9exec.log") || it.endsWith("gpu-host.log") })
        assertTrue(result.manifest.complete)
    }
}
