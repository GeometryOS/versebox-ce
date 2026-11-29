// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.audit

import java.io.OutputStream

/*
 * In-process retention for host diagnostic producers. Snapshots pin immutable
 * frames so writers can continue while an archive is written on a worker.
 */
class RecentLogBuffers(initialCapacity: LogBufferCapacity = LogBufferCapacity.DEFAULT) {
    enum class Channel(val fileName: String) {
        OPERATION("operation.log"), STARTUP("startup-events.log"),
    }

    class Snapshot internal constructor(
        private val frames: List<ByteArray>,
        val bytes: Int,
        val evictedEntries: Long,
        val oversizedEntries: Long,
    ) {
        fun writeTo(output: OutputStream) = frames.forEach(output::write)
    }

    private class Ring {
        val frames = ArrayDeque<ByteArray>()
        var bytes = 0
        var evicted = 0L
        var oversized = 0L

        fun trim(limit: Int) {
            while (bytes > limit) {
                bytes -= frames.removeFirst().size
                evicted++
            }
        }
    }

    private val instances = HashMap<String, MutableMap<Channel, Ring>>()
    private var capacity = initialCapacity

    @Synchronized
    fun resize(newCapacity: LogBufferCapacity) {
        if (capacity == newCapacity) return
        capacity = newCapacity
        instances.values.forEach { channels -> channels.values.forEach { it.trim(capacity.bytes) } }
    }

    @Synchronized
    fun append(vmId: String, channel: Channel, frame: ByteArray) {
        require(vmId.isNotBlank())
        if (frame.isEmpty()) return
        val ring = instances.getOrPut(vmId) { HashMap() }.getOrPut(channel) { Ring() }
        if (frame.size > capacity.bytes) {
            ring.oversized++
            return
        }
        ring.trim(capacity.bytes - frame.size)
        ring.frames.addLast(frame.copyOf())
        ring.bytes += frame.size
    }

    @Synchronized
    fun snapshot(vmId: String): Map<Channel, Snapshot> = instances[vmId].orEmpty().mapValues { (_, ring) ->
        Snapshot(ring.frames.toList(), ring.bytes, ring.evicted, ring.oversized)
    }

    @Synchronized
    fun remove(vmId: String) {
        instances.remove(vmId)
    }
}

enum class LogBufferCapacity(val label: String, kib: Int) {
    K256("256K", 256), K512("512K", 512), M1("1M", 1024), M2("2M", 2048),
    M4("4M", 4096), M8("8M", 8192), M16("16M", 16384);

    val bytes: Int = kib * 1024

    companion object {
        val DEFAULT = M4
        fun decode(value: String?): LogBufferCapacity = entries.firstOrNull { it.label == value } ?: DEFAULT
    }
}
