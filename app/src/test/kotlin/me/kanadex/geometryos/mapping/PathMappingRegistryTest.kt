// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.mapping

import io.a10vm.runtime.VmRegistry
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 路径映射的持久化与落盘夹具：规则按实例隔离、写入读回一致、链接只落在自己的实例里。
 *
 * 夹具目录都在应用私有目录下，不读维护者的设备数据。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PathMappingRegistryTest {
    private fun rule(id: String, name: String, host: String = "/storage/emulated/0/DCIM") =
        PathMappingRule(id, name, host, "/storage/emulated/0", "DCIM")

    @Test fun rulesAreIsolatedPerInstance() {
        val context = RuntimeEnvironment.getApplication()
        val registry = VmRegistry.get(context)
        val first = registry.create("android15@1.0.0", "", "Builtin", "映射甲")
        val second = registry.create("android15@1.0.0", "", "Builtin", "映射乙")
        try {
            assertTrue(registry.createMapping(first.id, rule("r1", "规则1")))
            assertEquals(listOf("规则1"), registry.mappings(first.id).map { it.name })
            assertTrue(registry.mappings(second.id).isEmpty())

            assertTrue(registry.createMapping(second.id, rule("r2", "规则1")))
            assertEquals(listOf("r1"), registry.mappings(first.id).map { it.id })
            assertEquals(listOf("r2"), registry.mappings(second.id).map { it.id })
        } finally {
            registry.deleteMappings(first.id)
            registry.deleteMappings(second.id)
        }
    }

    @Test fun updateIsReadBackAndDeleteRemovesOnlyThatRow() {
        val context = RuntimeEnvironment.getApplication()
        val registry = VmRegistry.get(context)
        val device = registry.create("android15@1.0.0", "", "Builtin", "映射读回")
        try {
            assertTrue(registry.createMapping(device.id, rule("r1", "规则1")))
            val updated = rule("r1", "改过的名字", host = "/storage/emulated/0/Gallery")
            assertTrue(registry.updateMapping(device.id, updated))
            val stored = registry.mappings(device.id).single()
            assertEquals("改过的名字", stored.name)
            assertEquals("/storage/emulated/0/Gallery", stored.hostPath)

            assertTrue(registry.deleteMapping(device.id, "r1"))
            assertTrue(registry.mappings(device.id).isEmpty())
            assertFalse(registry.deleteMapping(device.id, "r1"))
        } finally {
            registry.deleteMappings(device.id)
        }
    }

    @Test fun createProjectsTheLinkIntoItsOwnRootfs() {
        val context = RuntimeEnvironment.getApplication()
        val registry = VmRegistry.get(context)
        val device = registry.create("android15@1.0.0", "", "Builtin", "映射落盘")
        val fixtures = Files.createTempDirectory(File("build").toPath(), "mapping-").toFile()
        val host = File(fixtures, "DCIM").apply { mkdirs() }
        val rootfs = File(context.filesDir, device.runtimeDir).resolve("rootfs")
        val guest = File(rootfs, "storage/emulated/0").apply { mkdirs() }
        Assume.assumeTrue("当前文件系统不允许创建符号链接", supportsSymlinks(context))
        try {
            val operation = PathMappingOperation(context, device)
            // Windows 的当前盘根路径也可用斜杠表示，保持 Android 的绝对路径校验。
            val path = host.absoluteFile.invariantSeparatorsPath.removePrefix(host.toPath().toAbsolutePath().root.toString().trimEnd('\\', '/'))
            assertEquals(host.canonicalFile, File(path).canonicalFile)
            val created = operation.create("", path, "/storage/emulated/0").getOrThrow()
            assertEquals("DCIM", created.linkName)
            assertTrue(Files.isSymbolicLink(File(guest, "DCIM").toPath()))

            val deleted = operation.delete(created.id)
            assertTrue(deleted.isSuccess)
            assertFalse(Files.exists(File(guest, "DCIM").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        } finally {
            registry.deleteMappings(device.id)
            host.delete()
            fixtures.delete()
        }
    }

    private fun supportsSymlinks(context: android.content.Context): Boolean = try {
        val probe = File(context.cacheDir, "link-probe").toPath()
        val target = File(context.cacheDir, "link-target").apply { mkdirs() }.toPath()
        Files.createSymbolicLink(probe, target)
        Files.delete(probe)
        true
    } catch (_: IOException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }
}
