// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.recovery

import java.io.DataInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/*
 * 只读取 Android boot 容器声明的 ramdisk 区间。目录、链接和节点只参与校验，
 * 写入方按已知资源名选择输出，归档路径不会用作宿主路径。
 */
internal object AndroidRamdisk {
    const val MAX_IMAGE = 256 * 1024 * 1024
    private const val MAX_UNPACKED = 256 * 1024 * 1024
    private const val MAX_ENTRIES = 32768
    private const val PAGE = 4096
    private const val HEADER = 110
    private val programs = setOf("sbin/recovery", "system/bin/recovery")

    data class Program(val version: Int, val path: String, val abi: String, val digest: String)

    private class Slice(input: InputStream, var left: Long) : FilterInputStream(input) {
        override fun read(): Int {
            if (left == 0L) return -1
            return super.read().also { if (it >= 0) left-- }
        }
        override fun read(bytes: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (left == 0L) return -1
            return super.read(bytes, off, minOf(len.toLong(), left).toInt()).also { if (it > 0) left -= it }
        }
        override fun skip(n: Long) = super.skip(minOf(n, left)).also { left -= it }
        override fun available() = minOf(left, super.available().toLong()).toInt()
        override fun close() = Unit
    }

    fun read(file: File, consume: (String, Int, InputStream) -> Unit): Program =
        file.inputStream().use { input ->
            val header = ByteArray(44)
            DataInputStream(input).readFully(header)
            val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            require(String(header, 0, 8, Charsets.US_ASCII) == "ANDROID!") { "不是 Android boot 镜像" }
            val version = fields.getInt(40)
            require(version in 0..4) { "无法识别 boot 头版本 $version" }
            val page = if (version >= 3) PAGE else fields.getInt(36)
            require(page in 2048..65536 && page.countOneBits() == 1) { "无效的 boot 页大小" }
            if (version >= 3) {
                require(fields.getInt(20) == if (version == 3) 1580 else 1584) { "boot 头长度不符" }
            }
            val kernel = fields.getInt(8).toLong()
            val length = fields.getInt(if (version >= 3) 12 else 16).toLong()
            val offset = page + (kernel + page - 1) / page * page
            require(kernel >= 0 && length in 1L..MAX_IMAGE.toLong() &&
                offset + length <= file.length() && file.length() <= MAX_IMAGE) { "ramdisk 越界或截断" }
            input.channel.position(offset)
            val part = Slice(input, length).buffered()
            part.mark(2)
            val gzip = part.read() == 31 && part.read() == 139
            part.reset()
            val decoded = if (gzip) GZIPInputStream(part, 65536) else part
            decoded.use payload@{
                val bounded = Slice(it, MAX_UNPACKED + 1L)
                val stream = DataInputStream(bounded)
                val program = parse(version, stream, consume)
                repeat(65537) {
                    val padding = stream.read()
                    require(bounded.left > 0 && padding <= 0) { "ramdisk 尾部异常" }
                    if (padding < 0) return@payload program
                }
                error("ramdisk 填充过长")
            }
        }

    private fun parse(version: Int, stream: DataInputStream, consume: (String, Int, InputStream) -> Unit): Program {
        val seen = HashSet<String>()
        var program: Program? = null
        val buffer = ByteArray(65536)
        while (seen.size < MAX_ENTRIES) {
            val block = ByteArray(HEADER).also(stream::readFully).toString(Charsets.US_ASCII)
            require(block.startsWith("070701")) { "只支持 gzip 或未压缩的 newc ramdisk" }
            fun field(i: Int): Long {
                val value = block.substring(6 + 8 * i, 14 + 8 * i)
                require(value.all { it.digitToIntOrNull(16) != null }) { "newc 字段损坏" }
                return value.toLong(16)
            }
            val length = field(11).toInt()
            val size = field(6).toInt()
            require(length in 2..4096 && size in 0..MAX_UNPACKED) { "newc 条目过大" }
            val raw = ByteArray(length - 1).also(stream::readFully).decodeToString(throwOnInvalidSequence = true)
            require(stream.readUnsignedByte() == 0 && '\u0000' !in raw)
            repeat((-(HEADER + length)) and 3) { stream.readByte() }
            if (raw == "TRAILER!!!") {
                require(size == 0)
                return requireNotNull(program) { "缺少 /sbin/recovery 或 /system/bin/recovery" }
            }
            val name = raw.removePrefix("./")
            val type = field(1).toInt() and 0xf000
            require((name == "." && type == 0x4000 || name.split('/').none { it in setOf("", ".", "..") }) &&
                seen.add(name)) { "ramdisk 路径异常或重复" }
            val data = Slice(stream, size.toLong())
            if (name in programs && type == 0x8000) {
                require(program == null && field(4) == 1L && size >= 52) { "Recovery 程序入口冲突或不完整" }
                val prefix = ByteArray(20).also { DataInputStream(data).readFully(it) }
                val elf = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN)
                require(elf.getInt(0) == 0x464c457f && prefix[5].toInt() == 1 &&
                    elf.getShort(16).toInt() in 2..3) { "Recovery 不是小端 ELF 程序" }
                val abi = when (prefix[4].toInt() to elf.getShort(18).toInt()) {
                    2 to 183 -> "arm64-v8a"
                    1 to 40 -> "armeabi-v7a"
                    else -> error("不支持该 Recovery 的 CPU 架构")
                }
                val hash = MessageDigest.getInstance("SHA-256")
                val source = java.io.SequenceInputStream(prefix.inputStream(), data)
                val programBytes = java.security.DigestInputStream(source, hash)
                consume(name, size, programBytes)
                drain(programBytes, buffer)
                program = Program(version, name, abi, hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
            } else if (name.startsWith("skyward/") && type == 0x8000) {
                require(field(4) == 1L)
                consume(name, size, data)
            }
            drain(data, buffer)
            require(data.left == 0L) { "ramdisk 文件截断" }
            repeat((-size) and 3) { stream.readByte() }
        }
        error("ramdisk 条目过多")
    }

    private fun drain(source: InputStream, buffer: ByteArray) {
        while (source.read(buffer) >= 0) Unit
    }
}
