// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.vm

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.a10vm.ui.verse.AppState
import io.a10vm.ui.verse.LocalAppState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import me.kanadex.geometryos.shared.TimestampText

/*
 * Both themes render the registry snapshot. An open session only advances while
 * the service confirms that the same session is alive.
 */
internal data class VmStatsState(
    val created: String = "未知",
    val booted: String = "未知",
    val duration: String = "未知",
    val isLoading: Boolean = true,
    val missing: Boolean = false,
)

internal fun vmBootDate(at: Long?) = TimestampText.dateTimeOrUnknown(at)

internal fun vmRuntimeDuration(start: Long, end: Long, live: Boolean, now: Long): String = when {
    start <= 0L -> "未知"
    end >= start -> TimestampText.duration(end - start)
    live && now >= start -> TimestampText.duration(now - start) + "（运行中）"
    else -> "未知"
}

internal class VmStatsViewModel(app: AppState, scope: CoroutineScope, id: String) {
    private val clock = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(1_000)
        }
    }
    val state = combine(
        app.devices.map { rows -> rows.firstOrNull { it.id == id } }.distinctUntilChanged(),
        app.devicesLoaded,
        app.runtimes.map { it[id]?.runningSince ?: 0L }.distinctUntilChanged(),
        clock,
    ) { device, loaded, liveStart, now ->
        if (device == null) VmStatsState(isLoading = !loaded, missing = loaded)
        else VmStatsState(
            created = TimestampText.dateTimeOrUnknown(device.createdAt),
            booted = vmBootDate(device.bootAt),
            duration = vmRuntimeDuration(device.sessionStartedAt, device.sessionEndedAt,
                liveStart == device.sessionStartedAt, now),
            isLoading = false,
        )
    }.stateIn(scope, SharingStarted.WhileSubscribed(), VmStatsState())
}

@Composable
internal fun rememberVmStatsViewModel(vmId: String): VmStatsViewModel {
    val app = LocalAppState.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    return remember(app, scope, vmId) { VmStatsViewModel(app, scope, vmId) }
}
