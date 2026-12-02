// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.zip.ZipFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GuestExportArchiveTest {
    private lateinit var root: java.nio.file.Path
    private lateinit var engine: GuestExportArchive

    @Before fun setUp() {
        root = Files.createTempDirectory("guest-export-")
        engine = GuestExportArchive()
    }

    @After fun tearDown() { root.toFile().deleteRecursively() }

    @Test fun aSingleFileKeepsItsNameAndIsStillHashedAndRevalidatedOnSave() {
        val data = "original"
        val selection = GuestExportArchive.Selection(GuestExportArchive.Kind.File, "/Download/note.txt")
        val artifact = engine.prepare(root, "Pixel VM", listOf(selection), { listOf(source("note.txt", data)) })
        assertEquals("note.txt", artifact.name)
        assertEquals(8L, artifact.bytes)
        val saved = java.io.ByteArrayOutputStream()
        engine.save(artifact, saved)
        assertEquals("original", saved.toString(Charsets.UTF_8))
        Files.writeString(artifact.path, "modified")
        assertThrows(java.io.IOException::class.java) { engine.save(artifact, java.io.ByteArrayOutputStream()) }
    }

    @Test fun mixedSelectionUsesOneZipWithSeparateAppsAndPreservedFileTree() {
        val app = GuestExportArchive.Selection(GuestExportArchive.Kind.Application, "org.example.app")
        val file = GuestExportArchive.Selection(GuestExportArchive.Kind.File, "/Pictures/2026/image.png")
        val artifact = engine.prepare(root, "Pixel VM", listOf(file, app), {
            when (it) {
                app -> listOf(source("Notes_2.4.APK", "apk"))
                else -> listOf(source("Pictures/2026/image.png", "image"))
            }
        }, now = ZonedDateTime.of(2026, 12, 2, 13, 40, 18, 0, ZoneId.of("Asia/Shanghai")))
        assertEquals("Pixel VM_output_20261202-134018.zip", artifact.name)
        ZipFile(artifact.path.toFile()).use { zip ->
            assertEquals("apk", zip.getInputStream(zip.getEntry("apps/Notes_2.4.APK")).reader().readText())
            assertEquals("image", zip.getInputStream(zip.getEntry("files/Pictures/2026/image.png")).reader().readText())
            assertTrue(zip.getEntry("apps/") != null)
            assertTrue(zip.getEntry("files/") != null)
        }
    }

    @Test fun splitApplicationExportsAsOneDirectoryWithBaseAndSplits() {
        val app = GuestExportArchive.Selection(GuestExportArchive.Kind.Application, "org.example.split")
        val artifact = engine.prepare(root, "VM", listOf(app), {
            listOf(
                source("Notes_2.4/base.apk", "base"),
                source("Notes_2.4/split_config.arm64_v8a.apk", "split"),
            )
        })
        ZipFile(artifact.path.toFile()).use { zip ->
            assertEquals("base", zip.getInputStream(zip.getEntry("apps/Notes_2.4/base.apk")).reader().readText())
            assertEquals("split", zip.getInputStream(zip.getEntry("apps/Notes_2.4/split_config.arm64_v8a.apk")).reader().readText())
        }
    }

    @Test fun duplicateApplicationLabelsGetDistinctDirectories() {
        val first = GuestExportArchive.Selection(GuestExportArchive.Kind.Application, "a")
        val second = GuestExportArchive.Selection(GuestExportArchive.Kind.Application, "b")
        val artifact = engine.prepare(root, "VM", listOf(first, second), {
            if (it == first) listOf(source("App_1/base.apk", "a"), source("App_1/split.apk", "as"))
            else listOf(source("App_1/base.apk", "b"), source("App_1/split.apk", "bs"))
        })
        ZipFile(artifact.path.toFile()).use { zip ->
            assertEquals("a", zip.getInputStream(zip.getEntry("apps/App_1/base.apk")).reader().readText())
            assertEquals("b", zip.getInputStream(zip.getEntry("apps/App_1 (2)/base.apk")).reader().readText())
        }
    }

    @Test fun disappearedSelectionStaysInManifestAndDoesNotBreakVisibleSelections() {
        val missing = GuestExportArchive.Selection(GuestExportArchive.Kind.File, "/lost.txt")
        val present = GuestExportArchive.Selection(GuestExportArchive.Kind.File, "/ok.txt")
        val artifact = engine.prepare(root, "VM", listOf(missing, present), {
            if (it == missing) emptyList() else listOf(source("ok.txt", "ok"))
        })
        assertEquals(listOf(missing), artifact.manifest.missing)
        assertTrue(artifact.manifest.selected.contains(missing))
        assertTrue(Files.isRegularFile(artifact.path))
        val next = Files.createDirectory(root.resolve("restored"))
        val restored = engine.prepare(next, "VM", artifact.manifest.selected, {
            if (it == missing) listOf(source("lost.txt", "back")) else listOf(source("ok.txt", "ok"))
        }, artifact)
        assertEquals(artifact.manifest.selected, restored.manifest.selected)
        assertTrue(restored.manifest.missing.isEmpty())
        ZipFile(restored.path.toFile()).use { zip ->
            assertEquals("back", zip.getInputStream(zip.getEntry("files/lost.txt")).reader().readText())
            assertEquals("ok", zip.getInputStream(zip.getEntry("files/ok.txt")).reader().readText())
        }
    }

    @Test fun sameSnapshotReusesArtifactButChangedContentRefreshesHashAndOutput() {
        var data = "v1"
        val selected = GuestExportArchive.Selection(GuestExportArchive.Kind.File, "/x.txt")
        val resolve: (GuestExportArchive.Selection) -> List<GuestExportArchive.Source> = { listOf(source("x.txt", data)) }
        val first = engine.prepare(root, "VM", listOf(selected), resolve)
        val events = mutableListOf<GuestExportArchive.Progress>()
        val reused = engine.prepare(root, "VM", listOf(selected), resolve, first, progress = events::add)
        assertEquals(GuestExportArchive.Phase.Reused, events.last().phase)
        assertEquals(first.sha256, reused.sha256)
        data = "v2"
        val changed = engine.prepare(Files.createDirectory(root.resolve("next")), "VM", listOf(selected), resolve, first)
        assertFalse(first.sha256 == changed.sha256)
    }

    @Test fun clearOrCancelDoesNotDeleteCallerOwnedArtifacts() {
        val selected = GuestExportArchive.Selection(GuestExportArchive.Kind.File, "/x.txt")
        val artifact = engine.prepare(root, "VM", listOf(selected), { listOf(source("x.txt", "x")) })
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            engine.prepare(root, "VM", listOf(selected), { listOf(source("x.txt", "x")) }, checkCancelled = { throw java.util.concurrent.CancellationException() })
        }
        assertTrue(Files.exists(artifact.path))
    }

    @Test fun packageListingKeepsSystemPackagesAndRejectsMalformedOutput() {
        val packages = GuestPackageCatalog({
            "package:/system/app/Settings/Settings.apk=com.android.settings\n" +
                "package:/data/app/~~abc/base.apk=org.example.app\n"
        }).list()
        assertEquals(listOf("com.android.settings", "org.example.app"), packages.map { it.name })
        assertThrows(IllegalArgumentException::class.java) { GuestPackageCatalog({ "package:relative=bad" }).list() }
    }

    @Test fun directoryCatalogUsesTheRequestedInstanceAndExposesMetadata() {
        val first = Files.createDirectories(root.resolve("one/storage/emulated/0/Download"))
        val second = Files.createDirectories(root.resolve("two/storage/emulated/0/Download"))
        Files.writeString(first.resolve("one.txt"), "first")
        Files.writeString(second.resolve("two.txt"), "second")
        val catalog = GuestDirectory(root.resolve("one"), "/storage/emulated/0")
        assertEquals(listOf("Download"), catalog.list().map { it.name })
        assertEquals(listOf("one.txt"), catalog.list("Download").map { it.name })
        assertEquals(5L, catalog.details("Download/one.txt").entry.size)
        assertEquals("first", catalog.open("Download/one.txt").bufferedReader().use { it.readText() })
        assertThrows(IllegalArgumentException::class.java) { catalog.open("../../../two/storage/emulated/0/Download/two.txt") }
    }

    @Test fun directorySnapshotReuseAndExplicitRefreshAreInstanceLocal() {
        val first = Files.createDirectories(root.resolve("first"))
        val second = Files.createDirectories(root.resolve("second"))
        val firstFile = Files.writeString(first.resolve("first.txt"), "a")
        Files.writeString(second.resolve("second.txt"), "other")
        val firstCatalog = GuestDirectory(first)
        val secondCatalog = GuestDirectory(second)
        assertEquals(1L, firstCatalog.list().single().size)
        val secondRows = secondCatalog.list()
        val stamp = Files.getLastModifiedTime(first)
        Files.writeString(firstFile, "longer")
        Files.setLastModifiedTime(first, stamp)
        assertEquals(1L, firstCatalog.list().single().size)
        assertEquals(6L, firstCatalog.details("first.txt").entry.size)
        assertEquals(6L, firstCatalog.list(refresh = true).single().size)
        firstCatalog.invalidate()
        org.junit.Assert.assertSame(secondRows, secondCatalog.list())
    }

    @Test fun directoryLinksResolveInsideTheSelectedStorageOnly() {
        org.junit.Assume.assumeTrue(java.io.File.separatorChar == '/')
        val storage = Files.createDirectories(root.resolve("storage/emulated/0"))
        Files.writeString(storage.resolve("inside"), "visible")
        Files.writeString(root.resolve("outside"), "private")
        Files.createSymbolicLink(storage.resolve("alias"), root.fileSystem.getPath("/storage/emulated/0/inside"))
        Files.createSymbolicLink(storage.resolve("outside-link"), root.fileSystem.getPath("/outside"))
        val catalog = GuestDirectory(root, "/storage/emulated/0")
        assertEquals("visible", catalog.open("alias").bufferedReader().use { it.readText() })
        assertEquals(GuestDirectory.Kind.Unavailable, catalog.list().single { it.name == "outside-link" }.kind)
        assertThrows(java.nio.file.AccessDeniedException::class.java) { catalog.open("outside-link") }
    }

    private fun source(name: String, body: String) = GuestExportArchive.Source(name) {
        ByteArrayInputStream(body.toByteArray())
    }
}
