// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.page.main.vm

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.a10vm.runtime.RenameResult
import io.a10vm.runtime.VmDevice
import io.a10vm.runtime.VmRegistry
import io.a10vm.ui.icons.AppIcons
import io.a10vm.ui.navigation.LocalNavigator
import io.a10vm.ui.navigation.Route
import io.a10vm.ui.page.main.widget.chip.CapsuleTag
import io.a10vm.ui.page.main.widget.setting.rememberScrollAwareFab
import io.a10vm.ui.settings.rememberAppPreferences
import io.a10vm.ui.theme.getMaterial3AppBarColor
import io.a10vm.ui.theme.rememberMaterial3BlurBackdrop
import io.a10vm.ui.theme.verseBoxMaterial3BlurEffect
import io.a10vm.ui.verse.LocalAppState
import io.a10vm.ui.verse.VmRuntime
import io.a10vm.ui.vm.VmActions
import io.a10vm.ui.vm.vmBootingFx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.text.style.TextOverflow
import me.kanadex.geometryos.shared.VmErrorTextPolicy
import me.kanadex.geometryos.shared.VmListOrder
import me.kanadex.geometryos.shared.VmListProjection
import me.kanadex.geometryos.shared.VmListRows
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop

/**
 * 虚拟机列表（Material 3 Expressive 分支）。
 *
 * 与 Miuix 分支同一结构：一张卡 = 一台虚拟机，整卡可点进管理页；
 * 右下角提供「更多」菜单与始终可用的启动/进入按钮；停止仅在菜单中二次确认。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun VmListPage(
    useBlur: Boolean,
    sharedBackdrop: LayerBackdrop? = null,
    title: String,
    outerPadding: PaddingValues = PaddingValues(),
    /** 加号在主壳里：本页把"该收起多少"交回去，按钮显隐仍由主壳管。 */
    onFabOffset: (Dp) -> Unit = {},
) {
    val navigator = LocalNavigator.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val appState = LocalAppState.current
    val devices by appState.devices.collectAsStateWithLifecycle()
    val preferences = rememberAppPreferences()
    val order by preferences.vmListOrder.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    val projection = remember { VmListProjection() }
    val searchProjection = remember { VmListProjection() }
    val listState = rememberLazyListState()
    val searchListState = rememberLazyListState()
    val fab = rememberScrollAwareFab(listState, outerPadding.calculateBottomPadding())
    LaunchedEffect(fab.offset.value) { onFabOffset(fab.offset.value) }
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

    var renameTarget by remember { mutableStateOf<VmDevice?>(null) }
    var stopTarget by remember { mutableStateOf<VmDevice?>(null) }
    val topAppBarState = rememberTopAppBarState()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(topAppBarState)
    val backdrop = sharedBackdrop ?: rememberMaterial3BlurBackdrop(useBlur)
    // 进二级页之前先把搜索收掉，否则返回栈里留着一个搜索态，用户按返回会回到"搜索页面"。
    val openVm = { id: String ->
        query = ""
        searching = false
        navigator.push(Route.VmManage(id))
    }
    LaunchedEffect(query) { searchListState.scrollToItem(0) }
    val deviceRow: @Composable (Modifier, VmDevice, () -> Unit) -> Unit = { modifier, device, onClick ->
        val runtime = runtimes[device.id] ?: VmRuntime()
        VmCard(
            modifier = modifier,
            device = device,
            runtime = runtime,
            romTitle = appState.exactRomOf(device)?.title,
            onClick = onClick,
            onRename = { renameTarget = device },
            onManage = { openVm(device.id) },
            onLaunch = { VmActions.launch(context, appState, device, runtime) },
            onStop = { stopTarget = device },
            onBackup = { backup.dispatch(me.kanadex.geometryos.backup.BackupAction.Capture(device.id)) },
        )
    }
    val notice: @Composable (String, String?) -> Unit = { heading, summary ->
        ElevatedCard(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceBright),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(heading, style = MaterialTheme.typography.titleMedium)
                if (summary != null) Text(
                    summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    val cards: LazyListScope.() -> Unit = {
        val rows = snapshot?.takeIf { devicesLoaded }
        if (rows == null) {
            item(key = "loading") {
                io.a10vm.ui.page.main.widget.setting.PageLoadingIndicator("正在读取虚拟机…", Modifier.fillParentMaxSize())
            }
        } else if (rows.rows.isEmpty()) {
            item(key = "empty") { notice("还没有虚拟机", "点右下角的加号，选一个 ROM 建一台") }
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
                io.a10vm.ui.page.main.widget.setting.PageLoadingIndicator("正在筛选虚拟机…", Modifier.fillParentMaxSize())
            }
        } else if (rows.rows.isEmpty()) {
            item(key = "search-empty") {
                notice(if (query.isBlank()) "输入名称开始搜索" else "没有匹配的虚拟机", null)
            }
        }
        items(rows?.rows.orEmpty(), key = { it.id }, contentType = { "vm" }) { device ->
            deviceRow(Modifier.animateItem(), device) { openVm(device.id) }
        }
    }
    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            // 顶栏与搜索框共用一块表面：模糊与底色都挂在这一列的容器上，AppBar 自己保持透明，
            // 否则顶部会分成两块，搜索框落在顶栏表面之外。
            Column(
                modifier = Modifier
                    .verseBoxMaterial3BlurEffect(backdrop)
                    .background(backdrop.getMaterial3AppBarColor()),
            ) {
                LargeFlexibleTopAppBar(
                    windowInsets = TopAppBarDefaults.windowInsets.add(WindowInsets(left = 12.dp)),
                    title = { Text(title) },
                    actions = { VmOrderMenu(order, preferences::setVmListOrder) },
                    scrollBehavior = scrollBehavior,
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        scrolledContainerColor = Color.Transparent,
                    ),
                )
                VmSearchBarHost(
                    query = query,
                    onQueryChange = { query = it },
                    expanded = searching,
                    onExpandedChange = { searching = it },
                    modifier = Modifier.fillMaxWidth(),
                ) { bottomPadding ->
                    // 展开层是对话框，底部安全区（含输入法）由这里补给列表，否则最后一条会被键盘压住。
                    LazyColumn(
                        state = searchListState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp + bottomPadding),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        content = searchCards,
                    )
                }
            }
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .then(backdrop?.let { Modifier.layerBackdrop(it) } ?: Modifier)
                .nestedScroll(fab.connection),
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding(),
                bottom = outerPadding.calculateBottomPadding() + 88.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = cards,
        )
    }

    stopTarget?.let { device ->
        AlertDialog(
            onDismissRequest = { stopTarget = null },
            title = { Text("停止 " + device.name + "？") },
            text = { Text("将结束这台虚拟机的当前运行。") },
            confirmButton = {
                TextButton(onClick = {
                    stopTarget = null
                    appState.stop(device.id)
                }) { Text("停止", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { stopTarget = null }) { Text("取消") } },
        )
    }

    renameTarget?.let { device ->
        RenameDialog(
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
 * 上部标题（粗体）/ 副标题 / 运行详情 → 细线 → 下部状态胶囊 + 更多菜单 + 启动按钮。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun VmOrderMenu(order: VmListOrder, onChange: (VmListOrder) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val directions = VmListOrder.Direction.entries
    val fields = VmListOrder.Field.entries
    Box {
        IconButton(onClick = { open = true }) { Icon(AppIcons.Filter, contentDescription = "虚拟机排序") }
        DropdownMenuPopup(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuGroup(shapes = MenuDefaults.groupShape(index = 0, count = 2)) {
                directions.forEachIndexed { index, direction ->
                    SelectableDropdownMenuItem(
                        selected = direction == order.direction,
                        onClick = {
                            onChange(order.copy(direction = direction))
                            open = false
                        },
                        text = { Text(direction.label) },
                        shapes = MenuDefaults.itemShape(index = index, count = directions.size),
                    )
                }
            }
            Spacer(Modifier.height(MenuDefaults.GroupSpacing))
            DropdownMenuGroup(shapes = MenuDefaults.groupShape(index = 1, count = 2)) {
                fields.forEachIndexed { index, field ->
                    SelectableDropdownMenuItem(
                        selected = field == order.field,
                        onClick = {
                            onChange(order.copy(field = field))
                            open = false
                        },
                        text = { Text(field.label) },
                        shapes = MenuDefaults.itemShape(index = index, count = fields.size),
                    )
                }
            }
        }
    }
}

@Composable
private fun VmCard(
    modifier: Modifier,
    device: VmDevice,
    runtime: VmRuntime,
    romTitle: String?,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onManage: () -> Unit,
    onLaunch: () -> Unit,
    onStop: () -> Unit,
    onBackup: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    ElevatedCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .vmBootingFx(active = runtime.busy && !runtime.running),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceBright),
        onClick = onClick,
    ) {
        // 上部：标题（粗体）+ 副标题 + 运行详情
        Column(
            modifier = Modifier.padding(vertical = 16.dp, horizontal = 24.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(device.name, style = MaterialTheme.typography.titleMediumEmphasized)
            Text(
                text = buildString {
                    append(VmActions.deviceSubtitle(device, romTitle))
                    if (device.legacy) append("，已有数据")
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val preview = remember(runtime.detail) { VmErrorTextPolicy.preview(runtime.detail) }
            if (preview.text.isNotBlank()) {
                Text(
                    text = preview.text,
                    maxLines = preview.maxLines,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        HorizontalDivider(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            color = MaterialTheme.colorScheme.outline,
        )
        // 下部：状态胶囊 + 更多菜单 + 启动按钮
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatePill(runtime = runtime)
            Spacer(modifier = Modifier.weight(1f))

            // 菜单以这张卡的「更多」按钮为锚点（Box 包住按钮 + popup，与记录页筛选一致）
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(AppIcons.MoreVert, contentDescription = "更多")
                }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    DropdownMenuItem(
                        text = { Text("管理") },
                        onClick = {
                            menuExpanded = false
                            onManage()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("重命名") },
                        onClick = {
                            menuExpanded = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(text = { Text("备份虚拟机") }, onClick = {
                        menuExpanded = false
                        onBackup()
                    })
                    if (VmActions.canStop(runtime)) {
                        DropdownMenuItem(
                            text = { Text("停止虚拟机", color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                menuExpanded = false
                                onStop()
                            },
                        )
                    }
                }
            }
            Button(onClick = onLaunch) {
                Icon(
                    modifier = Modifier.size(20.dp),
                    imageVector = AppIcons.Play,
                    contentDescription = null,
                )
                Text(VmActions.launchLabel(runtime))
            }
        }
    }
}

/** 状态胶囊：复用记录页的 [CapsuleTag]，运行中/正在准备/异常用彩色，可启动用中性色。 */
@Composable
private fun StatePill(runtime: VmRuntime) {
    val tone = VmActions.tone(runtime)
    val color = when (tone) {
        VmActions.Tone.Error -> MaterialTheme.colorScheme.error
        VmActions.Tone.Active -> MaterialTheme.colorScheme.primary
        VmActions.Tone.Busy -> MaterialTheme.colorScheme.tertiary
        VmActions.Tone.Idle -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    CapsuleTag(
        text = VmActions.stateLabel(runtime),
        containerColor = color.copy(alpha = 0.15f),
        contentColor = color,
    )
}

@Composable
internal fun RenameDialog(
    device: VmDevice,
    onDismiss: () -> Unit,
    onConfirm: (String) -> RenameResult,
) {
    var name by remember(device.id) { mutableStateOf(device.name) }
    var error by remember(device.id) { mutableStateOf<String?>(null) }
    MaterialNameDialog(
        title = "重命名虚拟机", label = "名称", value = name, error = error,
        onValueChange = { name = it; error = null }, onDismiss = onDismiss,
        onConfirm = {
            if (!VmActions.canSubmit(name)) {
                error = "名字不能为空，且最长 " + VmRegistry.MAX_NAME_LENGTH + " 个字"
            } else {
                val result = onConfirm(name)
                if (result !is RenameResult.Renamed) error = VmActions.renameMessage(result)
            }
        },
    )
}

@Composable
internal fun MaterialNameDialog(
    title: String, label: String, value: String, error: String?,
    onValueChange: (String) -> Unit, onDismiss: () -> Unit, onConfirm: () -> Unit,
    enabled: Boolean = true,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = value,
                    onValueChange = onValueChange,
                    enabled = enabled,
                    singleLine = true,
                    trailingIcon = trailingIcon,
                    label = { Text(label) },
                )
                if (error != null) {
                    Text(
                        text = error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = enabled,
                onClick = onConfirm,
            ) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = enabled) { Text("取消") }
        },
    )
}
