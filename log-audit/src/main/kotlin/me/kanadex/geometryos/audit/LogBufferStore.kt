// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.audit

import me.kanadex.geometryos.audit.model.SessionId
import me.kanadex.geometryos.audit.port.AuditFileSystem
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** 一次缓冲快照：容量加各通道内容。归档与手动收集只认它。 */
data class BufferDump(
    val capacityBytes: Int,
    val channels: Map<LogChannel, LogSnapshot> = emptyMap(),
    /** 读不出来的通道。归档要把它们写成 missing，不能当成"这个通道本来就空"。 */
    val failed: List<LogChannel> = emptyList(),
) {
    val bytes: Int get() = channels.values.sumOf { it.bytes }

    val isEmpty: Boolean get() = channels.values.all { it.isEmpty }

    fun lineCount(): Int = channels.values.sumOf { snapshot -> snapshot.text.count { it == '\n' } }

    fun describe(): String = channels.entries
        .sortedBy { it.key.ordinal }
        .joinToString("，") { (channel, snapshot) -> channel.directory + " " + snapshot.bytes + " 字节" }
}

/*
 * 每台虚拟机、每个通道各一个环形缓冲，按会话分目录。
 *
 * 缓冲落盘，所以进程被杀之后仍能收集；目录按会话分开，所以下一次启动不会把
 * 上一次的日志混进同一条记录。同一台虚拟机的上一轮目录在下一轮开始时删掉，
 * 磁盘占用因此被限制在"一台虚拟机 × 通道数 × 容量"。
 */
class LogBufferStore(
    private val fs: AuditFileSystem,
    private val baseDir: String,
    private val capacityProvider: () -> Int,
) {
    private val rings = HashMap<String, MutableMap<LogChannel, LogRing>>()
    private val sessions = HashMap<String, SessionId>()

    @Synchronized
    fun beginSession(vmId: String, session: SessionId) {
        val previous = sessions.put(vmId, session)
        if (previous != null && previous != session) rings.remove(key(vmId, previous))
        pruneSessions(vmId, session)
    }

    /**
     * 当前会话。进程重启后内存里没有记录，这里按盘上最新的会话目录恢复，
     * 否则崩溃前的那段缓冲会被当成 legacy 永远读不出来。
     */
    @Synchronized
    fun sessionOf(vmId: String): SessionId {
        sessions[vmId]?.let { return it }
        val restored = newestSession(vmId) ?: return SessionId.Legacy
        sessions[vmId] = restored
        return restored
    }

    private val liveChanges = MutableSharedFlow<BufferChange>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** 哪个实例的哪个通道刚写入。详情页据此刷新实时预览，不轮询。 */
    val changes = liveChanges.asSharedFlow()

    /** 写一段完整行。缓冲失败只影响诊断，不允许把调用方的业务操作带崩。 */
    @Synchronized
    fun append(vmId: String, channel: LogChannel, text: String) {
        if (text.isEmpty()) return
        runCatching { ring(vmId, channel).append(text) }
        liveChanges.tryEmit(BufferChange(vmId, channel))
    }

    /** 各通道当前占用，只读段文件大小，不解析内容。 */
    @Synchronized
    fun usage(vmId: String): Map<LogChannel, ChannelUsage> = LogChannel.entries.mapNotNull { channel ->
        val usage = runCatching { ring(vmId, channel).usage() }.getOrNull() ?: return@mapNotNull null
        if (usage.bytes == 0) null else channel to usage
    }.toMap()

    /** 详情页实时预览：从 [cursor] 起读新内容。 */
    @Synchronized
    fun follow(vmId: String, channel: LogChannel, cursor: Long): LogChunk =
        runCatching { ring(vmId, channel).readFrom(cursor) }
            .getOrElse { LogChunk("", cursor, 0L) }

    @Synchronized
    fun snapshot(vmId: String): BufferDump {
        val channels = LinkedHashMap<LogChannel, LogSnapshot>()
        val failed = ArrayList<LogChannel>()
        for (channel in LogChannel.entries) {
            val snapshot = runCatching { ring(vmId, channel).snapshot() }.getOrElse {
                failed += channel
                null
            } ?: continue
            if (!snapshot.isEmpty) channels[channel] = snapshot
        }
        return BufferDump(capacityProvider().coerceAtLeast(1), channels, failed)
    }

    @Synchronized
    fun setCapacity(bytes: Int) {
        val capacity = bytes.coerceAtLeast(1)
        rings.values.forEach { channels -> channels.values.forEach { it.resize(capacity) } }
    }

    @Synchronized
    fun remove(vmId: String) {
        rings.keys.removeAll { it.startsWith(vmId + "@") }
        sessions.remove(vmId)
        runCatching { fs.deleteRecursively(baseDir + "/" + vmId) }
    }

    /** 虚拟机已经不存在时，它的缓冲目录不会再有调用方，维护时一并清掉。 */
    @Synchronized
    fun prune(known: Set<String>) {
        for (entry in fs.list(baseDir)) {
            if (!entry.directory) continue
            val vmId = leafName(entry.path)
            if (vmId in known) continue
            rings.keys.removeAll { it.startsWith(vmId + "@") }
            sessions.remove(vmId)
            runCatching { fs.deleteRecursively(entry.path) }
        }
    }

    private fun ring(vmId: String, channel: LogChannel): LogRing {
        val session = sessionOf(vmId)
        return rings.getOrPut(key(vmId, session)) { HashMap() }.getOrPut(channel) {
            LogRing(fs, channelDir(vmId, session, channel), capacityProvider())
        }
    }

    private fun key(vmId: String, session: SessionId): String = vmId + "@" + session.value

    private fun channelDir(vmId: String, session: SessionId, channel: LogChannel): String =
        baseDir + "/" + vmId + "/" + session.value + "/" + channel.directory

    private fun newestSession(vmId: String): SessionId? = fs.list(baseDir + "/" + vmId)
        .asSequence()
        .filter { it.directory }
        .maxByOrNull { it.modifiedAt }
        ?.let { SessionId.of(leafName(it.path)) }

    private fun pruneSessions(vmId: String, keep: SessionId) {
        for (entry in fs.list(baseDir + "/" + vmId)) {
            if (!entry.directory) continue
            if (leafName(entry.path) == keep.value) continue
            runCatching { fs.deleteRecursively(entry.path) }
        }
    }
}
/** 缓冲写入通知。 */
data class BufferChange(val vmId: String, val channel: LogChannel)
