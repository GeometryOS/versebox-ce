// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.page.miuix.vm

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.a10vm.runtime.RenameResult
import io.a10vm.runtime.VmDevice
import io.a10vm.ui.icons.AppIcons
import io.a10vm.ui.icons.AppMiuixIcons
import io.a10vm.ui.navigation.LocalNavigator
import io.a10vm.ui.navigation.Route
import io.a10vm.ui.page.miuix.widgets.MiuixBadge
import io.a10vm.ui.page.miuix.widgets.MiuixConfirmDialog
import io.a10vm.ui.page.miuix.widgets.MiuixListMetrics
import io.a10vm.ui.page.main.widget.setting.rememberScrollAwareFab
import io.a10vm.ui.page.miuix.widgets.MiuixSettingsScaffold
import io.a10vm.ui.page.miuix.widgets.miuixCardInset
import io.a10vm.ui.page.miuix.widgets.miuixSection
import io.a10vm.ui.settings.rememberAppPreferences
import io.a10vm.ui.verse.LocalAppState
import io.a10vm.ui.verse.VmRuntime
import io.a10vm.ui.vm.VmActions
import io.a10vm.ui.vm.startAndOpen
import io.a10vm.ui.vm.vmBootingFx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.text.style.TextOverflow
import me.kanadex.geometryos.shared.VmErrorTextPolicy
import me.kanadex.geometryos.shared.VmListOrder
import me.kanadex.geometryos.shared.VmListProjection
import me.kanadex.geometryos.shared.VmListRows
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.window.WindowDialog
import top.yukonga.miuix.kmp.window.WindowListPopup

/** 悬浮底栏盖在页面之上，列表与搜索结果都要让出这块高度。 */
private val VmListBottomBarInset = 88.dp

/**
 * 虚拟机列表（Miuix 分支）。
 *
 * 版式：一张卡 = 一条配置，卡片自身就是入口（点卡片进管理页，
 * 右下角为「更多」菜单与始终可用的启动/进入按钮；停止只在菜单中二次确认。
 *
 * 左右 12dp / 纵向 12dp 网格来自 [MiuixSettingsScaffold] + [miuixSection]。
 */
@Composable
fun MiuixVmListPage(
    enableBlur: Boolean,
    title: String,
    outerPadding: PaddingValues = PaddingValues(),
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    /** 加号在主壳里：本页只把"该收起多少"交回去，按钮的显隐仍由主壳管。 */
    onFabOffset: (Dp) -> Unit = {},
) {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val appState = LocalAppState.current
    val devices by appState.devices.collectAsStateWithLifecycle()
    val preferences = rememberAppPreferences()
    val order by preferences.vmListOrder.collectAsStateWithLifecycle()
    var status by rememberSaveable(stateSaver = VmSearchStatusSaver) {
        mutableStateOf(VmSearchStatus(label = ""))
    }
    val query = status.query
    val searching = status.shouldExpand()
    val projection = remember { VmListProjection() }
    val searchProjection = remember { VmListProjection() }
    val listState = rememberLazyListState()
    val searchListState = rememberLazyListState()
    val snapshot by produceState<VmListRows?>(null, devices, order) {
        value = withContext(Dispatchers.Default) {
            synchronized(projection) { VmListRows("", order, projection.visible(devices, order, "")) }
        }
    }
    val matches by produceState<VmListRows?>(null, devices, order, query) {
        value = withContext(Dispatchers.Default) {
            synchronized(searchProjection) {
                VmListRows(query, order, searchProjection.visible(devices, order, query))
            }
        }
    }
    val runtimes by appState.runtimes.collectAsStateWithLifecycle()
    val devicesLoaded by appState.devicesLoaded.collectAsStateWithLifecycle()
    val backup = io.a10vm.ui.navigation.LocalBackup.current
    // 加号在主壳里，滚动连接必须挂在页面的列表上；把折算出的位移交回主壳。
    val fab = rememberScrollAwareFab(listState, outerPadding.calculateBottomPadding())
    LaunchedEffect(fab.offset.value) { onFabOffset(fab.offset.value) }

    var renameTarget by remember { mutableStateOf<VmDevice?>(null) }
    var stopTarget by remember { mutableStateOf<VmDevice?>(null) }
    // 进二级页之前先把搜索收掉，否则返回栈里留着一个搜索态，用户按返回会回到"搜索页面"。
    val openVm = { id: String ->
        status = status.copy(query = "", stage = VmSearchStatus.Stage.Collapsed)
        navigator.push(Route.VmManage(id))
    }
    LaunchedEffect(query) { searchListState.scrollToItem(0) }
    val deviceRow: @Composable (Modifier, VmDevice, () -> Unit) -> Unit = { modifier, device, onClick ->
        val runtime = runtimes[device.id] ?: VmRuntime()
        MiuixVmCard(
            modifier = modifier,
            device = device,
            romTitle = appState.exactRomOf(device)?.title,
            runtime = runtime,
            onClick = onClick,
            onLaunch = { VmActions.launch(context, appState, device, runtime) },
            onStop = { stopTarget = device },
            onBackup = { backup.dispatch(me.kanadex.geometryos.backup.BackupAction.Capture(device.id)) },
            onRename = { renameTarget = device },
        )
    }
    val cards: LazyListScope.() -> Unit = {
        val rows = snapshot?.takeIf { devicesLoaded }
        if (rows == null) {
            item(key = "loading") {
                io.a10vm.ui.page.miuix.widgets.MiuixPageLoading("正在读取虚拟机…", Modifier.fillParentMaxSize())
            }
        } else if (rows.rows.isEmpty()) {
            miuixSection {
                BasicComponent(title = "还没有虚拟机", summary = "点右下角的加号新建一台")
            }
        }
        items(rows?.rows.orEmpty(), key = { it.id }, contentType = { "vm" }) { device ->
            deviceRow(Modifier.animateItem(), device) { openVm(device.id) }
        }
    }
    // 搜索结果是同一批条目的另一种投影，键与主列表一致，所以点击后列表位置不会跳。
    val searchCards: LazyListScope.() -> Unit = {
        val rows = matches?.takeIf { it.isCurrent(query, order) }
        if (rows == null) {
            item(key = "search-loading") {
                io.a10vm.ui.page.miuix.widgets.MiuixPageLoading("正在筛选虚拟机…", Modifier.fillParentMaxSize())
            }
        } else if (rows.rows.isEmpty()) {
            miuixSection {
                BasicComponent(
                    title = if (query.isBlank()) "输入名称开始搜索" else "没有匹配的虚拟机",
                )
            }
        }
        items(rows?.rows.orEmpty(), key = { it.id }, contentType = { "vm" }) { device ->
            deviceRow(Modifier.animateItem(), device) { openVm(device.id) }
        }
    }
    // 展开层必须是页面最后一个子节点，否则盖不住顶栏，用户会看到两层输入框叠在一起。
    Box(modifier = Modifier.fillMaxSize()) {
        MiuixSettingsScaffold(
            title = title,
            enableBlur = enableBlur,
            outerPadding = outerPadding,
            listState = listState,
            fabScrollConnection = fab.connection,
            belowTopBar = {
                MiuixVmSearchTopBarField(status = status, onStatusChange = { status = it })
            },
            topBarActions = {
                if (!searching) MiuixVmOrderMenu(order, preferences::setVmListOrder)
            },
            bottomContentPadding = VmListBottomBarInset,
            content = {
                if (!searching) cards()
            },
        )
        // 这一层始终组合：它靠 animateDpAsState 从折叠位置动画到顶部来推进状态机，
        // 只在展开时才组合就会"出生即终点"，动画不跑、完成回调不触发，结果区永远不出现。
        MiuixVmSearchSurface(status = status, onStatusChange = { status = it }) {
            // 键盘高度从 WindowInsets.ime 取，列表底部至少让出这么多，否则最后一条被键盘压住。
            val imeBottom = WindowInsets.ime.asPaddingValues().calculateBottomPadding()
            LazyColumn(
                state = searchListState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    top = MiuixListMetrics.SectionGap,
                    bottom = max(VmListBottomBarInset, imeBottom),
                ),
                verticalArrangement = Arrangement.spacedBy(MiuixListMetrics.SectionGap),
                content = searchCards,
            )
        }
    }

    stopTarget?.let { device ->
        MiuixConfirmDialog(
            show = true,
            title = "停止 " + device.name + "？",
            message = "将结束这台虚拟机的当前运行。",
            confirmText = "停止",
            onConfirm = {
                stopTarget = null
                appState.stop(device.id)
            },
            onDismissRequest = { stopTarget = null },
        )
    }

    renameTarget?.let { device ->
        MiuixRenameDialog(
            device = device,
            onDismiss = { renameTarget = null },
            onConfirm = { name ->
                val result = appState.rename(device.id, name)
                appState.recordRename(device, result is RenameResult.Renamed, VmActions.renameMessage(result))
                if (result is RenameResult.Renamed) renameTarget = null
                result
            },
        )
    }
}

/**
 * 一张虚拟机卡，结构与「配置」页的卡片对齐：
 * 上部标题（粗体）/ 副标题 / 运行详情 → 细线 → 下部状态徽标 + 更多菜单 + 启动按钮。
 * 整张卡可点（进管理页），启动中也不禁止跳转。
 */
@Composable
private fun MiuixVmOrderMenu(order: VmListOrder, onChange: (VmListOrder) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, holdDownState = open) {
            Icon(AppMiuixIcons.Tune, contentDescription = "虚拟机排序")
        }
        WindowListPopup(show = open, alignment = PopupPositionProvider.Align.End, onDismissRequest = { open = false }) {
            ListPopupColumn {
                VmListOrder.Direction.entries.forEachIndexed { index, option ->
                    DropdownImpl(text = option.label, optionSize = VmListOrder.Direction.entries.size,
                        isSelected = option == order.direction, index = index, onSelectedIndexChange = {
                            onChange(order.copy(direction = option))
                            open = false
                        })
                }
                HorizontalDivider()
                VmListOrder.Field.entries.forEachIndexed { index, option ->
                    DropdownImpl(text = option.label, optionSize = VmListOrder.Field.entries.size,
                        isSelected = option == order.field, index = index, onSelectedIndexChange = {
                            onChange(order.copy(field = option))
                            open = false
                        })
                }
            }
        }
    }
}

@Composable
private fun MiuixVmCard(
    modifier: Modifier,
    device: VmDevice,
    romTitle: String?,
    runtime: VmRuntime,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onLaunch: () -> Unit,
    onStop: () -> Unit,
    onBackup: () -> Unit,
) {
    // 菜单弹层以这张卡的「更多」按钮为锚点，与记录页右上角筛选同款交互。
    var menuOpen by remember { mutableStateOf(false) }
    Card(
        modifier = modifier
            .miuixCardInset()
            .vmBootingFx(active = runtime.busy && !runtime.running),
        onClick = onClick,
        showIndication = true,
        pressFeedbackType = PressFeedbackType.Tilt,
    ) {
        // 上部：标题（粗体）+ 副标题 + 运行详情
        Column(
            modifier = Modifier.padding(top = 16.dp, start = 16.dp, end = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = device.name,
                style = MiuixTheme.textStyles.title4,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface,
            )
            Text(
                text = buildString {
                    append(VmActions.deviceSubtitle(device, romTitle))
                    if (device.legacy) append("，已有数据")
                },
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            val preview = remember(runtime.detail) { VmErrorTextPolicy.preview(runtime.detail) }
            if (preview.text.isNotBlank()) {
                Text(
                    text = preview.text,
                    maxLines = preview.maxLines,
                    overflow = TextOverflow.Ellipsis,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        HorizontalDivider(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        )
        // 下部：可启动提示（状态 badge） + 更多菜单 + 启动按钮
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MiuixBadge(
                text = VmActions.stateLabel(runtime),
                textColor = when (VmActions.tone(runtime)) {
                    VmActions.Tone.Error -> MiuixTheme.colorScheme.error
                    VmActions.Tone.Active -> MiuixTheme.colorScheme.primary
                    VmActions.Tone.Busy -> MiuixTheme.colorScheme.onTertiaryContainer
                    else -> MiuixTheme.colorScheme.onSecondaryContainer
                },
                containerColor = when (VmActions.tone(runtime)) {
                    VmActions.Tone.Error -> MiuixTheme.colorScheme.error.copy(alpha = 0.15f)
                    VmActions.Tone.Active -> MiuixTheme.colorScheme.primary.copy(alpha = 0.15f)
                    VmActions.Tone.Busy -> MiuixTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f)
                    else -> MiuixTheme.colorScheme.secondaryContainer
                },
            )
            Spacer(modifier = Modifier.weight(1f))
            Box {
                IconButton(
                    onClick = { menuOpen = true },
                    holdDownState = menuOpen,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(imageVector = AppIcons.MoreVert, contentDescription = "更多")
                }
                WindowListPopup(
                    show = menuOpen,
                    alignment = PopupPositionProvider.Align.End,
                    onDismissRequest = { menuOpen = false },
                ) {
                    ListPopupColumn {
                        BasicComponent(
                            title = "管理",
                            onClick = {
                                menuOpen = false
                                onClick()
                            },
                        )
                        BasicComponent(
                            title = "重命名",
                            onClick = {
                                menuOpen = false
                                onRename()
                            },
                        )
                        BasicComponent(title = "备份虚拟机", onClick = {
                            menuOpen = false
                            onBackup()
                        })
                        if (VmActions.canStop(runtime)) {
                            BasicComponent(
                                title = "停止虚拟机",
                                titleColor = BasicComponentDefaults.titleColor(color = MiuixTheme.colorScheme.error),
                                onClick = {
                                    menuOpen = false
                                    onStop()
                                },
                            )
                        }
                    }
                }
            }
            VmLaunchButton(runtime = runtime, onLaunch = onLaunch)
        }
    }
}

/**
 * 操作按钮使用组件库的 Button，运行态只改变「启动/进入」文案。
 */
@Composable
private fun VmLaunchButton(runtime: VmRuntime, onLaunch: () -> Unit) {
    Button(
        onClick = onLaunch,
        colors = ButtonDefaults.buttonColorsPrimary(),
    ) {
        Text(text = VmActions.launchLabel(runtime))
    }
}

/**
 * 重命名对话框：miuix [WindowDialog] + 库自带 [TextField]（label 当占位符），
 * 下面是「取消 / 确定」等宽双按钮（确定 primary）——与安装器弹窗同一排法。
 * 输入 → VmActions.canSubmit → AppState.rename（SQLite 事务 + 唯一索引）。
 */
@Composable
fun MiuixRenameDialog(
    device: VmDevice,
    onDismiss: () -> Unit,
    onConfirm: (String) -> RenameResult,
) {
    var name by remember(device.id) { mutableStateOf(device.name) }
    var error by remember(device.id) { mutableStateOf<String?>(null) }
    MiuixNameDialog(
        title = "重命名虚拟机", label = "名称", value = name, error = error,
        onValueChange = { name = it; error = null }, onDismiss = onDismiss,
        onConfirm = {
            if (!VmActions.canSubmit(name)) {
                error = "名字不能为空，且最长 " + io.a10vm.runtime.VmRegistry.MAX_NAME_LENGTH + " 个字"
            } else {
                val result = onConfirm(name)
                if (result !is RenameResult.Renamed) error = VmActions.renameMessage(result)
            }
        },
    )
}

@Composable
internal fun MiuixNameDialog(
    title: String, label: String, value: String, error: String?,
    onValueChange: (String) -> Unit, onDismiss: () -> Unit, onConfirm: () -> Unit,
    enabled: Boolean = true,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    WindowDialog(
        show = true,
        onDismissRequest = onDismiss,
        title = title,
        content = {
            Column {
                TextField(
                    value = value,
                    onValueChange = onValueChange,
                    enabled = enabled,
                    label = label,
                    trailingIcon = trailingIcon,
                    useLabelAsPlaceholder = true,
                    singleLine = true,
                )
                error?.let {
                    Text(
                        text = it,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Spacer(modifier = Modifier.size(24.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        modifier = Modifier.weight(1f),
                        text = "取消",
                        enabled = enabled,
                        onClick = onDismiss,
                    )
                    TextButton(
                        modifier = Modifier.weight(1f),
                        text = "确定",
                        enabled = enabled,
                        onClick = onConfirm,
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                    )
                }
            }
        },
    )
}
