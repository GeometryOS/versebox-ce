// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.page.miuix.vm

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import io.a10vm.ui.icons.AppIcons
import io.a10vm.ui.icons.AppMiuixIcons
import io.a10vm.ui.navigation.LocalNavigator
import io.a10vm.ui.navigation.Route
import io.a10vm.ui.page.main.widget.setting.rememberScrollAwareFab
import io.a10vm.ui.page.miuix.widgets.MiuixConfirmDialog
import io.a10vm.ui.page.miuix.widgets.MiuixNoticeDialog
import io.a10vm.ui.page.miuix.widgets.MiuixHintTextField
import io.a10vm.ui.page.miuix.widgets.MiuixPageLoading
import io.a10vm.ui.page.miuix.widgets.MiuixSettingsScaffold
import io.a10vm.ui.page.miuix.widgets.miuixCardInset
import io.a10vm.ui.page.miuix.widgets.miuixSection
import me.kanadex.geometryos.file.GuestPickerSlot
import me.kanadex.geometryos.mapping.HostFolderAccess
import me.kanadex.geometryos.mapping.PathMappingEditorAction
import me.kanadex.geometryos.mapping.PathMappingListAction
import me.kanadex.geometryos.mapping.PathMappingRule
import me.kanadex.geometryos.mapping.rememberPathMappingEditorViewModel
import me.kanadex.geometryos.mapping.rememberPathMappingListViewModel
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.FloatingActionButton as MiuixFloatingActionButton
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Delete
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

/** 悬浮加号盖在最后一行之上：列表底部让出它的高度，与虚拟机列表同一做法。 */
private val MappingListBottomInset = 96.dp

// 路径映射页面的 Miuix 分支：列表带下拉刷新，加号随滚动平移退出；编辑页与新建页是同一份实现。
// 版式参照 sukisu 的 umount 路径管理页（说明卡 + 卡片列表 + 删除），加号行为参照 App Profile 模板页。

@Composable
fun MiuixPathMappingPage(vmId: String, enableBlur: Boolean) {
    val navigator = LocalNavigator.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val viewModel = rememberPathMappingListViewModel(vmId)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val fab = rememberScrollAwareFab(listState)
    LifecycleResumeEffect(vmId) {
        viewModel.dispatch(PathMappingListAction.Refresh)
        onPauseOrDispose {}
    }
    val openSettings = {
        HostFolderAccess.settingsIntent(context)?.let { intent ->
            runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        Unit
    }

    MiuixSettingsScaffold(
        title = "路径映射",
        enableBlur = enableBlur,
        showBackButton = true,
        listState = listState,
        isRefreshing = state.refreshing,
        onRefresh = { viewModel.dispatch(PathMappingListAction.Refresh) },
        bottomContentPadding = MappingListBottomInset,
        fabScrollConnection = fab.connection,
        floatingActionButton = {
            if (state.canEdit && state.permissionGranted) {
                // 逐项照 App Profile 模板页的加号：primary 底色、无阴影、20dp 内距、
                // 0.05dp 描边，图标 40dp；收起时靠 offset 平移到屏幕外。
                MiuixFloatingActionButton(
                    containerColor = MiuixTheme.colorScheme.primary,
                    shadowElevation = 0.dp,
                    onClick = { navigator.push(Route.PathMappingEdit(vmId)) },
                    modifier = Modifier
                        .offset { IntOffset(x = 0, y = fab.offset.value.roundToPx()) }
                        .padding(end = 20.dp, bottom = 20.dp)
                        .border(0.05.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.5f), CircleShape),
                ) {
                    Icon(AppIcons.Add, "新建规则", Modifier.size(40.dp), tint = MiuixTheme.colorScheme.onPrimary)
                }
            }
        },
    ) {
        item(key = "notice") {
            MiuixMappingNotice(
                text = "把实体机的文件夹映射进这台虚拟机。两侧读写同一份文件，修改后立即生效。",
            )
        }
        if (!state.permissionGranted) {
            item(key = "permission") {
                MiuixMappingNotice(
                    text = "需要这项访问权限，虚拟机才能读取实体机的文件夹。点这里去开启。",
                    onClick = openSettings,
                )
            }
        }
        when {
            state.isLoading -> item(key = "loading") {
                MiuixPageLoading("正在读取路径映射…", Modifier.fillParentMaxSize())
            }
            state.isEmpty -> miuixSection("路径映射") {
                BasicComponent(
                    title = "还没有路径映射",
                    summary = if (state.canEdit && state.permissionGranted) "点右下角的加号新建一条" else state.blockedReason.orEmpty(),
                )
            }
            else -> items(state.rules, key = { it.id }) { rule ->
                MiuixMappingCard(
                    rule = rule,
                    modifier = Modifier.animateItem(),
                    onClick = { navigator.push(Route.PathMappingEdit(vmId, rule.id)) },
                    onDelete = { viewModel.dispatch(PathMappingListAction.RequestDelete(rule)) },
                )
            }
        }
        state.error?.let { message ->
            item(key = "error") { BasicComponent(title = message) }
        }
    }

    state.pendingDelete?.let { rule ->
        MiuixConfirmDialog(
            show = true,
            title = "删除 " + rule.name,
            message = "这条映射会从虚拟机里移除，已经存在的文件不会被删除。",
            confirmText = "删除",
            onConfirm = { viewModel.dispatch(PathMappingListAction.ConfirmDelete) },
            onDismissRequest = { viewModel.dispatch(PathMappingListAction.DismissDelete) },
        )
    }
    state.message?.let { message ->
        MiuixNoticeDialog(true, "路径映射", message, "知道了") {
            viewModel.dispatch(PathMappingListAction.DismissMessage)
        }
    }
}

@Composable
private fun MiuixMappingNotice(text: String, onClick: (() -> Unit)? = null) {
    Card(
        modifier = Modifier.miuixCardInset(),
        onClick = onClick,
        pressFeedbackType = PressFeedbackType.Sink,
        showIndication = onClick != null,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 与 Umount 路径管理页的说明卡逐项一致：outlined 的 Info，主色，正文用正文色与默认字号。
            Icon(Icons.Outlined.Info, null, tint = MiuixTheme.colorScheme.primary)
            top.yukonga.miuix.kmp.basic.Text(text = text, color = MiuixTheme.colorScheme.onSurface)
        }
    }
}

@Composable
private fun MiuixMappingCard(
    rule: PathMappingRule,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = modifier.miuixCardInset(),
        onClick = onClick,
        pressFeedbackType = PressFeedbackType.Sink,
        showIndication = true,
    ) {
        BasicComponent(
            title = rule.name,
            summary = rule.summary,
            titleColor = BasicComponentDefaults.titleColor(color = MiuixTheme.colorScheme.onSurface),
            // 三个图标都照 Umount 路径管理页：outlined Folder 24dp 主色，删除用 miuix 的 Delete 主色。
            startAction = {
                Icon(Icons.Outlined.Folder, null, modifier = Modifier.size(24.dp), tint = MiuixTheme.colorScheme.primary)
            },
            endActions = {
                IconButton(onClick = onDelete) {
                    Icon(MiuixIcons.Delete, "删除 " + rule.name, tint = MiuixTheme.colorScheme.primary)
                }
            },
        )
    }
}

@Composable
fun MiuixPathMappingEditorPage(vmId: String, ruleId: String?, enableBlur: Boolean) {
    val navigator = LocalNavigator.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val viewModel = rememberPathMappingEditorViewModel(vmId, ruleId)
    val state by viewModel.state.collectAsStateWithLifecycle()
    var permissionPrompt by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = HostFolderAccess.pathOf(uri)
        if (path == null) notice = "只支持内部存储（/storage/emulated/0）里的目录"
        else viewModel.dispatch(PathMappingEditorAction.SetHostPath(path))
    }
    val openSettings = {
        HostFolderAccess.settingsIntent(context)?.let { intent ->
            runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        permissionPrompt = false
        Unit
    }
    val requestLegacyStorage = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        viewModel.dispatch(PathMappingEditorAction.Reload)
    }
    LifecycleResumeEffect(vmId, ruleId) {
        viewModel.dispatch(PathMappingEditorAction.Reload)
        onPauseOrDispose {}
    }
    LaunchedEffect(state.saved) { if (state.saved) navigator.pop() }

    MiuixSettingsScaffold(
        title = if (state.isNew) "新建规则" else "编辑规则",
        enableBlur = enableBlur,
        closeButton = true,
        imePadding = true,
        topBarActions = {
            val enabled = state.canSubmit && !state.working
            IconButton(onClick = { viewModel.dispatch(PathMappingEditorAction.Submit) }, enabled = enabled) {
                Icon(
                    AppMiuixIcons.Ok,
                    "保存",
                    tint = if (enabled) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.disabledOnSurface,
                )
            }
        },
    ) {
        item {
            // 与「新建虚拟机」逐项一致：名称输入框裸露在页面最上方，不在卡片里，
            // 焦点描边、左右内距与内距来源都由同一个组件给。
            MiuixHintTextField(
                value = state.name,
                onValueChange = { viewModel.dispatch(PathMappingEditorAction.SetName(it)) },
                labelText = "名称",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp, horizontal = 12.dp),
            )
        }
        // 与「新建虚拟机」同一副骨架：一个分类项一行，行里没有图标，标题由分类项自己给。
        miuixSection("指向文件夹") {
            BasicComponent(
                title = "指向文件夹",
                summary = state.hostSummary,
                onClick = {
                    when {
                        state.permissionGranted -> pickFolder.launch(null)
                        HostFolderAccess.needsAllFilesAccess() -> permissionPrompt = true
                        else -> requestLegacyStorage.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    }
                },
            )
        }
        miuixSection("符号链接位置") {
            BasicComponent(
                title = "符号链接位置",
                summary = state.linkSummary,
                onClick = {
                    navigator.push(
                        Route.GuestFilePicker(
                            id = vmId,
                            slot = GuestPickerSlot.MappingGuestDirectory.name,
                            files = false,
                            folders = true,
                            single = true,
                        ),
                    )
                },
            )
        }
        state.error?.let { message -> item { BasicComponent(title = message) } }
    }

    if (permissionPrompt) {
        MiuixConfirmDialog(
            show = true,
            title = "需要「所有文件访问」权限",
            message = "虚拟机需要这项权限才能读取实体机的文件夹。到系统设置里开启后回来重试。",
            confirmText = "去设置",
            onConfirm = openSettings,
            onDismissRequest = { permissionPrompt = false },
        )
    }
    notice?.let { message ->
        MiuixNoticeDialog(true, "无法使用这个目录", message, "知道了") { notice = null }
    }
    state.rejection?.let { message ->
        MiuixNoticeDialog(true, "无法保存这条规则", message, "知道了") {
            viewModel.dispatch(PathMappingEditorAction.DismissRejection)
        }
    }
}
