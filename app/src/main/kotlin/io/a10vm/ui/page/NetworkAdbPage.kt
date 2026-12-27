// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.page

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextDecoration
import androidx.activity.compose.LocalActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.a10vm.ui.icons.AppIcons
import io.a10vm.ui.navigation.LocalNavigator
import io.a10vm.ui.navigation.Route
import io.a10vm.ui.navigation.rememberVmNetwork
import io.a10vm.ui.page.main.vm.MaterialNameDialog
import io.a10vm.ui.page.main.widget.menu.GroupedDropdownMenuPopup
import io.a10vm.ui.page.main.widget.setting.*
import io.a10vm.ui.page.miuix.vm.MiuixNameDialog
import io.a10vm.ui.page.miuix.widgets.*
import io.a10vm.ui.theme.bottomShape
import io.a10vm.ui.theme.getMaterial3AppBarColor
import io.a10vm.ui.theme.middleShape
import io.a10vm.ui.theme.rememberMaterial3BlurBackdrop
import io.a10vm.ui.theme.singleShape
import io.a10vm.ui.theme.topShape
import io.a10vm.ui.theme.verseBoxMaterial3BlurEffect
import kotlinx.coroutines.launch
import me.kanadex.geometryos.network.AdbPanel
import me.kanadex.geometryos.network.AdbPeer
import me.kanadex.geometryos.network.AdbPermission
import me.kanadex.geometryos.network.ComputerGroup
import me.kanadex.geometryos.network.ComputerRow
import me.kanadex.geometryos.prompts.VmPrompts
import me.kanadex.geometryos.network.NetworkAdbViewModel
import me.kanadex.geometryos.shared.vmsettings.VmSettingDispatcher.ADB_TITLE
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.CardDefaults as MiCardDefaults
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.basic.Card as MiCard
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon as MiIcon
import top.yukonga.miuix.kmp.basic.IconButton as MiIconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.preference.WindowSpinnerPreference
import top.yukonga.miuix.kmp.window.WindowListPopup

/*
 * 两套组件共用实例状态，弹窗只持有一次传输的标识。
 * 断线时撤销弹窗，避免把授权交给同地址重连的客户端。
 */
@Composable
internal fun NetworkAdbPage(id: String, miuix: Boolean, useBlur: Boolean) {
    val model = rememberVmNetwork(id)
    val panel by model.panel.collectAsStateWithLifecycle()
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var lanPrompt by remember(model) { mutableStateOf(false) }
    var selection by remember(model) { mutableStateOf<String?>(null) }
    val navigator = LocalNavigator.current
    val copy: () -> Unit = {
        panel.command?.let { command ->
            scope.launch { clipboard.setClipEntry(android.content.ClipData.newPlainText(ADB_TITLE, command).toClipEntry()) }
        }
    }
    val selectScope: (Int) -> Unit = {
        if (it == 0) model.scope(false) else lanPrompt = true
    }
    val selectPeer: (AdbPeer) -> Unit = { selection = it.id }
    val activity = LocalActivity.current
    val details: (String) -> Unit = { navigator.push(Route.AdbComputer(id, it)) }
    DisposableEffect(model) {
        onDispose {
            if (activity?.isChangingConfigurations != true && Route.NetworkAdb(id) !in navigator.backStack)
                model.leave()
        }
    }
    if (miuix) {
        MiuixNetwork(panel, model, useBlur, selectScope, selectPeer, details, copy)
    } else {
        MaterialNetwork(panel, model, useBlur, selectScope, selectPeer, details, copy)
    }
    if (lanPrompt) SettingsConfirm(miuix, "允许局域网连接？", AdbPanel.LAN_WARNING, "允许", "取消",
        { lanPrompt = false; model.scope(true) }, { lanPrompt = false })
    panel.connection.peers.firstOrNull { it.id == selection && it.online }?.let { peer ->
        SettingsConfirm(miuix, "断开设备？", "${peer.address}\nSHA-256\n${peer.fingerprint}", "断开", "取消",
            { selection = null; model.disconnect(peer) }, { selection = null })
    }
}

@Composable
internal fun SettingsConfirm(
    miuix: Boolean, title: String, message: String, confirm: String, dismiss: String,
    accept: () -> Unit, cancel: () -> Unit,
) {
    if (miuix) MiuixConfirmDialog(true, title, message, confirm, accept, cancel, dismiss)
    else AlertDialog(
        onDismissRequest = cancel,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = accept) { Text(confirm) } },
        dismissButton = { TextButton(onClick = cancel) { Text(dismiss) } },
    )
}

@Composable
private fun MiuixNetwork(
    panel: AdbPanel, model: NetworkAdbViewModel, useBlur: Boolean,
    selectScope: (Int) -> Unit, selectPeer: (AdbPeer) -> Unit, selectKey: (String) -> Unit, copy: () -> Unit,
) {
    val state = panel.connection
    MiuixSettingsScaffold(
        title = ADB_TITLE, enableBlur = useBlur, showBackButton = true, imePadding = true,
        topBarActions = { NotificationMenu(miuix = true) },
    ) {
        if (!state.loaded) {
            item { MiuixPageLoading("正在读取设置…", Modifier.fillParentMaxSize()) }
            return@MiuixSettingsScaffold
        }
        miuixSection {
            MiuixSwitchWidget(title = ADB_TITLE, description = state.status, checked = state.config.enabled,
                enabled = panel.canToggle, onCheckedChange = model::toggle)
            WindowSpinnerPreference(title = "监听范围", items = AdbPanel.scopes.map { DropdownItem(title = it) },
                selectedIndex = panel.scopeIndex, onSelectedIndexChange = selectScope)
            WindowSpinnerPreference(title = "端口模式", items = AdbPanel.modes.map { DropdownItem(title = it) },
                selectedIndex = panel.mode, onSelectedIndexChange = model::mode)
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                MiuixHintTextField(panel.port, model::edit, "端口号", Modifier.weight(1f),
                    textDecoration = if (panel.invalid) TextDecoration.LineThrough else null)
                MiIconButton(onClick = { model.step(-1) }, enabled = panel.canDecrease) {
                    MiIcon(Icons.Rounded.Remove, "减小端口号")
                }
                MiIconButton(onClick = { model.step(1) }, enabled = panel.canIncrease) {
                    MiIcon(AppIcons.Add, "增大端口号")
                }
            }
        }
        miuixSection {
            BasicComponent(title = "获取空闲端口", enabled = !state.busy, onClick = model::allocate)
            panel.failure?.let {
                BasicComponent(title = it, summary = "点击重试", onClick = model::retry)
            }
            state.notice?.let { BasicComponent(title = it) }
            BasicComponent(title = "本机 IP", summary = panel.address)
            panel.command?.let { BasicComponent(title = "复制连接命令", summary = it, onClick = copy) }
        }
        computers(panel, model, true, selectPeer, selectKey)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MaterialSettingsScaffold(
    title: String, useBlur: Boolean, actions: @Composable RowScope.() -> Unit = {},
    imePadding: Boolean = false,
    content: LazyListScope.() -> Unit,
) {
    val navigator = LocalNavigator.current
    val behavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val backdrop = rememberMaterial3BlurBackdrop(useBlur)
    Scaffold(
        modifier = Modifier.fillMaxSize().then(if (imePadding) Modifier.imePadding() else Modifier)
            .nestedScroll(behavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            LargeFlexibleTopAppBar(
                modifier = Modifier.verseBoxMaterial3BlurEffect(backdrop),
                windowInsets = TopAppBarDefaults.windowInsets.add(WindowInsets(left = 12.dp)),
                title = { Text(title) },
                navigationIcon = { ExpressiveBackButton { navigator.pop() } },
                actions = actions,
                scrollBehavior = behavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = backdrop.getMaterial3AppBarColor(),
                    scrolledContainerColor = backdrop.getMaterial3AppBarColor(),
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                ),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().then(backdrop?.let { Modifier.layerBackdrop(it) } ?: Modifier),
            contentPadding = padding + PaddingValues(bottom = 16.dp),
            content = content,
        )
    }
}

@Composable
private fun MaterialNetwork(
    panel: AdbPanel, model: NetworkAdbViewModel, useBlur: Boolean,
    selectScope: (Int) -> Unit, selectPeer: (AdbPeer) -> Unit, selectKey: (String) -> Unit, copy: () -> Unit,
) {
    val state = panel.connection
    MaterialSettingsScaffold(ADB_TITLE, useBlur, actions = { NotificationMenu(miuix = false) }, imePadding = true) {
            if (!state.loaded) {
                item { PageLoadingIndicator("正在读取设置…", Modifier.fillParentMaxSize()) }
                return@MaterialSettingsScaffold
            }
            item {
                SegmentedColumn(title = "调试") {
                    item {
                        SwitchWidget(iconPlaceholder = false, title = ADB_TITLE, description = state.status,
                            checked = state.config.enabled, onCheckedChange = model::toggle, enabled = panel.canToggle)
                    }
                    item { MaterialSettingChoice("监听范围", AdbPanel.scopes, panel.scopeIndex, selectScope) }
                    item { MaterialSettingChoice("端口模式", AdbPanel.modes, panel.mode, model::mode) }
                    item {
                        BaseItemContainer {
                            OutlinedTextField(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp, horizontal = 16.dp),
                                value = panel.port, onValueChange = model::edit, singleLine = true,
                                label = { Text("端口号") },
                                textStyle = LocalTextStyle.current.copy(
                                    textDecoration = if (panel.invalid) TextDecoration.LineThrough else null,
                                ),
                                trailingIcon = {
                                    Row {
                                        IconButton(onClick = { model.step(-1) }, enabled = panel.canDecrease) {
                                            Icon(Icons.Rounded.Remove, "减小端口号")
                                        }
                                        IconButton(onClick = { model.step(1) }, enabled = panel.canIncrease) {
                                            Icon(AppIcons.Add, "增大端口号")
                                        }
                                    }
                                },
                            )
                        }
                    }
                    item { BaseWidget(title = "获取空闲端口", iconPlaceholder = false,
                        enabled = !state.busy, onClick = model::allocate) }
                    panel.failure?.let { reason ->
                        item { BaseWidget(title = reason, iconPlaceholder = false, isError = true,
                            description = "点击重试", onClick = model::retry) }
                    }
                    state.notice?.let { note -> item { BaseWidget(title = note, iconPlaceholder = false) } }
                    item { BaseWidget(title = "本机 IP", description = panel.address, iconPlaceholder = false) }
                    panel.command?.let { command ->
                        item { BaseWidget(title = "复制连接命令", description = command,
                            iconPlaceholder = false, onClick = copy) }
                    }
                }
            }
            computers(panel, model, false, selectPeer, selectKey)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun LazyListScope.computers(
    panel: AdbPanel, model: NetworkAdbViewModel, miuix: Boolean,
    disconnect: (AdbPeer) -> Unit, details: (String) -> Unit,
) {
    val list = panel.computers
    for ((group, rows) in list.sections) {
        val title = if (group == ComputerGroup.ACTIVE && rows.none { it.live != null }) "正在连接" else group.title
        item(key = "header/$group") {
            Row(Modifier.fillMaxWidth().animateItem().padding(end = 28.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    if (miuix) SmallTitle(title)
                    else Text(title, style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 32.dp, top = 16.dp, bottom = 12.dp))
                }
                if (group == ComputerGroup.AVAILABLE && list.listening) {
                    if (miuix) InfiniteProgressIndicator(modifier = Modifier.size(20.dp))
                    else LoadingIndicator(modifier = Modifier.size(24.dp))
                }
            }
        }
        if (rows.isEmpty()) item(key = "no-requests") {
            if (miuix) MiCard(Modifier.animateItem().miuixCardInset()) { BasicComponent(title = list.empty) }
            else SegmentedColumn { item { BaseWidget(title = list.empty, iconPlaceholder = false) } }
        }
        itemsIndexed(rows, key = { _, row -> "computer/${row.fingerprint}" }) { index, row ->
            val open = { details(row.fingerprint) }
            val tap: (() -> Unit)? = when {
                row.live != null -> { { disconnect(row.live) } }
                row.pending != null -> { { model.reopen(row.pending) } }
                row.group == ComputerGroup.SAVED || row.group == ComputerGroup.TRUSTED ->
                    { { model.request(row.fingerprint) } }
                else -> null
            }
            ComputerCard(row, miuix, index, rows.lastIndex, tap, open)
        }
    }
    list.error?.let { message ->
        item(key = "discovery-error") {
            if (miuix) MiCard(Modifier.animateItem().miuixCardInset()) { BasicComponent(title = message) }
            else SegmentedColumn { item { BaseWidget(title = message, iconPlaceholder = false, isError = true) } }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun NotificationMenu(miuix: Boolean) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    val channels = remember {
        listOf("授权请求通知" to VmPrompts.DEBUG_CHANNEL, "审计提醒通知" to VmPrompts.AUDIT_CHANNEL)
    }
    val dismiss = { expanded = false }
    val open: (String) -> Unit = { channel ->
        dismiss()
        runCatching { context.startActivity(VmPrompts.channelSettings(context, channel)) }
            .recoverCatching {
                context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName))
            }.onFailure {
                android.widget.Toast.makeText(context, "无法打开通知设置", android.widget.Toast.LENGTH_SHORT).show()
            }
    }
    Box {
        if (miuix) {
            MiIconButton(onClick = { expanded = true }, holdDownState = expanded) {
                MiIcon(AppIcons.MoreVert, "通知设置")
            }
            WindowListPopup(show = expanded, alignment = PopupPositionProvider.Align.End, onDismissRequest = dismiss) {
                ListPopupColumn {
                    for ((label, channel) in channels) {
                        BasicComponent(title = label, onClick = { open(channel) })
                    }
                }
            }
        } else {
            IconButton(onClick = { expanded = true }) { Icon(AppIcons.MoreVert, "通知设置") }
            GroupedDropdownMenuPopup(expanded, dismiss, listOf(channels.size)) { _, index, shapes, dismissItem ->
                val (label, channel) = channels[index]
                SelectableDropdownMenuItem(
                    selected = false, text = { Text(label) }, shapes = shapes,
                    onClick = { dismissItem(); open(channel) },
                )
            }
        }
    }
}

@Composable
private fun Modifier.connectingLight(active: Boolean, color: Color): Modifier {
    if (!active) return this
    val progress = rememberInfiniteTransition(label = "连接").animateFloat(
        initialValue = -0.5f, targetValue = 1.5f,
        animationSpec = infiniteRepeatable(tween(1350, easing = LinearEasing)), label = "连接进度",
    )
    return drawWithContent {
        drawContent()
        val center = size.width * progress.value
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, color.copy(alpha = 0.13f), Color.Transparent),
            center - size.width * 0.5f, center + size.width * 0.5f))
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LazyItemScope.ComputerCard(
    row: ComputerRow, miuix: Boolean, index: Int, lastIndex: Int, tap: (() -> Unit)?, open: () -> Unit,
) {
    val online = row.live != null
    val accent = if (miuix) MiuixTheme.colorScheme.primary else MaterialTheme.colorScheme.primary
    val neutral = if (miuix) MiuixTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceBright
    val onAccent = if (miuix) MiuixTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onPrimary
    val text = if (miuix) MiuixTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface
    val color by animateColorAsState(if (online) accent else neutral, tween(220), label = "连接底色")
    val ink by animateColorAsState(if (online) onAccent else text, tween(220), label = "连接文字")
    val secondary = ink.copy(alpha = 0.72f)
    val placement = Modifier.animateItem(fadeInSpec = tween(180), placementSpec = tween(300), fadeOutSpec = tween(180))
    if (miuix) {
        val margin = BasicComponentDefaults.InsideMargin
        MiCard(placement.miuixCardInset(), colors = MiCardDefaults.defaultColors(color = color)) {
            Crossfade(row.status, Modifier.connectingLight(row.busy, accent), tween(180), label = "设备状态") { status ->
                BasicComponent(
                    title = row.name, summary = status, onClick = tap,
                    insideMargin = PaddingValues(start = 16.dp, end = 6.dp,
                        top = margin.calculateTopPadding(), bottom = margin.calculateBottomPadding()),
                    titleColor = BasicComponentDefaults.titleColor(color = ink),
                    summaryColor = BasicComponentDefaults.summaryColor(color = secondary),
                    startAction = { MiIcon(Icons.Rounded.Computer, null, Modifier.padding(end = 14.dp), tint = ink) },
                    endActions = { ComputerActions(row, miuix, ink, open) },
                )
            }
        }
    } else {
        val shape = when {
            lastIndex == 0 -> singleShape
            index == 0 -> topShape
            index == lastIndex -> bottomShape
            else -> middleShape
        }
        Card(placement.fillMaxWidth().padding(horizontal = 16.dp).padding(top = if (index == 0) 0.dp else 2.dp),
            shape = shape,
            colors = CardDefaults.cardColors(containerColor = color)) {
            ListItem(
                modifier = Modifier.fillMaxWidth().connectingLight(row.busy, accent)
                    .then(if (tap == null) Modifier else Modifier.clickable(onClick = tap)),
                colors = ListItemDefaults.colors(containerColor = Color.Transparent,
                    contentColor = ink, leadingContentColor = ink, supportingContentColor = secondary),
                leadingContent = { Icon(Icons.Rounded.Computer, null) },
                content = { Text(row.name) },
                supportingContent = { Crossfade(row.status, animationSpec = tween(180)) { Text(it) } },
                trailingContent = { ComputerActions(row, miuix, ink, open) },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ComputerActions(row: ComputerRow, miuix: Boolean, ink: Color, open: () -> Unit) {
    val arrow = Icons.AutoMirrored.Rounded.KeyboardArrowRight
    val more = "管理${row.name}"
    val trusted = row.permission == AdbPermission.ALWAYS
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (miuix) 2.dp else 12.dp),
    ) {
        if (miuix) {
            if (trusted) MiIcon(Icons.Rounded.Lock, "始终允许", Modifier.size(14.dp), tint = ink.copy(alpha = 0.56f))
            val opacity by animateFloatAsState(if (row.live != null) 0.18f else 0.06f, tween(220), label = "详情按钮底色")
            MiIconButton(onClick = open, modifier = Modifier.size(48.dp)) {
                MiIcon(arrow, more, Modifier.size(26.dp).background(ink.copy(alpha = opacity), CircleShape).padding(3.dp), tint = ink)
            }
        } else {
            if (trusted) Icon(Icons.Rounded.Lock, "始终允许", Modifier.size(16.dp), tint = ink.copy(alpha = 0.72f))
            FilledTonalIconButton(onClick = open, modifier = Modifier.size(IconButtonDefaults.mediumContainerSize())) {
                Icon(arrow, more, Modifier.size(IconButtonDefaults.mediumIconSize))
            }
        }
    }
}

@Composable
internal fun AdbComputerPage(id: String, fingerprint: String, miuix: Boolean, useBlur: Boolean) {
    val model = rememberVmNetwork(id)
    val panel by model.panel.collectAsStateWithLifecycle()
    val row = panel.computers.rows[fingerprint]
    val watch = remember(panel.connection.endpoint, fingerprint) { model.watcher(fingerprint) }
    val navigator = LocalNavigator.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var action by rememberSaveable(id, fingerprint) { mutableStateOf<ComputerAction?>(null) }
    var disconnect by remember(fingerprint) { mutableStateOf<String?>(null) }
    val copy: (String) -> Unit = { value ->
        scope.launch { clipboard.setClipEntry(android.content.ClipData.newPlainText(ADB_TITLE, value).toClipEntry()) }
    }
    val content: LazyListScope.() -> Unit = {
        if (!panel.connection.loaded) {
            item {
                if (miuix) MiuixPageLoading("正在读取设备…", Modifier.fillParentMaxSize())
                else PageLoadingIndicator("正在读取设备…", Modifier.fillParentMaxSize())
            }
        } else if (row == null) {
            computerSection(miuix, "设备信息", listOf(ComputerItem("设备已移除", "返回列表") { navigator.pop() }))
        } else {
            val saved = row.saved
            computerSection(miuix, "设备信息", buildList {
                add(ComputerItem(row.name, row.status))
                if (saved != null) add(ComputerItem("备注", saved.alias.ifEmpty { "未设置" }) {
                    action = ComputerAction.RENAME
                })
                saved?.host?.takeIf { it.isNotBlank() }?.let { add(ComputerItem("电脑主机名", it)) }
                if (row.address.isNotEmpty()) add(ComputerItem("最近来源地址", row.address))
                row.lastConnection?.let { add(ComputerItem("上次连接", it)) }
                add(ComputerItem("SHA-256 指纹", fingerprint) { copy(fingerprint) })
            })
            if (saved != null) {
                computerSection(miuix, "授权管理", buildList {
                    when (saved.permission) {
                        AdbPermission.ALWAYS -> add(ComputerItem("撤销始终允许") { action = ComputerAction.REVOKE })
                        AdbPermission.DENY -> add(ComputerItem("解除拒绝") { action = ComputerAction.UNBLOCK })
                        AdbPermission.ASK -> if (saved.lastConnected > 0)
                            add(ComputerItem("始终允许") { action = ComputerAction.TRUST })
                    }
                    if (saved.permission != AdbPermission.DENY)
                        add(ComputerItem("拒绝这台计算机", danger = true) { action = ComputerAction.BLOCK })
                    add(ComputerItem("忘记此设备", danger = true) { action = ComputerAction.FORGET })
                })
                if (saved.permission != AdbPermission.DENY) {
                    computerSection(miuix, "连接", buildList {
                        panel.command?.let { add(ComputerItem("复制连接命令", it) { copy(it) }) }
                        if (watch != null) {
                            add(ComputerItem("复制电脑端重连命令", "在电脑的 VerseBox 源码目录运行，保持工具开启") { copy(watch) })
                        } else add(ComputerItem("电脑端重连", "需要开启局域网监听"))
                        for (peer in row.connections.filter { it.online })
                            add(ComputerItem("断开连接", peer.address, true) { disconnect = peer.id })
                    })
                }
            }
        }
    }
    if (miuix) MiuixSettingsScaffold(title = "计算机详情", enableBlur = useBlur, showBackButton = true,
        content = content)
    else MaterialSettingsScaffold("计算机详情", useBlur, content = content)
    row?.connections?.firstOrNull { it.id == disconnect && it.online }?.let { peer ->
        SettingsConfirm(miuix, "断开连接？", peer.address, "断开", "取消",
            { disconnect = null; model.disconnect(peer) }, { disconnect = null })
    }
    val selected = action ?: return
    val saved = row?.saved ?: return
    val close = { action = null }
    if (selected == ComputerAction.RENAME) {
        var alias by rememberSaveable(id, fingerprint) { mutableStateOf(saved.alias) }
        var error by rememberSaveable(id, fingerprint) { mutableStateOf<String?>(null) }
        var saving by remember(id, fingerprint) { mutableStateOf(false) }
        val editor = rememberCoroutineScope()
        val edit: (String) -> Unit = { alias = it; error = null }
        val dismiss = { if (!saving) close() }
        val save: () -> Unit = {
            if (!saving) {
                saving = true
                editor.launch {
                    error = model.rename(fingerprint, alias)
                    saving = false
                    if (error == null) close()
                }
            }
        }
        if (miuix) MiuixNameDialog(selected.title, "备注", alias, error, edit, dismiss, save, enabled = !saving)
        else MaterialNameDialog(selected.title, "备注", alias, error, edit, dismiss, save, enabled = !saving)
    } else SettingsConfirm(miuix, selected.title, "${row.name}\n${selected.description}\n\nSHA-256\n$fingerprint",
        selected.confirm, "取消", {
            close()
            model.permission(fingerprint, selected.permission)
            if (selected == ComputerAction.FORGET) navigator.pop()
        }, close)
}

private enum class ComputerAction(
    val title: String, val description: String, val confirm: String, val permission: AdbPermission?,
) {
    RENAME("修改备注", "", "保存", null),
    TRUST("始终允许调试？", "此密钥以后连接本实例时将自动授权。", "允许", AdbPermission.ALWAYS),
    REVOKE("撤销始终允许？", "断开当前连接，下次连接时重新询问。", "撤销", AdbPermission.ASK),
    BLOCK("拒绝这台计算机？", "断开本实例的所有相关连接，解除拒绝前不再询问。", "拒绝", AdbPermission.DENY),
    UNBLOCK("解除拒绝？", "下次连接时重新询问。", "解除", AdbPermission.ASK),
    FORGET("忘记此设备？", "断开连接并移除本实例的授权和拒绝记录。", "忘记", null),
}

private class ComputerItem(
    val title: String, val summary: String? = null, val danger: Boolean = false, val tap: (() -> Unit)? = null,
)

private fun LazyListScope.computerSection(miuix: Boolean, title: String, entries: List<ComputerItem>) {
    if (miuix) miuixSection(title) {
        for (entry in entries) BasicComponent(title = entry.title, summary = entry.summary, onClick = entry.tap,
            titleColor = BasicComponentDefaults.titleColor(color = if (entry.danger) MiuixTheme.colorScheme.error
                else MiuixTheme.colorScheme.onSurface))
    } else item {
        SegmentedColumn(title = title) {
            entries.forEach { entry ->
                item { BaseWidget(title = entry.title, description = entry.summary, isError = entry.danger,
                    iconPlaceholder = false, onClick = entry.tap) }
            }
        }
    }
}

@Composable
internal fun MaterialSettingChoice(title: String, choices: List<String>, selected: Int, change: (Int) -> Unit) {
    var show by remember { mutableStateOf(false) }
    BaseWidget(title = title, description = choices[selected], iconPlaceholder = false, onClick = { show = true })
    if (show) AlertDialog(
        title = { Text(title) },
        onDismissRequest = { show = false },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                choices.forEachIndexed { index, label ->
                    val select = { show = false; change(index) }
                    Row(Modifier.fillMaxWidth().clickable(onClick = select).padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = selected == index, onClick = select)
                        Spacer(Modifier.width(8.dp))
                        Text(label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { show = false }) { Text("关闭") } },
    )
}
