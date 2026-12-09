// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 客体文件系统的夹具：两台实例的目录互不可见、文件夹展开保留结构、符号链接不参与导出。
 *
 * 这些用例都只碰夹具目录，不读维护者的设备数据。
 */
class GuestInstanceFixtureTest {
    @Rule @JvmField val temporary = TemporaryFolder()

    private fun instance(name: String): Path {
        val root = temporary.newFolder(name).toPath()
        Files.createDirectories(root.resolve("storage/emulated/0"))
        return root
    }

    private fun file(root: Path, relative: String, text: String = "x") {
        val target = root.resolve(relative)
        Files.createDirectories(target.parent)
        Files.write(target, text.toByteArray())
    }

    @Test fun listingIsScopedToItsOwnInstance() {
        val first = instance("first")
        file(first, "storage/emulated/0/only-first.txt")
        val second = instance("second")
        file(second, "storage/emulated/0/only-second.txt")

        val a = GuestDirectory(first, "/storage/emulated/0").list("")
        val b = GuestDirectory(second, "/storage/emulated/0").list("")

        assertEquals(listOf("only-first.txt"), a.map { it.name })
        assertEquals(listOf("only-second.txt"), b.map { it.name })
    }

    @Test fun walkKeepsStructureAndSkipsLinks() {
        val root = instance("walk")
        file(root, "storage/emulated/0/DCIM/2024/a.jpg")
        file(root, "storage/emulated/0/DCIM/b.jpg")
        val host = temporary.newFolder("host").toPath()
        val link = root.resolve("storage/emulated/0/DCIM/host-link")
        Assume.assumeTrue(supportsLinks(link, host))

        val walked = GuestDirectory(root, "/storage/emulated/0").walk("DCIM")
        assertEquals(
            listOf("DCIM/2024/a.jpg", "DCIM/b.jpg"),
            walked.files.map { it.key },
        )
        assertEquals(1, walked.skipped)
    }

    @Test fun createDirectoryRejectsDuplicatesAndTraversal() {
        val root = instance("create")
        val directory = GuestDirectory(root, "/storage/emulated/0")
        assertEquals("DCIM", directory.createDirectory("", "DCIM"))
        assertTrue(Files.isDirectory(root.resolve("storage/emulated/0/DCIM")))

        val duplicate = runCatching { directory.createDirectory("", "DCIM") }
        assertTrue(duplicate.isFailure)
        val traversal = runCatching { directory.createDirectory("", "../escape") }
        assertTrue(traversal.isFailure)
        assertFalse(Files.exists(root.resolve("storage/emulated/escape")))
    }

    @Test fun folderSelectionArchivesEvenWhenItHoldsOneFile() {
        val root = instance("archive")
        file(root, "storage/emulated/0/DCIM/only.jpg", "only")
        val directory = GuestDirectory(root, "/storage/emulated/0")
        val staging = temporary.newFolder("staging").toPath()
        val archive = GuestExportArchive()
        val selection = GuestExportArchive.Selection(GuestExportArchive.Kind.Folder, "DCIM")

        val artifact = archive.prepare(
            directory = staging,
            vmName = "虚拟机",
            selected = listOf(selection),
            resolve = { key ->
                directory.walk(key.key).files.map { entry ->
                    GuestExportArchive.Source(entry.key) { directory.open(entry.key) }
                }
            },
        )

        assertTrue("文件夹必须归档，即使里面只有一个文件", artifact.name.endsWith(".zip"))
        ZipFile(artifact.path.toFile()).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertTrue(names.contains("files/DCIM/only.jpg"))
        }
    }

    @Test fun sameFileSelectedTwiceIsPackedOnce() {
        val root = instance("dedupe")
        file(root, "storage/emulated/0/DCIM/a.jpg", "a")
        file(root, "storage/emulated/0/DCIM/b.jpg", "b")
        val directory = GuestDirectory(root, "/storage/emulated/0")
        val staging = temporary.newFolder("dedupe-staging").toPath()
        val archive = GuestExportArchive()
        val folder = GuestExportArchive.Selection(GuestExportArchive.Kind.Folder, "DCIM")
        val file = GuestExportArchive.Selection(GuestExportArchive.Kind.File, "DCIM/a.jpg")

        val artifact = archive.prepare(
            directory = staging,
            vmName = "虚拟机",
            selected = listOf(file, folder),
            resolve = { key ->
                if (key.kind == GuestExportArchive.Kind.Folder) {
                    directory.walk(key.key).files.map { entry ->
                        GuestExportArchive.Source(entry.key) { directory.open(entry.key) }
                    }
                } else {
                    listOf(GuestExportArchive.Source(key.key) { directory.open(key.key) })
                }
            },
        )

        ZipFile(artifact.path.toFile()).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertEquals(1, names.count { it == "files/DCIM/a.jpg" })
            assertEquals(1, names.count { it == "files/DCIM/b.jpg" })
        }
    }

    @Test fun installedCatalogReadsOnlyWellFormedRows() {
        val catalog = GuestPackageCatalog(
            query = {
                "package:/system/app/A/A.apk=com.example.a\n" +
                    "user 0 sandbox\n" +
                    "package:/data/app/B/base.apk=com.example.b"
            },
            queryPaths = { pkg -> "package:/data/app/" + pkg + "/base.apk\npackage:/data/app/" + pkg + "/split_config.arm64_v8a.apk" },
        )
        assertEquals(
            listOf(GuestPackageCatalog.Package("com.example.a", "/system/app/A/A.apk"),
                GuestPackageCatalog.Package("com.example.b", "/data/app/B/base.apk")),
            catalog.list(),
        )
        assertEquals(2, catalog.paths("com.example.b").size)
        assertTrue(runCatching { GuestPackageCatalog(query = { "package:no-path=com.example.c" }).list() }.isFailure)
    }

    private fun supportsLinks(link: Path, target: Path): Boolean = try {
        Files.createSymbolicLink(link, target)
        true
    } catch (_: IOException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }
}
