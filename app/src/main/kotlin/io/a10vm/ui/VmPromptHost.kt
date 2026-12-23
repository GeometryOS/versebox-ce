// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui

import android.view.ViewTreeObserver
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.a10vm.ui.boot.BootUiState
import io.a10vm.ui.page.miuix.widgets.MiuixCheckboxWidget
import io.a10vm.ui.page.miuix.widgets.MiuixConfirmDialog
import me.kanadex.geometryos.prompts.DebugRequest
import me.kanadex.geometryos.prompts.VmPrompts
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flowOf
import java.util.UUID

/*
 * 只在被选中的窗口渲染调试请求。弹窗本身会取得窗口焦点，故焦点丢失
 * 不撤销所属权，由另一个窗口获得焦点或当前窗口暂停来完成交接。
 */
@Composable
internal fun VmPromptHost(
    useMiuix: Boolean,
    vmId: String = "",
    boot: BootUiState? = null,
    changes: Flow<BootUiState>? = null,
    bootDialogs: @Composable () -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    val center = remember(context) { VmPrompts.get(context) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = LocalView.current
    val token = remember(lifecycle, view) { UUID.randomUUID().toString() }
    val active by lifecycle.currentStateFlow.collectAsState()
    val delivery by center.delivery.collectAsState()
    val blocked = boot?.hasDialog == true

    DisposableEffect(token) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    center.resumed(token)
                    if (view.hasWindowFocus()) center.focused(token)
                }
                Lifecycle.Event.ON_PAUSE -> center.paused(token)
                Lifecycle.Event.ON_DESTROY -> center.removed(token)
                else -> Unit
            }
        }
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { gained ->
            if (gained) center.focused(token)
        }
        view.viewTreeObserver.addOnWindowFocusChangeListener(focus)
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(focus)
            center.removed(token)
        }
    }
    // 窗口停止重绘时仍须接收后台完成的 ROM 检查。
    LaunchedEffect(token, changes, vmId) {
        (changes ?: flowOf(boot)).distinctUntilChangedBy { it?.romGate to it?.hasDialog }.collect {
            center.boot(token, vmId, it?.vmName.orEmpty(), it?.romGate, it?.hasDialog == true)
        }
    }
    if (active != Lifecycle.State.RESUMED) return
    if (blocked) {
        bootDialogs()
        return
    }
    if (delivery.owner != token) return
    val request = delivery.request ?: return
    key(request.peer.id) {
        DebugAuthorization(useMiuix, request, { center.defer(request.peer.id, token) }) { allow, remember ->
            center.decide(request.peer.id, token, allow, remember)
        }
    }
}

@Composable
private fun DebugAuthorization(
    useMiuix: Boolean, request: DebugRequest, later: () -> Unit, decide: (allow: Boolean, remember: Boolean) -> Unit,
) {
    var always by remember { mutableStateOf(false) }
    val label = "始终允许这台计算机调试此虚拟机"
    val accept = { decide(true, always) }
    val reject = { decide(false, false) }
    if (useMiuix) {
        MiuixConfirmDialog(
            show = true,
            title = request.title,
            message = AnnotatedString(request.body),
            confirmText = "允许",
            dismissText = "拒绝",
            onConfirm = accept,
            onDismissRequest = later,
            onDismissButton = reject,
            extraContent = {
                MiuixCheckboxWidget(title = label, checked = always, onCheckedChange = { always = it })
            },
        )
    } else {
        AlertDialog(
            onDismissRequest = later,
            title = { Text(request.title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(request.body)
                    Row(
                        Modifier.fillMaxWidth().toggleable(always, role = Role.Checkbox) { always = it }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = always, onCheckedChange = null)
                        Text(label, modifier = Modifier.padding(start = 12.dp))
                    }
                }
            },
            confirmButton = { TextButton(onClick = accept) { Text("允许") } },
            dismissButton = { TextButton(onClick = reject) { Text("拒绝") } },
        )
    }
}
