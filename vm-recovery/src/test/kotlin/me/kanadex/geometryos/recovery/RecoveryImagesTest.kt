// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.recovery

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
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
}
