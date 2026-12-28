// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.bridge

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import android.os.PersistableBundle
import me.kanadex.geometryos.privacy.ClipboardSync
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ClipboardSyncTest.Board::class])
class ClipboardSyncTest {
    // 两个系统各有一个剪贴板，通知和管道都可以延迟到窗口交接后再投递。
    @Implements(ClipboardManager::class)
    class Board {
        var clip: ClipData? = null
        var time = 10L
        var reads = 0
        var writes = 0
        var denied = false
        val callbacks = mutableSetOf<ClipboardManager.OnPrimaryClipChangedListener>()
        val text get() = clip?.getItemAt(0)?.text?.toString()

        @Implementation fun getPrimaryClipDescription() = clip?.description
        @Implementation fun getPrimaryClip(): ClipData? {
            reads++
            return clip
        }
        @Implementation fun setPrimaryClip(value: ClipData) {
            if (denied) throw SecurityException()
            writes++
            copy(value)
        }
        @Implementation fun addPrimaryClipChangedListener(listener: ClipboardManager.OnPrimaryClipChangedListener) {
            callbacks.add(listener)
        }
        @Implementation fun removePrimaryClipChangedListener(listener: ClipboardManager.OnPrimaryClipChangedListener) {
            callbacks.remove(listener)
        }
        fun copy(text: String) = copy(ClipData.newPlainText("copy", text))
        fun copy(value: ClipData) {
            ReflectionHelpers.callInstanceMethod<Void>(
                value.description, "setTimestamp", ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, ++time)
            )
            clip = value
            notifyChange()
        }
        fun notifyChange() = callbacks.toList().forEach { it.onPrimaryClipChanged() }
    }

    private class Side(host: Boolean, val service: ClipboardManager = Shadow.newInstanceOf(ClipboardManager::class.java)) :
        ClipboardSync.Port {
        val board: Board = Shadow.extract(service)
        val sync = ClipboardSync(service, host, this)
        var read = true
        var write = true
        val frames = mutableListOf<String>()
        val events = mutableListOf<String>()
        override fun allowed(read: Boolean) = if (read) this.read else write
        override fun event(state: String) { events.add(state) }
        override fun send(frame: String) { frames.add(frame) }
        fun flush(target: Side) {
            while (frames.isNotEmpty()) target.sync.receive(frames.removeAt(0))
        }
    }

    private val phone = Side(true)
    private val vm = Side(false)

    private fun connect(epoch: Long = 1, read: Boolean = true, write: Boolean = true) {
        phone.sync.open(epoch, read, write)
        phone.flush(vm)
        vm.flush(phone)
    }

    @Test fun continuousBidirectionalEditsAndClassificationDoNotEcho() {
        connect()
        repeat(5) { i ->
            phone.board.copy("实体机\n🌱$i")
            phone.board.notifyChange()
            assertEquals(1, phone.frames.size)
            phone.flush(vm)
            assertEquals("实体机\n🌱$i", vm.board.text)
            vm.board.notifyChange()
            assertTrue(vm.frames.single().startsWith("ACK "))
            vm.flush(phone)
            vm.board.copy("guest $i")
            vm.board.notifyChange()
            assertEquals(1, vm.frames.size)
            vm.flush(phone)
            assertEquals("guest $i", phone.board.text)
            assertTrue(phone.frames.isEmpty())
        }
        assertEquals(5, phone.board.writes)
        assertEquals(5, vm.board.writes)
    }

    @Test fun explicitRecopyEvenWithSameTextIsNew() {
        connect()
        phone.board.copy("same")
        phone.flush(vm)
        vm.flush(phone)
        vm.board.copy("same")
        vm.flush(phone)
        assertEquals(1, phone.board.writes)
        phone.board.copy("same")
        phone.flush(vm)
        assertEquals(2, vm.board.writes)
    }

    @Test fun blurDiscardsLateCallbacksAndOnlyPullsLatestPhoneCopy() {
        connect()
        val stale = phone.board.callbacks.single()
        vm.board.copy("pending")
        phone.sync.close()
        phone.flush(vm)
        assertTrue(vm.board.callbacks.isEmpty())
        assertTrue(phone.board.callbacks.isEmpty())
        phone.board.copy("background")
        phone.board.copy("latest")
        vm.board.copy("private")
        assertEquals(0, phone.board.reads)
        connect(2)
        assertEquals("latest", vm.board.text)
        assertEquals("latest", phone.board.text)
        stale.onPrimaryClipChanged()
        assertTrue(phone.frames.isEmpty())
        assertEquals(0, phone.board.writes)
    }

    @Test fun confirmedCopyDoesNotOverwriteGuestOnRefocusButDroppedCopyRetries() {
        phone.board.copy("first")
        connect()
        phone.sync.close()
        phone.flush(vm)
        vm.board.copy("offline")
        connect(2)
        vm.board.notifyChange()
        assertEquals("offline", vm.board.text)
        assertEquals("first", phone.board.text)
        phone.board.copy("pending")
        phone.frames.clear()
        phone.sync.close()
        phone.flush(vm)
        connect(3)
        assertEquals("pending", vm.board.text)
    }

    @Test fun switchingInstanceCannotImportOtherGuestOutput() {
        connect()
        vm.board.copy("guest A")
        vm.flush(phone)
        phone.sync.close()
        phone.flush(vm)
        val next = Side(true, phone.service)
        val other = Side(false)
        next.sync.open(1, true, true)
        next.flush(other)
        assertNull(other.board.text)
        assertEquals(0, phone.board.reads)
        phone.board.copy("replaced")
        next.flush(other)
        assertEquals("replaced", other.board.text)
        assertEquals("guest A", vm.board.text)
    }

    @Test fun directionAndRevocationCheckedAtDelivery() {
        connect(read = false)
        phone.board.copy("local")
        assertTrue(phone.frames.isEmpty())
        vm.board.copy("old")
        phone.write = false
        vm.flush(phone)
        assertEquals("local", phone.board.text)
        connect(2, write = false)
        assertTrue(vm.board.callbacks.isEmpty())
        assertEquals("local", vm.board.text)
        phone.read = false
        phone.board.copy("blocked")
        assertTrue(phone.frames.isEmpty())
        phone.sync.receive("T 2 1 YQ==")
        assertEquals("blocked", phone.board.text)
    }

    @Test fun concurrentEditsConvergeAndOldFramesCannotReenter() {
        connect()
        vm.board.copy("in flight")
        phone.board.copy("winner")
        vm.flush(phone)
        val old = phone.frames.single()
        phone.flush(vm)
        assertEquals("winner", phone.board.text)
        assertEquals("winner", vm.board.text)
        vm.sync.receive(old)
        assertEquals(1, vm.board.writes)
        connect(2)
        vm.sync.receive(old)
        assertEquals("winner", vm.board.text)
    }

    @Test fun sensitiveComplexAndOversizeContentNeverLeavesSource() {
        connect()
        val sensitive = ClipData.newPlainText("copy", "private")
        sensitive.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        phone.board.copy(sensitive)
        assertEquals(0, phone.board.reads)
        phone.board.copy(ClipData.newRawUri("link", Uri.parse("content://test/item")))
        phone.board.copy(ClipData.newPlainText("many", "a").apply { addItem(ClipData.Item("b")) })
        phone.board.copy(ClipData("uri", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN),
            ClipData.Item("item", null, Uri.parse("content://test/item"))))
        phone.board.copy("界".repeat(21846))
        phone.board.copy("")
        assertTrue(phone.frames.isEmpty())
        phone.board.copy("a".repeat(65536))
        phone.flush(vm)
        assertEquals(65536, vm.board.text?.length)
    }

    @Test fun badDataAndDeniedWriteCannotKillNextTransfer() {
        connect()
        listOf("T 1 0 /w==", "T 1 0 %%", "T 1 0 ", "T x 1 YQ==", "T 1 0 " + "a".repeat(88000))
            .forEach { phone.sync.receive(it) }
        assertNull(phone.board.text)
        vm.board.denied = true
        phone.board.copy("retry")
        phone.flush(vm)
        assertTrue(vm.events.contains("write_failed"))
        vm.board.denied = false
        connect(2)
        assertEquals("retry", vm.board.text)
        assertTrue(vm.frames.isEmpty())
    }
}
