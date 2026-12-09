// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.file

import android.os.Build
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.SmallExtendedFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.a10vm.ui.icons.AppIcons
import io.a10vm.ui.icons.AppMiuixIcons
import io.a10vm.ui.library.FloatingBottomBarMode
import io.a10vm.ui.library.floatingBarSurface
import io.a10vm.ui.page.main.widget.setting.ExpressiveBackButton
import io.a10vm.ui.page.main.widget.setting.rememberScrollAwareFab
import io.a10vm.ui.page.main.widget.setting.PageLoadingIndicator
import io.a10vm.ui.page.miuix.widgets.MiuixConfirmDialog
import io.a10vm.ui.page.miuix.widgets.MiuixNoticeDialog
import io.a10vm.ui.page.miuix.widgets.MiuixPageLoading
import io.a10vm.ui.page.miuix.widgets.MiuixSettingsScaffold
import io.a10vm.ui.page.miuix.widgets.miuixCardInset
import io.a10vm.ui.page.miuix.widgets.miuixSection
import io.a10vm.ui.theme.rememberMaterial3BlurBackdrop
import io.a10vm.ui.theme.rememberMiuixBlurBackdrop
import io.a10vm.ui.theme.verseBoxMaterial3BlurEffect
import io.a10vm.ui.theme.getMaterial3AppBarColor
import io.a10vm.ui.util.formatSize
import kotlinx.coroutines.launch
import me.kanadex.geometryos.file.ConfirmOutcome
import me.kanadex.geometryos.file.FolderNameCheck
import me.kanadex.geometryos.file.GuestFileSelection
import me.kanadex.geometryos.file.GuestFolderNamePolicy
import me.kanadex.geometryos.file.GuestPickerRequest
import me.kanadex.geometryos.file.GuestPickerTargets
import me.kanadex.geometryos.file.GuestPickerText
import me.kanadex.geometryos.file.SelectableKind
import me.kanadex.geometryos.transfer.GuestDirectory
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Card as MiuixCard
import top.yukonga.miuix.kmp.basic.FloatingActionButton as MiuixFloatingActionButton
import top.yukonga.miuix.kmp.basic.Icon as MiuixIcon
import top.yukonga.miuix.kmp.basic.IconButton as MiuixIconButton
import top.yukonga.miuix.kmp.basic.NavigationBar as MiuixNavigationBar
import top.yukonga.miuix.kmp.basic.Text as MiuixText
import top.yukonga.miuix.kmp.basic.TextField as MiuixTextField
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.window.WindowDialog

// 内建文件选择器：两套主题共用同一份状态机与同一套判定（me.kanadex.geometryos.file），
// 页面只负责画列表、面包屑与底栏，并在确认时把选择交给槽位。
// 列表底部要为两种东西让位：底栏，以及右下角的"新建文件夹"按钮；两套主题的按钮数量不同。

/** 底部选择栏的高度，悬浮按钮收起时要以它为准。 */
private val PickerBarHeight = 64.dp

/** 文件夹选中态与未选中态的交叉淡入淡出时长。 */
private const val FolderSelectionMillis = 180

/** Miuix：底栏 + 单个悬浮按钮，与虚拟机列表的 88dp 同一量级，再加一个按钮的高度。 */
private val PickerMiuixBottomInset = 132.dp

/** Material 3：底栏已在 Scaffold 的 padding 里，这里再让出"新建文件夹 + 确认"两个按钮与间距。 */
private val PickerMaterialFabInset = 176.dp

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun GuestFilePickerPage(
    request: GuestPickerRequest,
    miuix: Boolean,
    blur: Boolean,
    floating: Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var path by remember(request) { mutableStateOf("") }
    var rows by remember(request) { mutableStateOf<List<GuestDirectory.Entry>?>(null) }
    var selection by remember(request) { mutableStateOf(GuestFileSelection()) }
    var loaded by remember(request) { mutableStateOf(false) }
    var applying by remember(request) { mutableStateOf(false) }
    var error by remember(request) { mutableStateOf<String?>(null) }
    var notice by remember(request) { mutableStateOf<String?>(null) }
    var confirmClear by remember(request) { mutableStateOf(false) }
    var newFolder by remember(request) { mutableStateOf(false) }
    var creating by remember(request) { mutableStateOf(false) }

    fun load(value: String) {
        path = value
        rows = null
        error = null
        scope.launch {
            try {
                val data = GuestPickerTargets.directory(context, request, value)
                if (path == value) rows = data
            } catch (failure: Exception) {
                if (path == value) {
                    error = failure.message ?: "读取目录失败"
                    rows = emptyList()
                }
            } finally {
                if (path == value) loaded = true
            }
        }
    }

    LaunchedEffect(request) {
        load("")
        selection = runCatching { GuestPickerTargets.load(context, request) }
            .getOrDefault(GuestFileSelection())
            .clear(request.mode)
    }

    val toggle: (GuestDirectory.Entry, SelectableKind) -> Unit = { entry, kind ->
        if (request.mode.allows(kind) && !applying) {
            selection = selection.toggle(kind, entry.key, request.mode, request.multiplicity)
        }
    }
    val confirm: () -> Unit = {
        if (!applying) {
            when (val outcome = selection.confirmation(path, request.mode, request.multiplicity)) {
                is ConfirmOutcome.Rejected -> notice = outcome.message
                is ConfirmOutcome.Accepted -> {
                    applying = true
                    scope.launch {
                        try {
                            GuestPickerTargets.apply(context, request, outcome.selection)
                            onBack()
                        } catch (failure: Exception) {
                            notice = failure.message ?: "保存选择失败"
                            applying = false
                        }
                    }
                }
            }
        }
    }
    val createFolder: (String) -> Unit = { name ->
        if (!creating) {
            when (val check = GuestFolderNamePolicy.validate(name, rows.orEmpty().map { it.name })) {
                is FolderNameCheck.Rejected -> notice = check.message
                FolderNameCheck.Ok -> {
                    creating = true
                    scope.launch {
                        try {
                            val key = GuestPickerTargets.createDirectory(context, request, path, name)
                            newFolder = false
                            load(key)
                        } catch (failure: Exception) {
                            notice = failure.message ?: "新建文件夹失败"
                        } finally {
                            creating = false
                        }
                    }
                }
            }
        }
    }

    val title = request.title
    if (miuix) {
        MiuixPickerPage(
            title = title, path = path, rows = rows, error = error, selection = selection, request = request,
            blur = blur, floating = floating, applying = applying, loaded = loaded,
            onNavigate = { load(it) },
            onToggle = toggle,
            onConfirm = confirm,
            onClear = { confirmClear = true },
            onNewFolder = { newFolder = true },
            onBack = onBack,
        )
    } else {
        MaterialPickerPage(
            title = title, path = path, rows = rows, error = error, selection = selection, request = request,
            blur = blur, floating = floating, applying = applying, loaded = loaded,
            onNavigate = { load(it) },
            onToggle = toggle,
            onConfirm = confirm,
            onClear = { confirmClear = true },
            onNewFolder = { newFolder = true },
            onBack = onBack,
        )
    }

    if (confirmClear) {
        val message = "清空这次的选择？"
        if (miuix) {
            MiuixConfirmDialog(
                confirmClear, "清空文件选择", message, "清空",
                { confirmClear = false; selection = GuestFileSelection() }, { confirmClear = false },
            )
        } else {
            AlertDialog(
                onDismissRequest = { confirmClear = false },
                title = { Text("清空文件选择") },
                text = { Text(message) },
                confirmButton = {
                    TextButton(onClick = { confirmClear = false; selection = GuestFileSelection() }) { Text("清空") }
                },
                dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
            )
        }
    }
    notice?.let { message ->
        if (miuix) {
            MiuixNoticeDialog(true, "选择未完成", message, "知道了") { notice = null }
        } else {
            AlertDialog(
                onDismissRequest = { notice = null },
                title = { Text("选择未完成") },
                text = { Text(message) },
                confirmButton = { TextButton(onClick = { notice = null }) { Text("知道了") } },
            )
        }
    }
    if (newFolder) {
        val occupied = rows.orEmpty().map { it.name }
        if (miuix) {
            MiuixNewFolderDialog(
                occupied = occupied,
                onDismiss = { newFolder = false },
                onConfirm = createFolder,
            )
        } else {
            MaterialNewFolderDialog(
                occupied = occupied,
                onDismiss = { newFolder = false },
                onConfirm = createFolder,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MaterialPickerPage(
    title: String,
    path: String,
    rows: List<GuestDirectory.Entry>?,
    error: String?,
    selection: GuestFileSelection,
    request: GuestPickerRequest,
    blur: Boolean,
    floating: Boolean,
    applying: Boolean,
    loaded: Boolean,
    onNavigate: (String) -> Unit,
    onToggle: (GuestDirectory.Entry, SelectableKind) -> Unit,
    onConfirm: () -> Unit,
    onClear: () -> Unit,
    onNewFolder: () -> Unit,
    onBack: () -> Unit,
) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val backdrop = rememberMaterial3BlurBackdrop(blur)
    val listState = rememberLazyListState()
    val fab = rememberScrollAwareFab(listState, PickerBarHeight)
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            Column(modifier = Modifier.verseBoxMaterial3BlurEffect(backdrop).background(backdrop.getMaterial3AppBarColor())) {
                LargeFlexibleTopAppBar(
                    windowInsets = TopAppBarDefaults.windowInsets.add(WindowInsets(left = 12.dp)),
                    title = { Text(title) },
                    scrollBehavior = scroll,
                    navigationIcon = { Row { ExpressiveBackButton { onBack() }; Spacer(Modifier.size(16.dp)) } },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        scrolledContainerColor = Color.Transparent,
                    ),
                )
                PickerBreadcrumbs(path = path, miuix = false, onNavigate = onNavigate)
            }
        },
        bottomBar = {
            PickerSelectionBar(
                miuix = false, floating = floating, blur = blur, backdrop = backdrop,
                label = GuestPickerText.count(selection, request.mode),
                canClear = !selection.isEmpty && !applying,
                onClear = onClear,
            )
        },
        floatingActionButton = {
            // 确认在右下角（M3 的既有约定），新建在上方留一个按钮间距：
            // 两个都在右下角时把"新建"压在"确认"上，等于让人点错。
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .offset { IntOffset(0, fab.offset.value.roundToPx()) }
                    .padding(bottom = 16.dp),
            ) {
                FloatingActionButton(
                    onClick = onNewFolder,
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ) { Icon(AppIcons.Add, contentDescription = "新建文件夹") }
                if (loaded && !applying) {
                    SmallExtendedFloatingActionButton(
                        icon = { Icon(AppIcons.Check, null) },
                        text = { Text("确认") },
                        onClick = onConfirm,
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
                start = 16.dp,
                end = 16.dp,
                top = padding.calculateTopPadding(),
                bottom = padding.calculateBottomPadding() + PickerMaterialFabInset,
            ),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val content = rows
            when {
                content == null -> item(key = "loading") {
                    PageLoadingIndicator("正在读取文件…", Modifier.fillParentMaxSize())
                }
                content.isEmpty() -> item(key = "empty") {
                    Text(error ?: "此文件夹为空", Modifier.padding(16.dp))
                }
                else -> itemsIndexed(content, key = { _, entry -> entry.key }) { index, entry ->
                    val kind = entry.selectableKind() ?: return@itemsIndexed
                    val selected = selection.isSelected(kind, entry.key)
                    val shape = when {
                        content.size == 1 -> io.a10vm.ui.theme.singleShape
                        index == 0 -> io.a10vm.ui.theme.topShape
                        index == content.lastIndex -> io.a10vm.ui.theme.bottomShape
                        else -> io.a10vm.ui.theme.middleShape
                    }
                    val picked = selection.isSelected(kind, entry.key)
                    Card(
                        modifier = Modifier
                            .animateItem()
                            .combinedClickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = ripple(),
                                onClick = { entry.openOrSelect(request, kind, picked, onNavigate, onToggle) },
                                onLongClick = { onToggle(entry, kind) },
                            ),
                        shape = shape,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceBright),
                    ) {
                        ListItem(
                            leadingContent = { Icon(entry.listingIcon(), null) },
                            headlineContent = {
                                Text(
                                    text = entry.name,
                                    color = if (selected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface,
                                )
                            },
                            supportingContent = { Text(entry.listingSummary()) },
                            trailingContent = {
                                // 文件夹在未选中时显示进入箭头，选中后换成对勾，两者交叉淡入淡出。
                                Crossfade(
                                    targetState = selected,
                                    animationSpec = tween(FolderSelectionMillis),
                                    label = "ListItemSelection",
                                ) { isSelected ->
                                    if (isSelected) {
                                        Icon(AppIcons.Check, "已选择", tint = MaterialTheme.colorScheme.primary)
                                    } else if (entry.kind == GuestDirectory.Kind.Directory) {
                                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null)
                                    }
                                }
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MiuixPickerPage(
    title: String,
    path: String,
    rows: List<GuestDirectory.Entry>?,
    error: String?,
    selection: GuestFileSelection,
    request: GuestPickerRequest,
    blur: Boolean,
    floating: Boolean,
    applying: Boolean,
    loaded: Boolean,
    onNavigate: (String) -> Unit,
    onToggle: (GuestDirectory.Entry, SelectableKind) -> Unit,
    onConfirm: () -> Unit,
    onClear: () -> Unit,
    onNewFolder: () -> Unit,
    onBack: () -> Unit,
) {
    val backdrop = rememberMiuixBlurBackdrop(blur)
    val listState = rememberLazyListState()
    // 按钮要越过底部的选择栏才算离开屏幕，所以把那一层的高度一起算进位移。
    val fab = rememberScrollAwareFab(listState, PickerBarHeight)
    MiuixSettingsScaffold(
        title = title,
        enableBlur = blur,
        closeButton = true,
        sharedBackdrop = backdrop,
        bottomContentPadding = PickerMiuixBottomInset,
        listState = listState,
        fabScrollConnection = fab.connection,
        belowTopBar = { PickerBreadcrumbs(path = path, miuix = true, onNavigate = onNavigate) },
        topBarActions = {
            MiuixIconButton(onClick = onConfirm, enabled = loaded && !applying) {
                MiuixIcon(
                    AppMiuixIcons.Ok,
                    "确认",
                    tint = if (loaded && !applying) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.disabledOnSurface,
                )
            }
        },
        floatingActionButton = {
            // 与虚拟机列表右下角的加号逐项一致：同样的底色、阴影、图标尺寸与主色。
            MiuixFloatingActionButton(
                containerColor = MiuixTheme.colorScheme.primary,
                shadowElevation = 0.dp,
                onClick = onNewFolder,
                modifier = Modifier
                    .offset { IntOffset(0, fab.offset.value.roundToPx()) }
                    .padding(end = 20.dp, bottom = 20.dp)
                    .border(0.05.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.5f), CircleShape),
            ) {
                MiuixIcon(AppIcons.Add, "新建文件夹", Modifier.size(40.dp), tint = MiuixTheme.colorScheme.onPrimary)
            }
        },
        bottomBar = {
            PickerSelectionBar(
                miuix = true, floating = floating, blur = blur, backdrop = backdrop,
                label = GuestPickerText.count(selection, request.mode),
                canClear = !selection.isEmpty && !applying,
                onClear = onClear,
            )
        },
    ) {
        val content = rows
        when {
            content == null -> item(key = "loading") {
                MiuixPageLoading("正在读取文件…", Modifier.fillParentMaxSize())
            }
            content.isEmpty() -> miuixSection {
                BasicComponent(title = error ?: "此文件夹为空")
            }
            else -> itemsIndexed(content, key = { _, entry -> entry.key }) { _, entry ->
                val kind = entry.selectableKind() ?: return@itemsIndexed
                val selected = selection.isSelected(kind, entry.key)
                if (entry.kind == GuestDirectory.Kind.Directory) {
                    val picked = selection.isSelected(SelectableKind.Folder, entry.key)
                    MiuixCard(
                        modifier = Modifier.miuixCardInset(),
                        // 已选中的文件夹单击即取消选中；未选中的单击仍是进入目录，长按选中。
                        onClick = { if (picked) onToggle(entry, kind) else onNavigate(entry.key) },
                        onLongPress = { onToggle(entry, kind) },
                        pressFeedbackType = PressFeedbackType.Sink,
                        showIndication = true,
                    ) {
                        // 未选中时保持提交前那一行（箭头由 ArrowPreference 自己画）；
                        // 选中时换成对勾并让标题用主色，两个状态交叉淡入淡出。
                        Crossfade(
                            targetState = picked,
                            animationSpec = tween(FolderSelectionMillis),
                            label = "FolderSelection",
                        ) { isSelected ->
                            if (isSelected) {
                                BasicComponent(
                                    title = entry.name,
                                    summary = entry.listingSummary(),
                                    titleColor = BasicComponentDefaults.titleColor(
                                        color = MiuixTheme.colorScheme.primary,
                                    ),
                                    startAction = { entry.miuixListingIcon() },
                                    endActions = {
                                        MiuixIcon(AppMiuixIcons.Ok, "已选择", tint = MiuixTheme.colorScheme.primary)
                                    },
                                )
                            } else {
                                ArrowPreference(
                                    title = entry.name,
                                    summary = entry.listingSummary(),
                                    startAction = { entry.miuixListingIcon() },
                                    insideMargin = BasicComponentDefaults.InsideMargin,
                                    onClick = null,
                                )
                            }
                        }
                    }
                } else {
                    MiuixCard(
                        modifier = Modifier.miuixCardInset(),
                        onClick = { entry.openOrSelect(request, kind, selected, onNavigate, onToggle) },
                        onLongPress = { onToggle(entry, kind) },
                        pressFeedbackType = PressFeedbackType.Sink,
                        showIndication = true,
                    ) {
                        BasicComponent(
                            title = entry.name,
                            summary = entry.listingSummary(),
                            titleColor = BasicComponentDefaults.titleColor(
                                color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                            ),
                            startAction = { entry.miuixListingIcon() },
                            endActions = {
                                if (selected) MiuixIcon(AppMiuixIcons.Ok, "已选择", tint = MiuixTheme.colorScheme.primary)
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 单击的行为由条目类型与当前选中状态决定：已选中的文件夹单击取消选中，未选中的文件夹单击进入，
 * 文件单击切换选中；长按永远是"切换这一条"。
 * 不允许选择的类型单击无动作，长按也不选中，避免"点了却什么也没发生"的假选中。
 */
private fun GuestDirectory.Entry.openOrSelect(
    request: GuestPickerRequest,
    kind: SelectableKind,
    selected: Boolean,
    onNavigate: (String) -> Unit,
    onToggle: (GuestDirectory.Entry, SelectableKind) -> Unit,
) {
    if (this.kind == GuestDirectory.Kind.Unavailable) return
    if (this.kind == GuestDirectory.Kind.Directory) {
        if (selected) onToggle(this, kind) else onNavigate(key)
    } else if (request.mode.allows(kind)) {
        onToggle(this, kind)
    }
}

/** 条目能否被选择；不可选择的文件在列表里仍然显示，只是点了不选中。 */
private fun GuestDirectory.Entry.selectableKind(): SelectableKind? = when (kind) {
    GuestDirectory.Kind.Directory -> SelectableKind.Folder
    GuestDirectory.Kind.Regular -> SelectableKind.File
    else -> null
}

/** 目录指示器：与其它页面一样由库的滚动容器承载，只负责导航，不做装饰。 */
@Composable
private fun PickerBreadcrumbs(path: String, miuix: Boolean, onNavigate: (String) -> Unit) {
    val parts = path.split('/').filter(String::isNotBlank)
    val items = buildList {
        add("" to "内部存储")
        parts.indices.forEach { index ->
            add(parts.take(index + 1).joinToString("/") to parts[index])
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(start = if (miuix) 28.dp else 16.dp, end = 16.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEachIndexed { index, item ->
            if (index > 0) {
                if (miuix) {
                    MiuixText("›", style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.padding(horizontal = 8.dp))
                } else {
                    Text("›", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp))
                }
            }
            val current = index == items.lastIndex
            val click = Modifier.combinedClickable(
                enabled = !current,
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
            ) { onNavigate(item.first) }
            if (miuix) {
                MiuixText(
                    item.second,
                    style = MiuixTheme.textStyles.body2,
                    color = if (current) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = click,
                )
            } else {
                Text(
                    item.second,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (current) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary,
                    modifier = click,
                )
            }
        }
    }
}

/** 已选计数与清空：容器沿用首页底栏的同一层级（悬浮或贴底），不另造一套。 */
@Composable
private fun PickerSelectionBar(
    miuix: Boolean,
    floating: Boolean,
    blur: Boolean,
    backdrop: LayerBackdrop?,
    label: String,
    canClear: Boolean,
    onClear: () -> Unit,
) {
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (miuix) {
                MiuixText(label, style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                top.yukonga.miuix.kmp.basic.Button(onClick = onClear, enabled = canClear) {
                    MiuixText("清空", color = MiuixTheme.colorScheme.error)
                }
            } else {
                Text(label, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(
                    onClick = onClear,
                    enabled = canClear,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                ) { Text("清空") }
            }
        }
    }
    if (floating) {
        val fallback = rememberLayerBackdrop()
        val mode = when {
            backdrop == null -> FloatingBottomBarMode.None
            miuix && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> FloatingBottomBarMode.LiquidGlass
            else -> FloatingBottomBarMode.Blur
        }
        val color = if (miuix) MiuixTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surfaceContainer
        Box(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .heightIn(min = 64.dp)
                    .floatingBarSurface(backdrop ?: fallback, mode, color)
                    .padding(4.dp),
                contentAlignment = Alignment.Center,
            ) { content() }
        }
    } else if (miuix) {
        val barColor = if (backdrop != null) Color.Transparent else MiuixTheme.colorScheme.surface
        Box(
            modifier = Modifier
                .then(
                    if (backdrop != null) {
                        Modifier.textureBlur(
                            backdrop = backdrop,
                            shape = RectangleShape,
                            blurRadius = 25f,
                            colors = BlurColors(
                                blendColors = listOf(
                                    BlendColorEntry(color = MiuixTheme.colorScheme.surface.copy(alpha = 0.8f)),
                                ),
                            ),
                        )
                    } else {
                        Modifier
                    },
                )
                .background(barColor),
        ) {
            MiuixNavigationBar(color = barColor) { content() }
        }
    } else {
        ShortNavigationBar { content() }
    }
}

@Composable
private fun MiuixNewFolderDialog(occupied: List<String>, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    WindowDialog(show = true, onDismissRequest = onDismiss, title = GuestPickerText.NEW_FOLDER_TITLE) {
        Column {
            MiuixTextField(
                value = name,
                onValueChange = { name = it; error = null },
                label = "文件夹名称",
                useLabelAsPlaceholder = true,
                singleLine = true,
            )
            error?.let {
                MiuixText(it, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 8.dp))
            }
            Spacer(Modifier.size(24.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                top.yukonga.miuix.kmp.basic.TextButton(
                    modifier = Modifier.weight(1f),
                    text = "取消",
                    onClick = onDismiss,
                )
                top.yukonga.miuix.kmp.basic.TextButton(
                    modifier = Modifier.weight(1f),
                    text = GuestPickerText.NEW_FOLDER_ACTION,
                    onClick = {
                        when (val check = GuestFolderNamePolicy.validate(name, occupied)) {
                            is FolderNameCheck.Rejected -> error = check.message
                            FolderNameCheck.Ok -> onConfirm(name)
                        }
                    },
                    colors = top.yukonga.miuix.kmp.basic.ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        }
    }
}

@Composable
private fun MaterialNewFolderDialog(occupied: List<String>, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(GuestPickerText.NEW_FOLDER_TITLE) },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; error = null },
                    label = { Text("文件夹名称") },
                    singleLine = true,
                )
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                when (val check = GuestFolderNamePolicy.validate(name, occupied)) {
                    is FolderNameCheck.Rejected -> error = check.message
                    FolderNameCheck.Ok -> onConfirm(name)
                }
            }) { Text(GuestPickerText.NEW_FOLDER_ACTION) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private fun GuestDirectory.Entry.listingSummary(): String {
    val time = modified?.toMillis()?.let { it.listingTime() } ?: "未知时间"
    val detail = if (kind == GuestDirectory.Kind.Directory) {
        childCount?.let { if (it == 0) "空" else it.toString() + "项" } ?: "无法读取"
    } else {
        size?.formatSize() ?: "—"
    }
    return time + " > " + detail
}

private fun Long.listingTime(): String = java.time.Instant.ofEpochMilli(this)
    .atZone(java.time.ZoneId.systemDefault())
    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

@Composable
private fun GuestDirectory.Entry.miuixListingIcon() {
    val tint = miuixIconTint()
    if (tint == null) MiuixIcon(listingIcon(), null) else MiuixIcon(listingIcon(), null, tint = tint)
}

private fun GuestDirectory.Entry.miuixIconTint(): Color? = when {
    kind == GuestDirectory.Kind.Directory -> Color(0xFFF4C500)
    listingIcon() == AppIcons.FileImage -> Color(0xFF169DF4)
    listingIcon() == AppIcons.FileVideo -> Color(0xFF6AC7F2)
    listingIcon() == AppIcons.FileAudio -> Color(0xFF169DF4)
    listingIcon() == AppIcons.FileArchive -> Color(0xFF6AC7F2)
    listingIcon() == AppIcons.FileApk -> Color(0xFF6AC7F2)
    else -> null
}

private fun GuestDirectory.Entry.listingIcon(): ImageVector {
    if (kind == GuestDirectory.Kind.Directory) return AppIcons.Folder
    return when (name.substringAfterLast('.', "").lowercase()) {
        "apk" -> AppIcons.FileApk
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic" -> AppIcons.FileImage
        "mp4", "mkv", "mov", "avi", "webm", "3gp" -> AppIcons.FileVideo
        "mp3", "flac", "wav", "m4a", "ogg", "aac" -> AppIcons.FileAudio
        "zip", "7z", "rar", "tar", "gz", "xz" -> AppIcons.FileArchive
        "txt", "md", "log", "json", "xml", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx" -> AppIcons.FileDocument
        else -> AppIcons.File
    }
}
