// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.recovery

import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/*
 * AndroidRamdisk 负责解析镜像，宿主进程只加载与 APK 所登记摘要一致的程序。
 * 原包按完整摘要索引。每次启动从原包重新验证内容，实例之间只共享只读资源。
 */
class RecoveryImages(
    private val library: File,
    private val asset: (String) -> InputStream,
) {
    companion object {
        const val FIRST = "builtin:skyward"
        const val TITLE = "Recovery 管理"
        const val START = "启动 Recovery"
        private const val LIMIT = 64 * 1024 * 1024
        private const val BINARY = "system/bin/recovery"
        private val files = setOf(BINARY, "skyward/MiSansVF.ttf", "skyward/KirkMono-Regular.ttf",
            "skyward/KirkMono-OFL.txt", "skyward/LICENSE", "skyward/entry")
        private val digestPattern = Regex("[a-f0-9]{64}")
        fun accepts(token: String) = token == FIRST || token.matches(digestPattern)
        fun title(token: String) = if (token == FIRST) "Skyward" else "Skyward · " + token.take(12)
        private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
        private val lock = Any()
    }

    data class Image(val token: String, val size: Long, val builtin: Boolean)
    data class Prepared(val digest: String, val executable: File, val assets: File, val entry: String)

    private val archives = File(library, "archives")
    private val trust by lazy {
        asset("recovery/skyward.sha256").bufferedReader().use { it.readLines() }.also { hashes ->
            require(hashes.size == 2 && hashes.all { it.matches(digestPattern) }) { "内置 Recovery 清单损坏" }
        }
    }

    fun list(): List<Image> = buildList {
        add(Image(FIRST, 0, true))
        if (archives.exists()) {
            val all = checkNotNull(archives.listFiles()) { "无法读取 Recovery 目录" }
            all.sortedBy { it.name }.forEach { file ->
                if (file.extension == "img" && file.nameWithoutExtension.matches(digestPattern) && file.isFile) {
                    add(Image(file.nameWithoutExtension, file.length(), false))
                }
            }
        }
    }

    fun importImage(input: InputStream): String = synchronized(lock) {
        archives.mkdirs()
        val temp = File.createTempFile("import-", ".part", archives)
        try {
            val digest = copyImage(input, temp)
            unpack(temp, null)
            if (digest == trust[0]) return@synchronized FIRST
            publish(temp, File(archives, digest + ".img"))
            digest
        } finally {
            temp.delete()
        }
    }

    fun prepare(token: String): Prepared = synchronized(lock) {
        require(accepts(token)) { "Recovery 标识无效" }
        library.mkdirs()
        val image = File.createTempFile("start-", ".part", library)
        val scratch = Files.createTempDirectory(library.toPath(), "extract-").toFile()
        try {
            val expected = if (token == FIRST) trust[0] else token
            val input = if (token == FIRST) asset("recovery/skyward.img") else {
                val file = File(archives, token + ".img")
                require(file.isFile && !Files.isSymbolicLink(file.toPath())) { "所选 Recovery 已丢失，请重新导入或更换选择" }
                file.inputStream()
            }
            val actual = input.use { copyImage(it, image) }
            require(actual == expected) { "Recovery 镜像校验失败，请重新导入或更换选择" }
            val entry = unpack(image, scratch)
            val program = File(library, "lib" + trust[1] + ".so")
            val assets = File(library, actual).apply { mkdirs() }
            check(assets.isDirectory && !Files.isSymbolicLink(assets.toPath())) { "Recovery 资源目录异常" }
            for (file in checkNotNull(scratch.listFiles())) {
                val target = if (file.name == "recovery") program else File(assets, file.name)
                check(file.setReadOnly())
                publish(file, target)
            }
            Prepared(actual, program, assets, entry)
        } finally {
            image.delete()
            scratch.listFiles()?.forEach { it.delete() }
            scratch.delete()
        }
    }

    private fun publish(from: File, to: File) {
        if (Files.isSymbolicLink(to.toPath())) Files.delete(to.toPath())
        if (to.isFile && from.length() == to.length() && checksum(from) == checksum(to)) return
        if (File.separatorChar == '\\' && to.exists()) check(to.setWritable(true))
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun checksum(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                hash.update(buf, 0, n)
            }
        }
        return hash.digest().hex()
    }

    private fun copyImage(input: InputStream, temp: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        temp.outputStream().use { out ->
            var size = 0L
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                size += count
                require(size <= AndroidRamdisk.MAX_IMAGE) { "Recovery 镜像超过 256 MiB" }
                out.write(buffer, 0, count)
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().hex()
    }

    private fun unpack(file: File, destination: File?): String {
        val resources = mutableSetOf<String>()
        var entry = ""
        var total = 0L
        val program = AndroidRamdisk.read(file) { name, size, input ->
            val key = if (name == "sbin/recovery") BINARY else name
            if (key !in files) return@read
            total += size
            require(size > 0 && total <= LIMIT && resources.add(key)) { "Recovery 资源无效或过大" }
            if (key == "skyward/entry") {
                require(size in 4..5)
                entry = ByteArray(size).also { DataInputStream(input).readFully(it) }.toString(Charsets.US_ASCII)
                require(entry == "home" || entry == "files")
                destination?.let { File(it, "entry").writeText(entry) }
            } else if (destination != null) {
                File(destination, key.substringAfterLast('/')).outputStream().use { out ->
                    check(input.copyTo(out) == size.toLong()) { "Recovery 资源不完整" }
                }
            }
        }
        require(program.digest == trust[1]) {
            "已识别 boot v${program.version} /${program.path}（${program.abi}），当前没有可隔离运行该程序的执行器"
        }
        require(resources == files) { "Skyward 资源不完整" }
        return entry
    }
}
