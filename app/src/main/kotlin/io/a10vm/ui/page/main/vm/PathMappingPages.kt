// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.page.main.vm

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.plus
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallExtendedFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.a10vm.ui.icons.AppIcons
import io.a10vm.ui.navigation.LocalNavigator
import io.a10vm.ui.navigation.Route
import io.a10vm.ui.page.main.widget.setting.BaseItemContainer
import io.a10vm.ui.page.main.widget.setting.BaseWidget
import io.a10vm.ui.page.main.widget.setting.NavigationItemWidget
import io.a10vm.ui.page.main.widget.setting.ExpressiveBackButton
import io.a10vm.ui.page.main.widget.setting.PageLoadingIndicator
import io.a10vm.ui.page.main.widget.setting.SegmentedColumn
import io.a10vm.ui.page.main.widget.setting.rememberScrollAwareFab
import io.a10vm.ui.theme.bottomShape
import io.a10vm.ui.theme.getMaterial3AppBarColor
import io.a10vm.ui.theme.middleShape
import io.a10vm.ui.theme.rememberMaterial3BlurBackdrop
import io.a10vm.ui.theme.singleShape
import io.a10vm.ui.theme.topShape
import io.a10vm.ui.theme.verseBoxMaterial3BlurEffect
import me.kanadex.geometryos.file.GuestPickerSlot
import me.kanadex.geometryos.mapping.HostFolderAccess
import me.kanadex.geometryos.mapping.PathMappingEditorAction
import me.kanadex.geometryos.mapping.PathMappingListAction
import me.kanadex.geometryos.mapping.PathMappingRule
import me.kanadex.geometryos.mapping.rememberPathMappingEditorViewModel
import me.kanadex.geometryos.mapping.rememberPathMappingListViewModel
import top.yukonga.miuix.kmp.blur.layerBackdrop

// 路径映射页面的 Material 3 分支：列表（增删、下拉刷新、加号随滚动收起）与新建/编辑页。
// 两页共用 me.kanadex.geometryos.mapping 的状态与动作，页面不判重名、不拼路径、不碰数据库。

/** 悬浮加号盖在最后一行之上，列表底部要让出它的高度（与虚拟机列表的 88dp 同一做法）。 */
private val MappingListBottomInset = 96.dp

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PathMappingPage(vmId: String, useBlur: Boolean) {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val viewModel = rememberPathMappingListViewModel(vmId)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val fab = rememberScrollAwareFab(listState)
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val backdrop = rememberMaterial3BlurBackdrop(useBlur)
    val refreshState = rememberPullToRefreshState()
    // 从新建/编辑页返回时重新读一次：注册表的实时推送只在页面处于组合中才收得到。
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

    Scaffold(
        // 大标题的滚动连接挂在列表上而不是 Scaffold 上：下拉刷新是它的父级，
        // 若把连接放在更外层，抬手后的展开位移会先被下拉刷新吃掉，大标题回不来。
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            LargeFlexibleTopAppBar(
                modifier = Modifier.verseBoxMaterial3BlurEffect(backdrop),
                windowInsets = TopAppBarDefaults.windowInsets.add(WindowInsets(left = 12.dp)),
                title = { Text("路径映射") },
                scrollBehavior = scrollBehavior,
                navigationIcon = { Row { ExpressiveBackButton { navigator.pop() }; Spacer(Modifier.size(16.dp)) } },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = backdrop.getMaterial3AppBarColor(),
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                    scrolledContainerColor = backdrop.getMaterial3AppBarColor(),
                ),
            )
        },
        floatingActionButton = {
            if (state.canEdit && state.permissionGranted) {
                FloatingActionButton(
                    modifier = Modifier.offset { IntOffset(x = 0, y = fab.offset.value.roundToPx()) },
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    onClick = { navigator.push(Route.PathMappingEdit(vmId)) },
                ) { Icon(AppIcons.Add, contentDescription = "新建规则") }
            }
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = { viewModel.dispatch(PathMappingListAction.Refresh) },
            state = refreshState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .then(backdrop?.let { Modifier.layerBackdrop(it) } ?: Modifier),
            indicator = {
                PullToRefreshDefaults.LoadingIndicator(
                    modifier = Modifier.align(Alignment.TopCenter),
                    isRefreshing = state.refreshing,
                    state = refreshState,
                )
            },
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .nestedScroll(fab.connection),
                contentPadding = PaddingValues(top = 8.dp, bottom = MappingListBottomInset),
            ) {
                item(key = "notice") {
                    MappingNoticeCard(
                        text = "把实体机的文件夹映射进这台虚拟机。两侧读写同一份文件，修改后立即生效。",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                if (!state.permissionGranted) {
                    item(key = "permission") {
                        MappingNoticeCard(
                            text = "需要这项访问权限，虚拟机才能读取实体机的文件夹。点这里去开启。",
                            modifier = Modifier
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                                .then(Modifier),
                            onClick = openSettings,
                        )
                    }
                }
                if (state.isLoading) {
                    item(key = "loading") {
                        PageLoadingIndicator("正在读取路径映射…", Modifier.fillParentMaxSize())
                    }
                } else if (state.isEmpty) {
                    item(key = "empty") {
                        SegmentedColumn(title = "路径映射") {
                            item {
                                BaseWidget(
                                    title = "还没有路径映射",
                                    description = if (state.canEdit && state.permissionGranted) {
                                        "点右下角的加号新建一条"
                                    } else {
                                        state.blockedReason ?: "稍后再试"
                                    },
                                )
                            }
                        }
                    }
                } else {
                    itemsIndexed(state.rules, key = { _, rule -> rule.id }) { index, rule ->
                        val shape = when {
                            state.rules.size == 1 -> singleShape
                            index == 0 -> topShape
                            index == state.rules.lastIndex -> bottomShape
                            else -> middleShape
                        }
                        PathMappingCard(
                            rule = rule,
                            shape = shape,
                            modifier = Modifier.animateItem(),
                            onClick = { navigator.push(Route.PathMappingEdit(vmId, rule.id)) },
                            onDelete = { viewModel.dispatch(PathMappingListAction.RequestDelete(rule)) },
                        )
                    }
                }
                state.error?.let { message ->
                    item(key = "error") {
                        Text(
                            text = message,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }

    state.pendingDelete?.let { rule ->
        AlertDialog(
            onDismissRequest = { viewModel.dispatch(PathMappingListAction.DismissDelete) },
            title = { Text("删除 " + rule.name) },
            text = { Text("这条映射会从虚拟机里移除，已经存在的文件不会被删除。") },
            confirmButton = {
                TextButton(onClick = { viewModel.dispatch(PathMappingListAction.ConfirmDelete) }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dispatch(PathMappingListAction.DismissDelete) }) { Text("取消") }
            },
        )
    }
    state.message?.let { message ->
        AlertDialog(
            onDismissRequest = { viewModel.dispatch(PathMappingListAction.DismissMessage) },
            title = { Text("路径映射") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { viewModel.dispatch(PathMappingListAction.DismissMessage) }) { Text("知道了") }
            },
        )
    }
}

/** 顶部说明卡：与 SukiSU 的 umount 页同一种解剖（图标 + 一行说明），只是这里讲实时生效。 */
@Composable
private fun MappingNoticeCard(text: String, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    if (onClick != null) {
        Card(onClick = onClick, modifier = modifier.fillMaxWidth(), colors = colors) {
            MappingNoticeRow(text)
        }
    } else {
        Card(modifier = modifier.fillMaxWidth(), colors = colors) {
            MappingNoticeRow(text)
        }
    }
}

@Composable
private fun MappingNoticeRow(text: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 与 Umount 路径管理页的 Material 分支一致：outlined 的 Info，主色。
        Icon(Icons.Outlined.Info, null, tint = MaterialTheme.colorScheme.primary)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

/** 一条规则：大标题是名字，小标题是"宿主目录 <=> 虚拟机目录"，右侧删除。 */
@Composable
private fun PathMappingCard(
    rule: PathMappingRule,
    shape: androidx.compose.ui.graphics.Shape,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceBright),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Outlined.Folder, null, tint = MaterialTheme.colorScheme.primary)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(rule.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = rule.summary,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Delete, contentDescription = "删除 " + rule.name,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PathMappingEditorPage(vmId: String, ruleId: String?, useBlur: Boolean) {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val viewModel = rememberPathMappingEditorViewModel(vmId, ruleId)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val backdrop = rememberMaterial3BlurBackdrop(useBlur)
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
    // 从选择器返回时草稿已经变了：页面重建会丢 remember，所以统一在恢复前台重读。
    LifecycleResumeEffect(vmId, ruleId) {
        viewModel.dispatch(PathMappingEditorAction.Reload)
        onPauseOrDispose {}
    }
    LaunchedEffect(state.saved) { if (state.saved) navigator.pop() }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            LargeFlexibleTopAppBar(
                modifier = Modifier.verseBoxMaterial3BlurEffect(backdrop),
                windowInsets = TopAppBarDefaults.windowInsets.add(WindowInsets(left = 12.dp)),
                title = { Text(if (state.isNew) "新建规则" else "编辑规则") },
                scrollBehavior = scrollBehavior,
                navigationIcon = { Row { ExpressiveBackButton { navigator.pop() }; Spacer(Modifier.size(16.dp)) } },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = backdrop.getMaterial3AppBarColor(),
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                    scrolledContainerColor = backdrop.getMaterial3AppBarColor(),
                ),
            )
        },
        floatingActionButton = {
            if (state.canSubmit && !state.working) {
                SmallExtendedFloatingActionButton(
                    modifier = Modifier.padding(bottom = 16.dp),
                    icon = { Icon(AppIcons.Save, contentDescription = "保存") },
                    text = { Text("保存") },
                    onClick = { viewModel.dispatch(PathMappingEditorAction.Submit) },
                )
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .then(backdrop?.let { Modifier.layerBackdrop(it) } ?: Modifier),
            contentPadding = padding + PaddingValues(bottom = 96.dp),
        ) {
            item {
                // 与「新建虚拟机」逐项一致：同一个分组、同一个容器、同一个输入框与内距来源。
                SegmentedColumn(title = if (state.isNew) "新建规则" else "编辑规则") {
                    item {
                        BaseItemContainer {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                OutlinedTextField(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 8.dp, horizontal = 16.dp),
                                    leadingIcon = { Icon(AppIcons.Edit, contentDescription = null) },
                                    label = { Text("名称（可留空，默认 规则 N）") },
                                    value = state.name,
                                    onValueChange = { viewModel.dispatch(PathMappingEditorAction.SetName(it)) },
                                    singleLine = true,
                                )
                            }
                        }
                    }
                }
            }
            // 与「新建虚拟机」同一副骨架：一个分类项一行，行里的箭头由 NavigationItemWidget 自己画，
            // 不新造图标，也不给这两行配装饰性图标。
            item {
                SegmentedColumn(title = "指向文件夹") {
                    item {
                        NavigationItemWidget(
                            icon = null,
                            iconPlaceholder = false,
                            title = "指向文件夹",
                            description = state.hostSummary,
                            onClick = {
                                when {
                                    state.permissionGranted -> pickFolder.launch(null)
                                    HostFolderAccess.needsAllFilesAccess() -> permissionPrompt = true
                                    else -> requestLegacyStorage.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                }
                            },
                        )
                    }
                }
            }
            item {
                SegmentedColumn(title = "符号链接位置") {
                    item {
                        NavigationItemWidget(
                            icon = null,
                            iconPlaceholder = false,
                            title = "符号链接位置",
                            description = state.linkSummary,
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
                }
            }
            state.error?.let { message ->
                item {
                    Text(
                        text = message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }

    if (permissionPrompt) {
        AlertDialog(
            onDismissRequest = { permissionPrompt = false },
            title = { Text("需要「所有文件访问」权限") },
            text = { Text("虚拟机需要这项权限才能读取实体机的文件夹。到系统设置里开启后回来重试。") },
            confirmButton = { TextButton(onClick = openSettings) { Text("去设置") } },
            dismissButton = { TextButton(onClick = { permissionPrompt = false }) { Text("取消") } },
        )
    }
    notice?.let { message ->
        AlertDialog(
            onDismissRequest = { notice = null },
            title = { Text("无法使用这个目录") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { notice = null }) { Text("知道了") } },
        )
    }
    state.rejection?.let { message ->
        // 重名与上限都在提交时判定：结论已定，只给一个按钮。
        AlertDialog(
            onDismissRequest = { viewModel.dispatch(PathMappingEditorAction.DismissRejection) },
            title = { Text("无法保存这条规则") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { viewModel.dispatch(PathMappingEditorAction.DismissRejection) }) { Text("知道了") }
            },
        )
    }
}
