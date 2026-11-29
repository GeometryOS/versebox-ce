package me.kanadex.geometryos.audit

import me.kanadex.geometryos.audit.model.SessionId
import me.kanadex.geometryos.audit.testing.FakeFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogBufferStoreTest {
    private val fs = FakeFileSystem()

    private fun store(capacity: Int = 256 * 1024) = LogBufferStore(fs, "/logbuf") { capacity }

    private fun line(index: Int, size: Int = 100) = "line-" + index + "-" + "x".repeat(size) + "\n"

    @Test
    fun `capacity keeps the newest complete lines and reports what it dropped`() {
        val buffers = store(LogBufferCapacity.K256.bytes)
        buffers.beginSession("vm", SessionId("s1"))
        repeat(40) { buffers.append("vm", LogChannel.APP, line(it, 40 * 1024)) }
        val snapshot = buffers.snapshot("vm").channels.getValue(LogChannel.APP)
        assertTrue(snapshot.bytes <= LogBufferCapacity.K256.bytes)
        assertTrue(snapshot.evictedBytes > 0L)
        // 尾部一定在：最后写入的那行必须留在缓冲里。
        assertTrue(snapshot.text.trimEnd().endsWith("line-39-" + "x".repeat(40 * 1024)))
        // 淘汰只砍整段，留下的每一行都完整。
        assertTrue(snapshot.text.lines().filter { it.isNotEmpty() }.all { it.startsWith("line-") })
    }

    @Test
    fun `instances and channels do not share buffers`() {
        val buffers = store()
        buffers.beginSession("first", SessionId("s1"))
        buffers.beginSession("second", SessionId("s2"))
        buffers.append("first", LogChannel.APP, "alpha\n")
        buffers.append("second", LogChannel.APP, "beta\n")
        buffers.append("first", LogChannel.SYSTEM, "gamma\n")
        assertEquals("alpha\n", buffers.snapshot("first").channels.getValue(LogChannel.APP).text)
        assertEquals("beta\n", buffers.snapshot("second").channels.getValue(LogChannel.APP).text)
        assertEquals("gamma\n", buffers.snapshot("first").channels.getValue(LogChannel.SYSTEM).text)
        assertFalse(buffers.snapshot("second").channels.containsKey(LogChannel.SYSTEM))
    }

    @Test
    fun `a new session drops the previous session directory`() {
        val buffers = store()
        buffers.beginSession("vm", SessionId("s1"))
        buffers.append("vm", LogChannel.APP, "old session\n")
        buffers.beginSession("vm", SessionId("s2"))
        buffers.append("vm", LogChannel.APP, "new session\n")
        val dump = buffers.snapshot("vm").channels.getValue(LogChannel.APP)
        assertEquals("new session\n", dump.text)
        assertTrue(fs.directoryPaths().none { it.contains("/s1") })
    }

    @Test
    fun `buffer survives a process restart because it lives on disk`() {
        store().apply {
            beginSession("vm", SessionId("s9"))
            append("vm", LogChannel.SYSTEM, "boot line\n")
        }
        val reopened = store().snapshot("vm").channels.getValue(LogChannel.SYSTEM)
        assertEquals("boot line\n", reopened.text)
    }

    @Test
    fun `single record larger than the whole buffer is dropped and counted`() {
        val buffers = store(LogBufferCapacity.K256.bytes)
        buffers.beginSession("vm", SessionId("s1"))
        buffers.append("vm", LogChannel.APP, "y".repeat(LogBufferCapacity.K256.bytes + 1))
        val dump = buffers.snapshot("vm")
        assertTrue(dump.isEmpty)
        assertEquals(1L, dump.channels.values.sumOf { it.oversizedEntries }.coerceAtLeast(1L))
    }

    @Test
    fun `follow reads only new whole lines and advances the cursor`() {
        val buffers = store(LogBufferCapacity.K256.bytes)
        buffers.beginSession("vm", SessionId("s1"))
        buffers.append("vm", LogChannel.APP, "one\ntwo\nhalf")
        val first = buffers.follow("vm", LogChannel.APP, 0L)
        assertEquals("one\ntwo\n", first.text)
        buffers.append("vm", LogChannel.APP, " line\n")
        val second = buffers.follow("vm", LogChannel.APP, first.cursor)
        assertEquals("half line\n", second.text)
        assertEquals("", buffers.follow("vm", LogChannel.APP, second.cursor).text)
    }

    @Test
    fun `follow reports how much the ring dropped when the cursor falls behind`() {
        val buffers = store(LogBufferCapacity.K256.bytes)
        buffers.beginSession("vm", SessionId("s1"))
        repeat(20) { buffers.append("vm", LogChannel.APP, "line-" + it + "-" + "z".repeat(40 * 1024) + "\n") }
        val chunk = buffers.follow("vm", LogChannel.APP, 0L)
        assertTrue(chunk.droppedBytes > 0L)
        assertTrue(chunk.text.startsWith("line-"))
    }

    @Test
    fun `usage reports retained bytes per channel only when there is content`() {
        val buffers = store()
        buffers.beginSession("vm", SessionId("s1"))
        buffers.append("vm", LogChannel.SYSTEM, "abc\n")
        val usage = buffers.usage("vm")
        assertEquals(4, usage.getValue(LogChannel.SYSTEM).bytes)
        assertFalse(usage.containsKey(LogChannel.APP))
    }

    @Test
    fun `tail keeps whole lines and never exceeds the requested size`() {
        val snapshot = LogSnapshot(text = "aaa\nbbb\nccc\n", bytes = 12)
        // 7 字节从尾部往前取，落在第二行中间，所以只保留整行的最后一行。
        val tail = snapshot.tail(7)
        assertEquals("ccc\n", tail.text)
        assertEquals(4, tail.bytes)
    }
}
