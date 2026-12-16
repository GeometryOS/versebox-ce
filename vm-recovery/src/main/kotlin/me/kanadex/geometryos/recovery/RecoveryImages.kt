// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.recovery

import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/*
 * 解析 Android v3 镜像中的 newc ramdisk。镜像只能指定已由 APK 授信的运行程序。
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
        private const val PAGE = 4096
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
                require(size <= LIMIT) { "Recovery 镜像超过 64 MiB" }
                out.write(buffer, 0, count)
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().hex()
    }

    private fun unpack(file: File, destination: File?): String = file.inputStream().buffered().use { source ->
        val page = ByteArray(PAGE)
        DataInputStream(source).readFully(page)
        val header = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
        val ramdisk = header.getInt(12)
        require(String(page, 0, 8, Charsets.US_ASCII) == "ANDROID!" && header.getInt(40) == 3 &&
            header.getInt(20) == 1580 && header.getInt(8) == 0 && ramdisk in 1..LIMIT &&
            file.length() == PAGE.toLong() + (ramdisk + PAGE - 1) / PAGE * PAGE
        ) { "请选择 VerseBox 兼容的 Recovery 镜像，手机内核镜像无法直接启动" }
        val stream = DataInputStream(GZIPInputStream(source, 65536))
        val seen = mutableSetOf<String>()
        var total = 0
        var entry = ""
        val buffer = ByteArray(65536)
        while (true) {
            val block = ByteArray(110).also(stream::readFully).toString(Charsets.US_ASCII)
            require(block.startsWith("070701")) { "Recovery ramdisk 格式错误" }
            fun field(index: Int) = block.substring(6 + 8 * index, 14 + 8 * index).toInt(16)
            val size = field(6)
            val length = field(11)
            require(length in 2..128 && size in 0..LIMIT - total)
            val name = ByteArray(length - 1).also(stream::readFully).toString(Charsets.US_ASCII)
            require(stream.readUnsignedByte() == 0)
            repeat((-(110 + length)) and 3) { stream.readByte() }
            if (name == "TRAILER!!!") {
                require(size == 0 && seen == files && stream.read() == -1) { "Recovery 内容不完整" }
                break
            }
            require(name in files && seen.add(name) && field(1) and 0xf000 == 0x8000 &&
                field(4) == 1 && size > 0) { "镜像包含无效文件" }
            total += size
            val digest = MessageDigest.getInstance("SHA-256")
            val output = destination?.let { File(it, name.substringAfterLast('/')).outputStream() }
            output.use { out ->
                var remaining = size
                while (remaining > 0) {
                    val count = minOf(buffer.size, remaining)
                    stream.readFully(buffer, 0, count)
                    if (name == "skyward/entry") {
                        require(size in 4..5)
                        entry = String(buffer, 0, count, Charsets.US_ASCII)
                        require(entry == "home" || entry == "files")
                    }
                    digest.update(buffer, 0, count)
                    out?.write(buffer, 0, count)
                    remaining -= count
                }
            }
            if (name == BINARY) require(digest.digest().hex() == trust[1]) {
                "Recovery 运行程序与当前应用不兼容"
            }
            repeat((-size) and 3) { stream.readByte() }
        }
        entry
    }
}
