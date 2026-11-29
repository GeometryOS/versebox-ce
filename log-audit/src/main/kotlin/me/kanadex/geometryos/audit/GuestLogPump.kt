// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.audit

import me.kanadex.geometryos.audit.port.AuditFileSystem
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder

/** 一次轮询读到的客体日志，按通道分好，调用方成批写进缓冲。 */
data class PumpBatch(val channels: Map<LogChannel, String>, val lines: Int) {
    val isEmpty: Boolean get() = channels.isEmpty()
}

/*
 * 把客体进程写出的日志追进缓冲区。
 *
 * 客体 liblog 只写 stderr，宿主把 stderr 重定向到 vm/framework-<role>.log 与
 * vm/application-<pid>-<seq>.log，这两类文件是客体日志唯一的真实载体。
 * 这里只读增量，从不清空也不改写源文件；会话开始前就存在的文件属于上一轮，
 * 只封存不重放，所以缓冲不会夹带上一次操作的内容。
 */
class GuestLogPump(private val fs: AuditFileSystem) {
    private class Tracked(val path: String, val channel: LogChannel, var offset: Long) {
        val pending = java.io.ByteArrayOutputStream()

        /** 已读偏移之前最后几个字节，用来发现"文件被重写"这种长度没变短的情况。 */
        var anchor: ByteArray = ByteArray(0)
    }

    /** 一个源文件的读取进度，容量裁决要看它。 */
    data class SourceCursor(val path: String, val size: Long, val consumed: Long)

    private val tracked = LinkedHashMap<String, Tracked>()
    private val sealed = HashMap<String, Long>()
    private var lastDiscover = Long.MIN_VALUE

    /** 会话开始：此刻已存在的日志属于上一轮，封存到它们的当前长度。 */
    @Synchronized
    fun seal(directory: String) {
        tracked.clear()
        sealed.clear()
        for (entry in fs.list(directory)) {
            if (entry.directory) continue
            val name = leafName(entry.path)
            if (channelOf(name) == null) continue
            sealed[name] = entry.bytes
        }
    }

    /**
     * 读一次增量。[directory] 是这台虚拟机的 vm 目录，[now] 是这一拍的墙上时间，
     * 客体行本身不带时间，缓冲行只用它做时间对齐。
     */
    @Synchronized
    fun cursors(): List<SourceCursor> = tracked.values.map {
        SourceCursor(path = it.path, size = fs.size(it.path), consumed = it.offset)
    }

    @Synchronized
    fun poll(directory: String, now: Long): PumpBatch {
        if (lastDiscover == Long.MIN_VALUE || now - lastDiscover >= DISCOVER_MILLIS) {
            lastDiscover = now
            discover(directory)
        }
        val batch = LinkedHashMap<LogChannel, StringBuilder>()
        var lines = 0
        for (item in tracked.values.toList()) lines += forward(item, now, batch)
        return PumpBatch(
            channels = batch.mapValues { it.value.toString() }.filterValues { it.isNotEmpty() },
            lines = lines,
        )
    }

    private fun discover(directory: String) {
        for (entry in fs.list(directory)) {
            if (entry.directory) continue
            val name = leafName(entry.path)
            val channel = channelOf(name) ?: continue
            if (tracked.containsKey(name)) continue
            val known = sealed[name]
            when {
                known == null -> tracked[name] = Tracked(entry.path, channel, 0L)
                // 封存过的文件被截断写重开，说明它属于本次会话，而且要从头读。
                entry.bytes < known -> {
                    sealed.remove(name)
                    tracked[name] = Tracked(entry.path, channel, 0L)
                }
                entry.bytes > known -> {
                    sealed.remove(name)
                    tracked[name] = Tracked(entry.path, channel, known)
                }
            }
        }
    }

    private fun forward(item: Tracked, now: Long, batch: MutableMap<LogChannel, StringBuilder>): Int {
        var length = fs.size(item.path)
        // 客体角色重启会用截断写重开同一个文件。只看"变短"抓不到"截断后又写回更长"的情况，
        // 所以每次都用锚点核一下已读位置之前的内容还在不在。
        if (item.offset > 0L && !anchorHolds(item)) {
            item.offset = 0L
            item.anchor = ByteArray(0)
            item.pending.reset()
            length = fs.size(item.path)
        }
        if (length < item.offset) {
            item.offset = 0L
            item.anchor = ByteArray(0)
            item.pending.reset()
        }
        if (length > item.offset) {
            val bytes = fs.readFrom(item.path, item.offset, MAX_CHUNK)
            if (bytes.isNotEmpty()) {
                item.pending.write(bytes)
                item.offset += bytes.size
            }
        }
        if (item.pending.size() == 0) return 0
        val all = item.pending.toByteArray()
        item.pending.reset()
        item.anchor = all.takeLast(ANCHOR_BYTES).toByteArray()
        val name = leafName(item.path)
        val builder = batch.getOrPut(item.channel) { StringBuilder() }
        var start = 0
        var lines = 0
        for (index in all.indices) {
            if (all[index] != '\n'.code.toByte()) continue
            lines += emit(builder, item.channel, name, all, start, index, now)
            start = index + 1
        }
        val rest = all.size - start
        if (rest > 0) {
            // 没有换行的一行既不能归档也不能算一条，留到下一拍；超长时才按上限切开。
            if (rest >= MAX_LINE_BYTES) lines += emit(builder, item.channel, name, all, start, all.size, now)
            else item.pending.write(all, start, rest)
        }
        return lines
    }

    private fun emit(
        builder: StringBuilder,
        channel: LogChannel,
        name: String,
        bytes: ByteArray,
        from: Int,
        to: Int,
        now: Long,
    ): Int {
        val stamp = STAMP.format(Instant.ofEpochMilli(now))
        var start = from
        var produced = 0
        while (start < to) {
            val end = minOf(start + MAX_LINE_BYTES, to)
            val raw = String(bytes, start, end - start, Charsets.UTF_8).trimEnd('\r')
            builder.append('[').append(stamp).append("] [").append(channel.sourceLabel)
                .append("] [").append(name).append("] ")
                .append(OperationLogText.sanitizeLine(raw)).append('\n')
            produced++
            start = end
        }
        return produced
    }

    private fun anchorHolds(item: Tracked): Boolean {
        val anchor = item.anchor
        if (anchor.isEmpty()) return true
        val from = item.offset - anchor.size
        if (from < 0L) return false
        return fs.readFrom(item.path, from, anchor.size).contentEquals(anchor)
    }

    private fun channelOf(name: String): LogChannel? = when {
        name.startsWith("framework-") && name.endsWith(".log") -> LogChannel.SYSTEM
        name.startsWith("application-") && name.endsWith(".log") -> LogChannel.APP
        else -> null
    }

    private companion object {
        const val MAX_CHUNK = 256 * 1024
        const val ANCHOR_BYTES = 64
        const val MAX_LINE_BYTES = 8 * 1024
        const val DISCOVER_MILLIS = 2_000L
        val STAMP = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
    }
}
