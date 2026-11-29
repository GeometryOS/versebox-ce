package me.kanadex.geometryos.audit

import me.kanadex.geometryos.audit.testing.FakeFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestLogPumpTest {
    private val fs = FakeFileSystem()
    private val directory = "/devices/vm/vm"

    private fun pump() = GuestLogPump(fs)

    @Test
    fun `captures new guest files once and keeps order`() {
        val pump = pump()
        pump.seal(directory)
        fs.putText("$directory/application-8891-1.log", "one\ntwo\n")
        pump.poll(directory, 1_000L)
        val batch = pump.poll(directory, 1_200L)
        assertTrue(batch.isEmpty)
        fs.appendText("$directory/application-8891-1.log", "three\n")
        val second = pump.poll(directory, 1_400L)
        val text = second.channels.getValue(LogChannel.APP)
        assertTrue(text.endsWith("] [application-8891-1.log] three\n"))
        assertFalse(text.contains("one"))
    }

    @Test
    fun `lines read earlier are not repeated on the next poll`() {
        val pump = pump()
        pump.seal(directory)
        fs.putText("$directory/framework-server.log", "alpha\nbeta\n")
        val first = pump.poll(directory, 1_000L)
        assertEquals(2, first.lines)
        val second = pump.poll(directory, 1_200L)
        assertTrue(second.isEmpty)
        assertEquals(1, first.channels.size)
        assertTrue(first.channels.getValue(LogChannel.SYSTEM).contains("alpha"))
    }

    @Test
    fun `files that existed before the session are not replayed until they grow`() {
        fs.putText("$directory/application-1-1.log", "previous session tail\n")
        val pump = pump()
        pump.seal(directory)
        assertTrue(pump.poll(directory, 1_000L).isEmpty)
        fs.appendText("$directory/application-1-1.log", "current session line\n")
        val batch = pump.poll(directory, 3_500L)
        val text = batch.channels.getValue(LogChannel.APP)
        assertTrue(text.contains("current session line"))
        assertFalse(text.contains("previous session tail"))
    }

    @Test
    fun `a sealed file that is truncated by a role restart is captured from the start`() {
        fs.putText("$directory/framework-server.log", "previous session had a long tail\n")
        val pump = pump()
        pump.seal(directory)
        // 角色重启会用截断写重开同一个文件，长度比封存时更短。
        fs.putText("$directory/framework-server.log", "new\n")
        val batch = pump.poll(directory, 3_500L)
        assertTrue(batch.channels.getValue(LogChannel.SYSTEM).contains("new"))
    }

    @Test
    fun `clearing a consumed source file does not replay its lines`() {
        val pump = pump()
        pump.seal(directory)
        fs.putText("$directory/application-9-1.log", "alpha\nbeta\n")
        assertEquals(2, pump.poll(directory, 1_000L).lines)
        val cursor = pump.cursors().single()
        assertEquals(cursor.size, cursor.consumed)
        // 容量裁决允许清零；清零后泵的游标回到 0，已经进过缓冲的两行不能再出现一次。
        fs.putText("$directory/application-9-1.log", "")
        assertTrue(pump.poll(directory, 1_200L).isEmpty)
        fs.appendText("$directory/application-9-1.log", "gamma\n")
        val batch = pump.poll(directory, 1_400L)
        assertTrue(batch.channels.getValue(LogChannel.APP).contains("gamma"))
        assertFalse(batch.channels.getValue(LogChannel.APP).contains("alpha"))
    }

    @Test
    fun `a half written line waits for its newline`() {
        val pump = pump()
        pump.seal(directory)
        fs.putText("$directory/framework-broker.log", "complete\nhalf")
        assertEquals(1, pump.poll(directory, 1_000L).lines)
        fs.appendText("$directory/framework-broker.log", "-line\n")
        val batch = pump.poll(directory, 1_200L)
        assertTrue(batch.channels.getValue(LogChannel.SYSTEM).contains("half-line"))
    }

    @Test
    fun `truncated files are read again from the start`() {
        val pump = pump()
        pump.seal(directory)
        fs.putText("$directory/framework-artd.log", "first generation\n")
        pump.poll(directory, 1_000L)
        // 角色重启会用截断写重开同一个文件，偏移必须回到 0。
        fs.putText("$directory/framework-artd.log", "second generation\n")
        val batch = pump.poll(directory, 1_200L)
        assertTrue(batch.channels.getValue(LogChannel.SYSTEM).contains("second generation"))
    }

    @Test
    fun `guest channel is chosen by file name and other logs are ignored`() {
        val pump = pump()
        pump.seal(directory)
        fs.putText("$directory/framework-media-scan.log", "scan\n")
        fs.putText("$directory/application-7-3.log", "app\n")
        fs.putText("$directory/startup-events.log", "boot\n")
        val batch = pump.poll(directory, 1_000L)
        assertEquals(setOf(LogChannel.SYSTEM, LogChannel.APP), batch.channels.keys)
    }

    @Test
    fun `over long line is split into whole chunks without losing bytes`() {
        val pump = pump()
        pump.seal(directory)
        val long = "z".repeat(20 * 1024)
        fs.putText("$directory/framework-server.log", long + "\n")
        val batch = pump.poll(directory, 1_000L)
        assertTrue(batch.lines >= 3)
        val stripped = batch.channels.getValue(LogChannel.SYSTEM)
            .substringAfter("[framework-server.log] ")
            .lineSequence()
            .joinToString("") { it.substringAfter("] [framework-server.log] ") }
            .trim()
        assertEquals(20 * 1024, stripped.count { it == 'z' })
    }

    @Test
    fun `buffer lines carry the read time and the source file`() {
        val pump = pump()
        pump.seal(directory)
        fs.putText("$directory/framework-client.log", "hello\n")
        val text = pump.poll(directory, 1_762_300_000_000L).channels.getValue(LogChannel.SYSTEM)
        assertTrue(text.startsWith("[2025-"))
        assertTrue(text.contains("[guest/system] [framework-client.log] hello"))
    }
}
