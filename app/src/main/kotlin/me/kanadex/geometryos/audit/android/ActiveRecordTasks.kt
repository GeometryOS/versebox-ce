// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.audit.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/*
 * Links a live record to its process-local owner. The owner closes its registration
 * before publishing terminal evidence. A request never edits the record store.
 */
internal object ActiveRecordTasks {
    private val lock = Any()
    private val entries = mutableMapOf<Long, Entry>()
    private val available = MutableStateFlow<Set<Long>>(emptySet())
    val cancellable = available.asStateFlow()

    class Entry(val id: Long, val request: () -> Unit) : AutoCloseable {
        override fun close() {
            synchronized(lock) {
                if (entries.remove(id, this)) available.value = available.value - id
            }
        }
    }

    fun register(id: Long, request: () -> Unit): Entry = synchronized(lock) {
        check(id !in entries) { "任务已经登记" }
        Entry(id, request).also {
            entries[id] = it
            available.value = available.value + id
        }
    }

    fun terminate(id: Long): Boolean {
        val entry = synchronized(lock) {
            val task = entries.remove(id) ?: return false
            available.value = available.value - id
            task
        }
        entry.request()
        return true
    }
}
