// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.audit

import me.kanadex.geometryos.audit.port.AuditFileSystem

/*
 * 一个通道的落盘环形缓冲。
 *
 * 段文件按写入顺序编号，写满一段就新开一段；超出容量时整段删除最旧的一段，
 * 所以缓冲永远只保留尾部，而进程被杀之后内容仍在盘上，不需要重新启动虚拟机才能收集。
 * 淘汰字节数与单条丢弃次数写进 counters，归档清单与详情靠它说明丢过东西。
 */
internal class LogRing(
    private val fs: AuditFileSystem,
    private val directory: String,
    capacity: Int,
) {
    private var capacityBytes: Int = capacity.coerceAtLeast(MIN_CAPACITY_BYTES)
    private val countersPath = "$directory/counters"

    @Synchronized
    fun resize(capacity: Int) {
        capacityBytes = capacity.coerceAtLeast(MIN_CAPACITY_BYTES)
        trim()
    }

    /**
     * [text] 必须是完整的若干行。调用方按轮询周期成批写入，避免每行一次文件打开。
     */
    @Synchronized
    fun append(text: String) {
        if (text.isEmpty()) return
        val bytes = text.toByteArray(Charsets.UTF_8).size
        if (bytes > capacityBytes) {
            fs.appendText(countersPath, OVERSIZED + "\n")
            return
        }
        val segments = segments()
        if (segments.isEmpty()) {
            fs.writeText(segmentPath(1), text)
        } else {
            val newest = segments.last()
            if (fs.size(newest) + bytes > segmentLimit()) {
                fs.writeText(segmentPath(segmentIndex(newest) + 1), text)
            } else {
                fs.appendText(newest, text)
            }
        }
        trim()
    }

    @Synchronized
    fun snapshot(): LogSnapshot {
        val builder = StringBuilder()
        for (path in segments()) {
            builder.append(completeLines(fs.readText(path, fs.size(path).coerceAtLeast(1L))))
        }
        val (evicted, oversized) = counters()
        val text = builder.toString()
        return LogSnapshot(text, text.toByteArray(Charsets.UTF_8).size, evicted, oversized)
    }

    /** 当前字节数与已淘汰字节数，不含内容，用来给详情页列缓冲用量。 */
    @Synchronized
    fun usage(): ChannelUsage {
        val retained = segments().sumOf { fs.size(it) }.toInt()
        return ChannelUsage(retained, counters().first)
    }

    /**
     * 从绝对偏移 [cursor] 起读新内容，给详情页的实时预览用。
     *
     * 只返回整行：末尾没写完的一行留到下一次，否则界面会先画半行再补成一行。
     * 淘汰把游标推到保留区起点时，中间丢掉的字节数由 [LogChunk.droppedBytes] 如实报出。
     */
    @Synchronized
    fun readFrom(cursor: Long): LogChunk {
        val segments = segments().map { it to fs.size(it) }
        val start = counters().first
        val end = start + segments.sumOf { it.second }
        if (segments.isEmpty() || cursor >= end) return LogChunk("", end, 0L)
        val dropped = if (cursor < start) start - cursor else 0L
        var skip = cursor.coerceAtLeast(start) - start
        val builder = StringBuilder()
        for ((path, size) in segments) {
            if (skip >= size) {
                skip -= size
                continue
            }
            val bytes = fs.readText(path, size.coerceAtLeast(1L)).toByteArray(Charsets.UTF_8)
            val from = skip.toInt().coerceIn(0, bytes.size)
            builder.append(String(bytes, from, bytes.size - from, Charsets.UTF_8))
            skip = 0L
        }
        val text = builder.toString()
        val lastBreak = text.lastIndexOf('\n')
        if (lastBreak < 0) return LogChunk("", end - text.toByteArray(Charsets.UTF_8).size, dropped)
        val complete = text.substring(0, lastBreak + 1)
        val tailBytes = text.substring(lastBreak + 1).toByteArray(Charsets.UTF_8).size
        return LogChunk(complete, end - tailBytes, dropped)
    }

    @Synchronized
    fun clear() {
        runCatching { fs.deleteRecursively(directory) }
    }

    private fun trim() {
        var segments = segments()
        var total = segments.sumOf { fs.size(it) }
        // 至少留一段：最新一段就是缓冲的全部内容，删了它就等于清空。
        while (segments.size > 1 && total > capacityBytes) {
            val oldest = segments.first()
            val freed = fs.size(oldest)
            if (!fs.delete(oldest)) break
            fs.appendText(countersPath, EVICTED + " " + freed + "\n")
            segments = segments.drop(1)
            total -= freed
        }
    }

    private fun segments(): List<String> = fs.list(directory)
        .asSequence()
        .filter { !it.directory && leafName(it.path).startsWith(SEGMENT_PREFIX) }
        .map { it.path }
        .sortedBy { segmentIndex(it) }
        .toList()

    private fun segmentLimit(): Int =
        (capacityBytes / SEGMENTS).coerceAtLeast(MIN_SEGMENT_BYTES).coerceAtMost(capacityBytes)

    private fun segmentPath(index: Int): String =
        directory + "/" + SEGMENT_PREFIX + index.toString().padStart(6, '0')

    private fun segmentIndex(path: String): Int =
        leafName(path).removePrefix(SEGMENT_PREFIX).toIntOrNull() ?: 0

    /**
     * 段文件的最后一行可能因为进程被杀而只写了一半。半行既不能解析也不能计数，
     * 这里丢掉它，下一次写入会重新补齐。
     */
    private fun completeLines(text: String): String {
        if (text.isEmpty() || text.endsWith("\n")) return text
        val cut = text.lastIndexOf('\n')
        return if (cut < 0) "" else text.substring(0, cut + 1)
    }

    private fun counters(): Pair<Long, Long> {
        val text = if (fs.exists(countersPath)) fs.readText(countersPath, COUNTERS_LIMIT) else ""
        var evicted = 0L
        var oversized = 0L
        for (line in text.lineSequence()) {
            when {
                line.startsWith(EVICTED + " ") -> evicted += line.removePrefix(EVICTED + " ").trim().toLongOrNull() ?: 0L
                line == OVERSIZED -> oversized++
            }
        }
        return evicted to oversized
    }

    private companion object {
        const val SEGMENT_PREFIX = "seg-"
        const val SEGMENTS = 4
        const val MIN_SEGMENT_BYTES = 16 * 1024
        const val MIN_CAPACITY_BYTES = 64 * 1024
        const val COUNTERS_LIMIT = 64L * 1024
        const val EVICTED = "E"
        const val OVERSIZED = "O"
    }
}

/** 一次快照。淘汰与丢弃计数原样带出去，调用方不许自己猜有没有丢过。 */
data class LogSnapshot(
    val text: String,
    val bytes: Int,
    val evictedBytes: Long = 0L,
    val oversizedEntries: Long = 0L,
) {
    val isEmpty: Boolean get() = bytes == 0

    /** 只保留最后 [limit] 字节，并从整行开始，用于快照超出预算时取尾。 */
    fun tail(limit: Int): LogSnapshot {
        if (limit >= bytes) return this
        if (limit <= 0) return copy(text = "", bytes = 0)
        val raw = text.toByteArray(Charsets.UTF_8)
        var from = raw.size - limit
        while (from < raw.size && raw[from] != '\n'.code.toByte()) from++
        if (from >= raw.size - 1) return copy(text = "", bytes = 0)
        val slice = raw.copyOfRange(from + 1, raw.size)
        return copy(text = String(slice, Charsets.UTF_8), bytes = slice.size)
    }
}
/** 缓冲用量：保留区字节数与已淘汰字节数。 */
data class ChannelUsage(val bytes: Int, val evictedBytes: Long = 0L)

/** 增量读取结果。[cursor] 是下一次调用要传回来的位置。 */
data class LogChunk(val text: String, val cursor: Long, val droppedBytes: Long = 0L)
