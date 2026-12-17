// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.recovery

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.security.MessageDigest
import java.util.concurrent.Executors

/*
 * 对生产任务生成的两份 ramdisk 走完整导入和启动校验。
 * 损坏、并发与自愈只作用于每个测试自己的目录。
 */
class RecoveryImagesTest {
    @get:Rule val folder = TemporaryFolder()
    private val image = File("build/assets/recovery/skyward.img")
    private val other = File("build/files.img")
    private val library by lazy { folder.newFolder("recovery") }
    private val images by lazy { RecoveryImages(library) { File("build/assets", it).inputStream() } }
    private fun digest(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    @Test fun bothImagesCarryAnArm64EngineAndDistinctEntries() {
        assertEquals(RecoveryImages.FIRST, image.inputStream().use(images::importImage))
        val token = other.inputStream().use(images::importImage)
        assertEquals(digest(other), token)
        assertEquals(token, other.inputStream().use(images::importImage))
        assertEquals(listOf(RecoveryImages.FIRST, token), images.list().map { it.token })
        val builtin = images.prepare(RecoveryImages.FIRST)
        val imported = images.prepare(token)
        assertEquals("home", builtin.entry)
        assertEquals("files", imported.entry)
        assertNotEquals(builtin.assets, imported.assets)
        assertEquals(digest(image), builtin.digest)
        assertEquals(builtin.executable, imported.executable)
        val elf = imported.executable.readBytes()
        assertArrayEquals(byteArrayOf(127, 69, 76, 70, 2, 1), elf.copyOf(6))
        assertEquals(183, elf[18].toInt() and 255)
        assertTrue(elf.toString(Charsets.ISO_8859_1).contains("Java_me_kanadex_geometryos_recovery_Skyward_step"))
    }

    @Test fun missingDerivedFilesAreRestoredForBothSources() {
        val imported = other.inputStream().use(images::importImage)
        for (token in listOf(RecoveryImages.FIRST, imported)) {
            val first = images.prepare(token)
            val font = File(first.assets, "MiSansVF.ttf")
            val hash = digest(font)
            assertTrue(font.setWritable(true))
            font.writeText("broken")
            assertTrue(first.executable.setWritable(true))
            assertTrue(first.executable.delete())
            val repaired = images.prepare(token)
            assertEquals(hash, digest(font))
            assertTrue(repaired.executable.isFile)
        }
        File(library, "archives/" + imported + ".img").writeText("broken")
        assertThrows(IllegalArgumentException::class.java) { images.prepare(imported) }
        assertEquals(imported, other.inputStream().use(images::importImage))
        assertEquals("files", images.prepare(imported).entry)
    }

    @Test fun badHeaderTruncationUnknownEngineAndInvalidIdentitiesFailClosed() {
        assertThrows(IOException::class.java) { images.importImage(byteArrayOf(0).inputStream()) }
        val bad = image.readBytes().apply { this[8] = 1 }
        assertThrows(IllegalArgumentException::class.java) { images.importImage(bad.inputStream()) }
        val untrusted = RecoveryImages(library) { ("0".repeat(64) + "\n" + "f".repeat(64)).byteInputStream() }
        assertThrows(IllegalArgumentException::class.java) { image.inputStream().use(untrusted::importImage) }
        for (key in listOf("../devices", "", "a".repeat(63), "A".repeat(64), "0".repeat(64))) {
            assertThrows(IllegalArgumentException::class.java) { images.prepare(key) }
        }
        assertEquals(1, images.list().size)
        assertTrue(File(library, "archives").listFiles().orEmpty().isEmpty())
    }

    @Test fun twoSessionsDoNotShareWritableStaging() {
        val token = other.inputStream().use(images::importImage)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results = listOf(token, RecoveryImages.FIRST).map { key ->
                pool.submit<RecoveryImages.Prepared> { images.prepare(key) }
            }.map { it.get() }
            assertEquals(listOf("files", "home"), results.map { it.entry })
            assertTrue(results.all { it.executable.isFile && it.assets.isDirectory })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun bootHeadersRespectKernelPaddingAndRamdiskBounds() {
        val source = other.readBytes()
        val size = ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN).getInt(12)
        val compressed = source.copyOfRange(4096, 4096 + size)
        val raw = GZIPInputStream(compressed.inputStream()).use { it.readBytes() }
        val expected = images.prepare(RecoveryImages.FIRST).executable
        for (version in 0..4) {
            val page = if (version < 3) 2048 else 4096
            val payload = if (version % 2 == 0) raw else compressed
            val header = ByteBuffer.allocate(page * 3).order(ByteOrder.LITTLE_ENDIAN)
            header.put("ANDROID!".toByteArray())
            header.putInt(8, page + 1)
            header.putInt(40, version)
            if (version >= 3) {
                header.putInt(12, payload.size)
                header.putInt(20, if (version == 3) 1580 else 1584)
            } else {
                header.putInt(16, payload.size)
                header.putInt(36, page)
            }
            val file = folder.newFile("boot-$version.img")
            file.outputStream().use { it.write(header.array()); it.write(payload) }
            val program = AndroidRamdisk.read(file) { _, _, _ -> }
            assertEquals(version, program.version)
            assertEquals(digest(expected), program.digest)
            if (version == 0) {
                val token = file.inputStream().use(images::importImage)
                assertEquals("files", images.prepare(token).entry)
            }
            java.io.RandomAccessFile(file, "rw").use { it.setLength(file.length() - 1) }
            assertThrows(IllegalArgumentException::class.java) { AndroidRamdisk.read(file) { _, _, _ -> } }
        }
    }

    @Test fun sbinElfIsIdentifiedWithoutGrantingItHostExecution() {
        fun record(name: String, bytes: ByteArray): ByteArray {
            val fields = listOf(1, 0x81ed, 0, 0, 1, 0, bytes.size, 0, 0, 0, 0, name.length + 1, 0)
            val head = ("070701" + fields.joinToString("") { "%08x".format(it) } + name + "\u0000").toByteArray()
            return head + ByteArray(-head.size and 3) + bytes + ByteArray(-bytes.size and 3)
        }
        val elf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x464c457f)
            put(2)
            put(1)
            putShort(16, 3)
            putShort(18, 183)
        }.array()
        fun write(name: String): File {
            val payload = record(name, elf) + record("TRAILER!!!", byteArrayOf())
            val head = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN)
            head.put("ANDROID!".toByteArray())
            head.putInt(16, payload.size)
            head.putInt(36, 2048)
            return folder.newFile().apply { writeBytes(head.array() + payload) }
        }
        val file = write("sbin/recovery")
        val entry = AndroidRamdisk.read(file) { _, _, _ -> }
        assertEquals("sbin/recovery", entry.path)
        assertEquals("arm64-v8a", entry.abi)
        assertThrows(IllegalArgumentException::class.java) { file.inputStream().use(images::importImage) }
        assertThrows(IllegalArgumentException::class.java) {
            AndroidRamdisk.read(write("../sbin/recovery")) { _, _, _ -> }
        }
        assertEquals(1, images.list().size)
    }
}
