// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.transfer

import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException

/*
 * Copies host streams into the instance's guest Download directory.
 * Publication and media indexing have separate outcomes. Only the staging file belongs to cleanup.
 */
class GuestDownloadTransfer(private val guestRoot: Path) {
    data class Source(val name: String, val indexMedia: Boolean, val open: () -> InputStream)

    data class SavedFile(val name: String, val bytes: Long, val mediaIndexed: Boolean?)

    enum class Phase { COPYING, SAVED, SCANNING, SCANNED, SCAN_FAILED }

    data class Progress(
        val phase: Phase,
        val number: Int,
        val total: Int,
        val name: String,
        val bytes: Long = 0,
        val failure: Exception? = null,
    )

    fun copy(
        sources: List<Source>,
        scan: (String) -> Unit,
        checkCancelled: () -> Unit = {},
        progress: (Progress) -> Unit,
    ): List<SavedFile> {
        require(sources.isNotEmpty()) { "请先选择文件" }
        checkCancelled()
        val root = guestRoot.toRealPath()
        val directory = root.resolve(DOWNLOAD_PATH.removePrefix("/"))
        // Resolve each parent before creating the next one so a link outside the guest root cannot receive writes.
        var parent = root
        for (segment in root.relativize(directory)) {
            val child = parent.resolve(segment)
            try {
                Files.createDirectory(child)
            } catch (_: FileAlreadyExistsException) {
                // Existing guest storage paths can be aliases within the instance.
            }
            parent = child.toRealPath()
            check(parent.startsWith(root) && Files.isDirectory(parent)) { "客体下载目录超出实例范围" }
        }
        val download = parent
        return sources.mapIndexed { index, source ->
            checkCancelled()
            val name = safeName(source.name, index + 1)
            fun event(phase: Phase, target: String = name, bytes: Long = 0, failure: Exception? = null) {
                progress(Progress(phase, index + 1, sources.size, target, bytes, failure))
            }
            event(Phase.COPYING)
            val staging = Files.createTempFile(download, ".import-", ".part")
            val bytes: Long
            val target: Path
            try {
                bytes = source.open().use { input ->
                    Files.newOutputStream(staging).use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var copied = 0L
                        while (true) {
                            checkCancelled()
                            val count = input.read(buffer)
                            if (count == -1) break
                            checkCancelled()
                            output.write(buffer, 0, count)
                            copied += count
                        }
                        copied
                    }
                }
                checkCancelled()
                target = publish(staging, download, name, checkCancelled)
            } finally {
                Files.deleteIfExists(staging)
            }
            val actualName = target.fileName.toString()
            event(Phase.SAVED, actualName, bytes)
            val mediaIndexed = if (source.indexMedia) {
                checkCancelled()
                event(Phase.SCANNING, actualName)
                val failure = try {
                    scan("$DOWNLOAD_PATH/$actualName")
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (interrupted: InterruptedException) {
                    throw interrupted
                } catch (error: Exception) {
                    error
                }
                checkCancelled()
                event(if (failure == null) Phase.SCANNED else Phase.SCAN_FAILED, actualName, failure = failure)
                failure == null
            } else null
            SavedFile(actualName, bytes, mediaIndexed)
        }
    }

    private fun publish(staging: Path, directory: Path, name: String, checkCancelled: () -> Unit): Path {
        for (suffix in 0..MAX_COLLISIONS) {
            checkCancelled()
            val target = directory.resolve(if (suffix == 0) name else "$suffix-$name")
            try {
                // 客体根目录所在的挂载点不允许建硬链接，用同目录改名发布，目标已存在时换名重试。
                Files.move(staging, target)
                return target
            } catch (_: FileAlreadyExistsException) {
                continue
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(staging, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                return target
            }
        }
        error("无法为 $name 分配下载文件名")
    }

    private fun safeName(value: String, number: Int): String {
        val sanitized = value.map { character ->
            if (character in INVALID_NAME_CHARACTERS || character.isISOControl()) '_' else character
        }.joinToString("").trim().trimEnd('.')
        val name = StringBuilder()
        var size = 0
        val points = sanitized.codePoints().iterator()
        while (points.hasNext()) {
            val part = String(Character.toChars(points.nextInt()))
            size += part.toByteArray(Charsets.UTF_8).size
            if (size > MAX_NAME_BYTES) break
            name.append(part)
        }
        return name.toString().trimEnd('.', ' ').ifBlank { "import-$number" }
    }

    companion object {
        const val DOWNLOAD_PATH = "/storage/emulated/0/Download"
        private const val INVALID_NAME_CHARACTERS = "/\\:*?\"<>|"
        private const val MAX_NAME_BYTES = 180
        private const val MAX_COLLISIONS = 10_000
    }
}
