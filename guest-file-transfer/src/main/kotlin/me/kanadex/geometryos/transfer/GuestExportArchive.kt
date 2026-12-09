// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/* Prepares one export artifact in a caller-owned task directory. Draft identity and the
 * current set of readable sources are separate, so disappearance never edits a draft.
 */
class GuestExportArchive {
    /** 目录名前缀决定归档里的根目录；文件夹展开后的条目也放在 files 下并保留相对结构。 */
    enum class Kind(val directory: String) { Application("apps"), File("files"), Folder("files") }

    data class Selection(val kind: Kind, val key: String)

    data class Source(val entry: String, val open: () -> InputStream)

    data class Fingerprint(val selection: Selection, val entry: String, val bytes: Long, val crc: Long, val sha256: String)

    data class Manifest(val selected: List<Selection>, val files: List<Fingerprint>, val missing: List<Selection>)

    data class Artifact(val path: Path, val name: String, val bytes: Long, val sha256: String, val manifest: Manifest)

    enum class Phase { Checking, Copying, Packing, Reused, Saving }

    data class Progress(val phase: Phase, val selection: Selection?, val index: Int, val count: Int, val bytes: Long)

    class NothingToExport(val manifest: Manifest) : IOException("选中的应用和文件均已找不到")

    fun prepare(
        directory: Path,
        vmName: String,
        selected: List<Selection>,
        resolve: (Selection) -> List<Source>,
        previous: Artifact? = null,
        now: ZonedDateTime = ZonedDateTime.now(),
        checkCancelled: () -> Unit = {},
        progress: (Progress) -> Unit = {},
    ): Artifact {
        val keys = selected.distinct().sortedWith(compareBy({ it.kind }, { it.key }))
        require(keys.isNotEmpty()) { "请先选择要导出的内容" }
        val missing = mutableListOf<Selection>()
        val sources = mutableListOf<Pair<Selection, Source>>()
        for (key in keys) {
            checkCancelled()
            val resolved = try { resolve(key) } catch (_: NoSuchFileException) { emptyList() }
            if (resolved.isEmpty()) missing += key
            else sources += resolved.map { key to it }
        }

        val verified = mutableListOf<Pair<Fingerprint, Source>>()
        val occupied = mutableSetOf<String>()
        val assignedDirs = mutableMapOf<String, String>()
        var index = 0
        for ((key, group) in sources.groupBy { it.first }) {
            val members = mutableListOf<Pair<Fingerprint, Source>>()
            var vanished = false
            val reserved = mutableListOf<String>()
            for ((_, source) in group) {
                index++
                // 同一个客体路径可能既被单独选中、又落在选中的文件夹里：只打包一次，不判失败。
                val entry = uniqueEntry(key.kind, source.entry, occupied, assignedDirs, key.key) ?: continue
                reserved += entry
                val digest = try {
                    source.open().use { input ->
                        measure(input, null, checkCancelled) { bytes ->
                            progress(Progress(Phase.Checking, key, index, sources.size, bytes))
                        }
                    }
                } catch (_: NoSuchFileException) {
                    vanished = true
                    continue
                }
                members += Fingerprint(key, entry, digest.bytes, digest.crc, digest.sha256) to source
            }
            if (vanished) {
                missing += key
                occupied.removeAll(reserved.toSet())
            } else verified += members
        }
        val manifest = Manifest(keys, verified.map { it.first }, missing.sortedWith(compareBy({ it.kind }, { it.key })))
        if (verified.isEmpty()) throw NothingToExport(manifest)

        if (previous != null && previous.manifest == manifest && valid(previous, checkCancelled)) {
            progress(Progress(Phase.Reused, null, verified.size, verified.size, previous.bytes))
            return previous
        }

        // 只有一个"普通文件"才按原名直接输出；选中的是文件夹时，哪怕里面只有一个文件也要归档。
        val single = verified.singleOrNull()?.first?.takeIf { it.selection.kind == Kind.File }
        val name = single?.entry?.substringAfterLast('/') ?: "${safeName(vmName, "虚拟机")}_output_${timestamp.format(now)}.zip"
        val artifact = directory.resolve("output")
        val temporary = Files.createTempFile(directory, "export-", ".part")
        try {
            Files.newOutputStream(temporary).buffered().use { output ->
                if (single != null) {
                    copyChecked(verified.single(), output, Phase.Copying, 1, 1, checkCancelled, progress)
                } else {
                    ZipOutputStream(output).use { zip ->
                        // 文件与文件夹都落在 files/ 下：目录头按目录名去重，避免重复条目。
                        for (directory in Kind.entries.map { it.directory }.distinct()) {
                            zip.putNextEntry(stored(directory + "/", 0, 0, now))
                            zip.closeEntry()
                        }
                        verified.forEachIndexed { item, input ->
                            val fingerprint = input.first
                            zip.putNextEntry(stored(fingerprint.entry, fingerprint.bytes, fingerprint.crc, now))
                            copyChecked(input, zip, Phase.Packing, item + 1, verified.size, checkCancelled, progress)
                            zip.closeEntry()
                        }
                    }
                }
            }
            val digest = Files.newInputStream(temporary).use { measure(it, null, checkCancelled) {} }
            checkCancelled()
            Files.move(temporary, artifact)
            return Artifact(artifact, name, digest.bytes, digest.sha256, manifest)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    fun save(
        artifact: Artifact,
        output: OutputStream,
        checkCancelled: () -> Unit = {},
        progress: (Progress) -> Unit = {},
    ) {
        val copied = Files.newInputStream(artifact.path).use { input ->
            measure(input, output, checkCancelled) { progress(Progress(Phase.Saving, null, 1, 1, it)) }
        }
        if (copied.bytes != artifact.bytes || copied.sha256 != artifact.sha256) throw IOException("待保存文件校验失败")
        checkCancelled()
    }

    private fun valid(artifact: Artifact, checkCancelled: () -> Unit): Boolean = try {
        Files.newInputStream(artifact.path).use { input ->
            val current = measure(input, null, checkCancelled) {}
            current.bytes == artifact.bytes && current.sha256 == artifact.sha256
        }
    } catch (_: NoSuchFileException) {
        false
    }

    private fun copyChecked(
        input: Pair<Fingerprint, Source>, output: OutputStream, phase: Phase, index: Int, count: Int,
        checkCancelled: () -> Unit, progress: (Progress) -> Unit,
    ) {
        val (expected, source) = input
        val copied = source.open().use {
            measure(it, output, checkCancelled) { bytes ->
                progress(Progress(phase, expected.selection, index, count, bytes))
            }
        }
        if (copied.bytes != expected.bytes || copied.sha256 != expected.sha256) {
            throw IOException("导出时内容发生变化：${expected.entry}")
        }
    }

    private data class Digest(val bytes: Long, val crc: Long, val sha256: String)

    private fun measure(input: InputStream, output: OutputStream?, checkCancelled: () -> Unit, progress: (Long) -> Unit): Digest {
        val digest = MessageDigest.getInstance("SHA-256")
        val crc = CRC32()
        val buffer = ByteArray(128 * 1024)
        var bytes = 0L
        var lastReported = 0L
        progress(0)
        while (true) {
            checkCancelled()
            val count = input.read(buffer)
            if (count < 0) break
            output?.write(buffer, 0, count)
            digest.update(buffer, 0, count)
            crc.update(buffer, 0, count)
            bytes += count
            if (bytes - lastReported >= 1024 * 1024) {
                lastReported = bytes
                progress(bytes)
            }
        }
        if (bytes != lastReported) progress(bytes)
        return Digest(bytes, crc.value, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
    }

    private fun stored(name: String, size: Long, checksum: Long, now: ZonedDateTime) = ZipEntry(name).apply {
        method = ZipEntry.STORED
        this.size = size
        compressedSize = size
        crc = checksum
        time = now.toInstant().toEpochMilli()
    }

    private fun uniqueEntry(
        kind: Kind, entry: String, occupied: MutableSet<String>,
        dirs: MutableMap<String, String>, group: String,
    ): String? {
        val parts = entry.split('/')
        require(parts.all { it.isNotEmpty() && it != "." && it != ".." && '\\' !in it && '\u0000' !in it })
        require(kind != Kind.Application || parts.size <= 2)
        if (kind == Kind.Application && parts.size == 2) {
            val directory = dirs.getOrPut(group) { uniqueDirectory(parts[0], occupied) }
            val packed = kind.directory + "/" + directory + "/" + parts[1]
            check(occupied.add(packed)) { "同一个客体路径被重复解析：$entry" }
            return packed
        }
        val original = kind.directory + "/" + entry
        if (occupied.add(original)) return original
        if (kind != Kind.Application) return null
        val stem = original.removeSuffix(".APK")
        for (suffix in 2..10_000) {
            val candidate = "$stem ($suffix).APK"
            if (occupied.add(candidate)) return candidate
        }
        error("无法分配应用导出名称：$entry")
    }

    private fun uniqueDirectory(stem: String, occupied: Set<String>): String {
        val prefix = Kind.Application.directory + "/"
        for (suffix in 1..10_000) {
            val name = if (suffix == 1) stem else "$stem ($suffix)"
            if (occupied.none { it.startsWith(prefix + name + "/") }) return name
        }
        error("无法分配应用导出目录：$stem")
    }

    companion object {
        private val timestamp = DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss", Locale.ROOT)

        fun applicationName(label: String, version: String): String = "${safeName(label, "应用")}_${safeName(version, "未知版本")}.APK"

        private fun safeName(value: String, fallback: String): String = value.map {
            if (it in "/\\:*?\"<>|" || it.isISOControl()) '_' else it
        }.joinToString("").trim().trimEnd('.').ifBlank { fallback }
    }
}
