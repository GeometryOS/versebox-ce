// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.boot

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

// Each VM keeps its own pending start, including when its window has yet to be created.
object BootRestartBus {
    private val pending = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    private val repairing = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val leavingRecovery = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val vmIds = pending.asStateFlow()

    fun request(vmId: String, recovery: Boolean = false) {
        leavingRecovery.remove(vmId)
        repairing.remove(vmId)
        if (vmId.isNotEmpty()) pending.update { it + (vmId to recovery) }
    }

    fun rememberRepair(vmId: String, recovery: Boolean) {
        repairing[vmId] = recovery
    }

    fun retry(vmId: String) = request(vmId, repairing.remove(vmId) ?: false)

    fun afterRecovery(vmId: String) { leavingRecovery.add(vmId) }

    fun takeRecoveryExit(vmId: String) = leavingRecovery.remove(vmId)

    fun consume(vmId: String): Boolean? = pending.getAndUpdate { it - vmId }[vmId]
}
