// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.transfer

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GuestDownloadTransferTest {
    private lateinit var root: java.nio.file.Path
    private lateinit var download: GuestDownloadTransfer

    @Before fun setUp() {
        root = Files.createTempDirectory("guest-transfer-")
        download = GuestDownloadTransfer(root)
    }

    @After fun tearDown() {
        root.toFile().deleteRecursively()
    }

    @Test fun copiesFilesAndKeepsMediaScanFailureSeparateFromPublication() {
        val phases = mutableListOf<GuestDownloadTransfer.Progress>()
        val saved = download.copy(
            listOf(source("photo.jpg", "image/jpeg", "jpeg-data"), source("notes.pdf", "application/pdf", "pdf-data")),
            scan = { throw IllegalStateException("guest scanner unavailable") },
            progress = phases::add,
        )
        val destination = root.resolve("storage/emulated/0/Download")
        assertEquals(listOf("photo.jpg", "notes.pdf"), saved.map { it.name })
        assertEquals(listOf(false, null), saved.map { it.mediaIndexed })
        assertEquals("jpeg-data", Files.readString(destination.resolve("photo.jpg")))
        assertEquals("pdf-data", Files.readString(destination.resolve("notes.pdf")))
        assertTrue(phases.any { it.phase == GuestDownloadTransfer.Phase.SCAN_FAILED && it.number == 1 })
        assertFalse(phases.any { it.phase == GuestDownloadTransfer.Phase.SCANNING && it.number == 2 })
    }

    @Test fun suffixesDuplicateNamesWithoutOverwritingExistingFiles() {
        val calls = AtomicInteger()
        val saved = download.copy(
            listOf(source("same.apk", "application/vnd.android.package-archive", "first"), source("same.apk", "application/vnd.android.package-archive", "second")),
            scan = { calls.incrementAndGet() },
            progress = {},
        )
        val destination = root.resolve("storage/emulated/0/Download")
        assertEquals(listOf("same.apk", "1-same.apk"), saved.map { it.name })
        assertEquals("first", Files.readString(destination.resolve(saved[0].name)))
        assertEquals("second", Files.readString(destination.resolve(saved[1].name)))
        assertEquals(0, calls.get())
    }

    @Test fun sanitizesAndBoundsNamesAndCreatesGuestDownloadPath() {
        val name = "../" + "界".repeat(100) + ".jpg"
        val saved = download.copy(listOf(source(name, "image/jpeg", "x")), scan = {}, progress = {})
        assertTrue(saved.single().name.none { it == '/' || it == '\\' })
        assertTrue(saved.single().name.toByteArray(Charsets.UTF_8).size <= 180)
        assertTrue(Files.isRegularFile(root.resolve("storage/emulated/0/Download").resolve(saved.single().name)))
    }

    @Test fun failedCopyPublishesNoPartialFileAndRemovesOnlyItsStagingFile() {
        val source = GuestDownloadTransfer.Source("partial.bin", false) {
            object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    throw IllegalStateException("read interrupted")
                }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            download.copy(listOf(source), scan = {}, progress = {})
        }
        val destination = root.resolve("storage/emulated/0/Download")
        assertTrue(Files.list(destination).use { entries -> entries.findAny().isEmpty })
    }

    @Test fun cancellationBeforePublicationRemovesStagingAndPreservesExistingGuestData() {
        val destination = root.resolve("storage/emulated/0/Download")
        Files.createDirectories(destination)
        Files.writeString(destination.resolve("existing.txt"), "keep")
        var checks = 0
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            download.copy(
                listOf(source("new.txt", "text/plain", "new")),
                scan = {},
                checkCancelled = { if (++checks >= 3) throw java.util.concurrent.CancellationException("cancelled") },
                progress = {},
            )
        }
        assertEquals("keep", Files.readString(destination.resolve("existing.txt")))
        assertEquals(1, Files.list(destination).use { it.count() })
    }

    private fun source(name: String, mime: String, body: String) =
        GuestDownloadTransfer.Source(name, mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/")) {
            ByteArrayInputStream(body.toByteArray())
        }
}
