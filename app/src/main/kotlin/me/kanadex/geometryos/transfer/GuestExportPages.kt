// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.ui.graphics.graphicsLayer
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.plus
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.SmallExtendedFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import io.a10vm.runtime.VmService
import io.a10vm.ui.icons.AppIcons
import io.a10vm.ui.icons.AppMiuixIcons
import io.a10vm.ui.library.FloatingBottomBarMode
import io.a10vm.ui.library.floatingBarSurface
import io.a10vm.ui.navigation.LocalNavigator
import io.a10vm.ui.navigation.Route
import io.a10vm.ui.page.main.widget.setting.BaseWidget
import io.a10vm.ui.page.main.widget.setting.ExpressiveBackButton
import io.a10vm.ui.page.main.widget.setting.SegmentedColumn
import io.a10vm.ui.page.main.widget.setting.PageLoadingIndicator
import io.a10vm.ui.page.miuix.widgets.MiuixConfirmDialog
import io.a10vm.ui.page.miuix.widgets.MiuixPageLoading
import io.a10vm.ui.page.miuix.widgets.MiuixSettingsScaffold
import io.a10vm.ui.page.miuix.widgets.miuixCardInset
import io.a10vm.ui.theme.bottomShape
import io.a10vm.ui.theme.getMaterial3AppBarColor
import io.a10vm.ui.theme.middleShape
import io.a10vm.ui.theme.singleShape
import io.a10vm.ui.theme.topShape
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurColors
import io.a10vm.ui.theme.rememberMaterial3BlurBackdrop
import io.a10vm.ui.theme.rememberMiuixBlurBackdrop
import io.a10vm.ui.theme.verseBoxMaterial3BlurEffect
import io.a10vm.ui.util.formatSize
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Card as MiuixCard
import top.yukonga.miuix.kmp.basic.Icon as MiuixIcon
import top.yukonga.miuix.kmp.basic.IconButton as MiuixIconButton
import top.yukonga.miuix.kmp.basic.NavigationBar as MiuixNavigationBar
import top.yukonga.miuix.kmp.basic.Text as MiuixText
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

private val ExportTitle = "导出到宿主机"
private val PickFilesTitle = "选择要导出的文件"

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun GuestExportScreen(id: String, miuix: Boolean, blur: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    var draft by remember(id) { mutableStateOf(GuestExportWorkspace.Draft()) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    var busy by remember(id) { mutableStateOf(true) }
    var loaded by remember(id) { mutableStateOf(false) }
    val uiState = remember(id) { GuestExportUiState(context, id) }
    var expansion by remember(id) { mutableStateOf(GuestExportUiState.Expansion()) }
    var clearConfirm by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf<GuestExportWorkspace.Ready?>(null) }
    val progress = remember(id) { kotlinx.coroutines.flow.MutableStateFlow<String?>(null) }
    val progressText by progress.collectAsState()

    fun load(showLoading: Boolean) {
        if (showLoading) busy = true
        scope.launch {
            try {
                draft = VmService.guestExport(id) { operation, _ -> operation.draft() }
                expansion = uiState.load()
                error = null
            } catch (failure: Exception) {
                error = failure.message ?: "读取待导出内容失败"
            }
            loaded = true
            busy = false
        }
    }
    LifecycleResumeEffect(id) {
        load(showLoading = !loaded)
        onPauseOrDispose {}
    }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        val item = ready ?: return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            if (uri != null) progress.value = "正在保存文件…"
            try {
                VmService.guestExport(id) { operation, _ -> operation.save(item.record, uri) { progress.value = it.displayText() } }
                if (uri != null) draft = GuestExportWorkspace.Draft()
            } catch (failure: Exception) {
                error = failure.message ?: "保存导出失败"
            }
            ready = null
            progress.value = null
            busy = false
        }
    }
    val export: () -> Unit = {
        scope.launch {
            busy = true
            error = null
            progress.value = "正在检查待导出内容…"
            try {
                val item = VmService.guestExport(id) { operation, session ->
                    operation.prepare(checkNotNull(session) { "请先启动虚拟机" }) { progress.value = it.displayText() }
                }
                progress.value = null
                ready = item
                save.launch(item.artifact.name)
            } catch (failure: Exception) {
                ready = null
                error = failure.message ?: "准备导出失败"
            } finally {
                progress.value = null
                busy = false
            }
        }
    }
    val clear: () -> Unit = {
        scope.launch {
            busy = true
            try {
                VmService.guestExport(id) { operation, _ -> operation.clear() }
                draft = GuestExportWorkspace.Draft()
                error = null
            } catch (failure: Exception) {
                error = failure.message ?: "清空失败"
            }
            busy = false
        }
    }
    val canExport = !busy && draft.selection.isNotEmpty()
    if (miuix) {
        io.a10vm.ui.page.miuix.widgets.MiuixBlockingLoadingDialog(progressText != null, progressText.orEmpty())
        MiuixSettingsScaffold(
            title = ExportTitle,
            enableBlur = blur,
            closeButton = true,
            topBarActions = {
                MiuixIconButton(onClick = export, enabled = canExport) {
                    MiuixIcon(
                        AppMiuixIcons.Ok,
                        "导出",
                        tint = if (canExport) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.disabledOnSurface,
                    )
                }
            },
        ) {
            if (!loaded) {
                item { MiuixPageLoading("正在读取待导出内容…", Modifier.fillParentMaxSize()) }
            } else {
            item(key = "pick-apps") {
                MiuixCard(Modifier.miuixCardInset().animateItem(), pressFeedbackType = PressFeedbackType.Sink) {
                    BasicComponent(
                        title = "从虚拟机已安装应用选择",
                        summary = selectionSummary(draft.apps.size),
                        enabled = !busy,
                        onClick = { navigator.push(Route.VmAppPicker(id, export = true)) },
                    )
                }
            }
            item(key = "apps") {
                MiuixCard(Modifier.miuixCardInset().animateItem(), pressFeedbackType = PressFeedbackType.Sink) {
                    BasicComponent(
                        title = "已选列表",
                        onClick = {
                            val next = expansion.copy(apps = !expansion.apps)
                            expansion = next
                            scope.launch { uiState.setApps(next.apps) }
                        },
                        endActions = {
                            MiuixIcon(
                                if (expansion.apps) AppMiuixIcons.ExpandLess else AppMiuixIcons.ExpandMore,
                                "展开或折叠",
                                modifier = Modifier.size(16.dp),
                                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        },
                    )
                    AnimatedVisibility(
                        visible = expansion.apps,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        Column {
                            draft.apps.forEach { row -> BasicComponent(title = row.label, summary = row.key) }
                        }
                    }
                }
            }
            item(key = "pick-files") {
                MiuixCard(Modifier.miuixCardInset().animateItem(), pressFeedbackType = PressFeedbackType.Sink) {
                    BasicComponent(
                        title = "选择虚拟机文件",
                        summary = selectionSummary(draft.files.size),
                        enabled = !busy,
                        onClick = { navigator.push(Route.VmExportFiles(id)) },
                    )
                }
            }
            item(key = "files") {
                MiuixCard(Modifier.miuixCardInset().animateItem(), pressFeedbackType = PressFeedbackType.Sink) {
                    BasicComponent(
                        title = "已选列表",
                        onClick = {
                            val next = expansion.copy(files = !expansion.files)
                            expansion = next
                            scope.launch { uiState.setFiles(next.files) }
                        },
                        endActions = {
                            MiuixIcon(
                                if (expansion.files) AppMiuixIcons.ExpandLess else AppMiuixIcons.ExpandMore,
                                "展开或折叠",
                                modifier = Modifier.size(16.dp),
                                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        },
                    )
                    AnimatedVisibility(
                        visible = expansion.files,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        Column {
                            draft.files.forEach { row -> BasicComponent(title = row.label, summary = row.key) }
                        }
                    }
                }
            }
            item(key = "clear") {
                MiuixCard(Modifier.miuixCardInset().animateItem(), pressFeedbackType = PressFeedbackType.Sink) {
                    BasicComponent(
                        title = "清空待导出内容",
                        enabled = !busy && draft.selection.isNotEmpty(),
                        titleColor = BasicComponentDefaults.titleColor(color = MiuixTheme.colorScheme.error),
                        onClick = { clearConfirm = true },
                    )
                }
            }
            error?.let { message -> item { BasicComponent(title = message) } }
            }
        }
        MiuixConfirmDialog(
            clearConfirm, "清空待导出内容", "清空这台虚拟机的应用和文件选择？", "清空",
            { clearConfirm = false; clear() }, { clearConfirm = false },
        )
    } else {
        MaterialExportScreen(
            draft = draft, error = error, busy = busy, loaded = loaded, canExport = canExport, blur = blur,
            expansion = expansion,
            onToggleApps = {
                val next = expansion.copy(apps = !expansion.apps)
                expansion = next
                scope.launch { uiState.setApps(next.apps) }
            },
            onToggleFiles = {
                val next = expansion.copy(files = !expansion.files)
                expansion = next
                scope.launch { uiState.setFiles(next.files) }
            },
            progressText = progressText, onExport = export, onPickApps = { navigator.push(Route.VmAppPicker(id, export = true)) },
            onPickFiles = { navigator.push(Route.VmExportFiles(id)) }, onClear = { clearConfirm = true },
            onBack = { navigator.pop() },
        )
        if (clearConfirm) AlertDialog(
            onDismissRequest = { clearConfirm = false },
            title = { Text("清空待导出内容") },
            text = { Text("清空这台虚拟机的应用和文件选择？") },
            confirmButton = { TextButton(onClick = { clearConfirm = false; clear() }) { Text("清空") } },
            dismissButton = { TextButton(onClick = { clearConfirm = false }) { Text("取消") } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MaterialExportScreen(
    draft: GuestExportWorkspace.Draft,
    error: String?,
    busy: Boolean,
    loaded: Boolean,
    expansion: GuestExportUiState.Expansion,
    canExport: Boolean,
    blur: Boolean,
    onToggleApps: () -> Unit,
    onToggleFiles: () -> Unit,
    progressText: String?,
    onExport: () -> Unit,
    onPickApps: () -> Unit,
    onPickFiles: () -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val backdrop = rememberMaterial3BlurBackdrop(blur)
    progressText?.let { message ->
        AlertDialog(
            onDismissRequest = {},
            properties = androidx.compose.ui.window.DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            title = { Text(ExportTitle) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                androidx.compose.material3.LinearProgressIndicator()
                Text(message)
            } },
            confirmButton = {},
        )
    }
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            Column(modifier = Modifier.verseBoxMaterial3BlurEffect(backdrop).background(backdrop.getMaterial3AppBarColor())) {
                LargeFlexibleTopAppBar(
                    modifier = Modifier.verseBoxMaterial3BlurEffect(backdrop),
                    windowInsets = TopAppBarDefaults.windowInsets.add(WindowInsets(left = 12.dp)),
                    title = { Text(ExportTitle) },
                    scrollBehavior = scroll,
                    navigationIcon = { Row { ExpressiveBackButton { onBack() }; Spacer(Modifier.size(16.dp)) } },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        scrolledContainerColor = Color.Transparent,
                    ),
                )
            }
        },
        floatingActionButton = {
            if (canExport) SmallExtendedFloatingActionButton(
                modifier = Modifier.padding(bottom = 16.dp),
                icon = { Icon(AppIcons.Check, null) },
                text = { Text("导出") },
                onClick = onExport,
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().then(backdrop?.let { Modifier.layerBackdrop(it) } ?: Modifier),
            contentPadding = padding + PaddingValues(bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!loaded) {
                item(key = "loading") { PageLoadingIndicator("正在读取待导出内容…", Modifier.fillParentMaxSize()) }
            } else {
                item(key = "pick-apps") {
                    SegmentedColumn() {
                        item {
                            BaseWidget(
                                title = "从虚拟机已安装应用选择",
                                description = selectionSummary(draft.apps.size),
                                enabled = !busy,
                                onClick = onPickApps,
                            )
                        }
                    }
                }
                item(key = "apps") {
                    SegmentedColumn() {
                        item {
                            val rotation by animateFloatAsState(
                                targetValue = if (expansion.apps) 180f else 0f,
                                label = "AppsExpandRotation",
                            )
                            BaseWidget(
                                title = "已选列表",
                                onClick = onToggleApps,
                                trailingContent = { _ ->
                                    Icon(
                                        Icons.Filled.ExpandMore,
                                        "展开或折叠",
                                        modifier = Modifier.graphicsLayer { rotationZ = rotation },
                                    )
                                },
                            )
                        }
                        draft.apps.forEach { row ->
                            item(animatedVisibility = expansion.apps) {
                                BaseWidget(title = row.label, description = row.key)
                            }
                        }
                    }
                }
                item(key = "pick-files") {
                    SegmentedColumn() {
                        item {
                            BaseWidget(
                                title = "选择虚拟机文件",
                                description = selectionSummary(draft.files.size),
                                enabled = !busy,
                                onClick = onPickFiles,
                            )
                        }
                    }
                }
                item(key = "files") {
                    SegmentedColumn() {
                        item {
                            val rotation by animateFloatAsState(
                                targetValue = if (expansion.files) 180f else 0f,
                                label = "FilesExpandRotation",
                            )
                            BaseWidget(
                                title = "已选列表",
                                onClick = onToggleFiles,
                                trailingContent = { _ ->
                                    Icon(
                                        Icons.Filled.ExpandMore,
                                        "展开或折叠",
                                        modifier = Modifier.graphicsLayer { rotationZ = rotation },
                                    )
                                },
                            )
                        }
                        draft.files.forEach { row ->
                            item(animatedVisibility = expansion.files) {
                                BaseWidget(title = row.label, description = row.key)
                            }
                        }
                    }
                }
                item(key = "clear") {
                    SegmentedColumn() {
                        item {
                            BaseWidget(
                                title = "清空待导出内容",
                                enabled = !busy && draft.selection.isNotEmpty(),
                                titleStyle = MaterialTheme.typography.titleMedium.copy(color = MaterialTheme.colorScheme.error),
                                onClick = onClear,
                            )
                        }
                    }
                }
                error?.let { message ->
                    item { Text(message, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}
@Composable
internal fun GuestExportFilePicker(id: String, miuix: Boolean, blur: Boolean, floating: Boolean) {
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    var path by remember(id) { mutableStateOf("") }
    var rows by remember(id) { mutableStateOf<List<GuestDirectory.Entry>?>(null) }
    var draft by remember(id) { mutableStateOf(GuestExportWorkspace.Draft()) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    var initialized by remember(id) { mutableStateOf(false) }
    var saving by remember(id) { mutableStateOf(false) }
    var confirmClear by remember(id) { mutableStateOf(false) }

    fun load(value: String) {
        if (saving) return
        path = value
        rows = null
        error = null
        scope.launch {
            try {
                val data = VmService.guestExport(id) { operation, _ -> operation.directory(value) to operation.draft() }
                if (path == value) {
                    if (!initialized) draft = data.second
                    initialized = true
                    rows = data.first
                }
            } catch (failure: Exception) {
                if (path == value) {
                    error = failure.message ?: "读取目录失败"
                    rows = emptyList()
                }
            }
        }
    }
    LaunchedEffect(id) { load("") }

    val toggle: (GuestDirectory.Entry) -> Unit = { entry ->
        val files = draft.files.toMutableList()
        val index = files.indexOfFirst { it.key == entry.key }
        if (index >= 0) files.removeAt(index) else files.add(ImportDraft.Source(entry.key, entry.name))
        draft = draft.copy(files = files)
    }
    val confirm: () -> Unit = {
        if (initialized && !saving) {
            saving = true
            val files = draft.files
            scope.launch {
                try {
                    VmService.guestExport(id) { operation, _ -> operation.updateDraft(operation.draft().copy(files = files)) }
                    navigator.pop()
                } catch (failure: Exception) {
                    error = failure.message ?: "保存文件选择失败"
                    saving = false
                }
            }
        }
    }
    val backdrop = if (miuix) rememberMiuixBlurBackdrop(blur) else rememberMaterial3BlurBackdrop(blur)
    val go: (String) -> Unit = { load(it) }

    if (miuix) {
        MiuixSettingsScaffold(
            title = PickFilesTitle,
            enableBlur = blur,
            closeButton = true,
            sharedBackdrop = backdrop,
            bottomContentPadding = 12.dp,
            topBarActions = {
                MiuixIconButton(onClick = confirm, enabled = initialized && !saving) {
                    MiuixIcon(
                        AppMiuixIcons.Ok,
                        "确认",
                        tint = if (initialized && !saving) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.disabledOnSurface,
                    )
                }
            },
            belowTopBar = { GuestBreadcrumbs(path, miuix = true, onNavigate = go) },
            bottomBar = {
                GuestSelectionBar(
                    miuix = true, floating = floating, blur = blur, backdrop = backdrop,
                    count = draft.files.size, canClear = draft.files.isNotEmpty() && !saving,
                    onClear = { confirmClear = true },
                )
            },
        ) {
            val content = rows
            when {
                content == null -> item { MiuixPageLoading("正在读取文件…", Modifier.fillParentMaxSize()) }
                content.isEmpty() -> item { BasicComponent(title = error ?: "此文件夹为空") }
                else -> itemsIndexed(content, key = { _, entry -> entry.key }) { _, entry ->
                    val selected = draft.files.any { it.key == entry.key }
                        if (entry.kind == GuestDirectory.Kind.Directory) {
                            MiuixCard(
                                modifier = Modifier.miuixCardInset(),
                                pressFeedbackType = PressFeedbackType.Sink,
                            ) {
                                ArrowPreference(
                                    title = entry.name,
                                    summary = entry.listingSummary(),
                                    startAction = { entry.miuixListingIcon() },
                                    insideMargin = BasicComponentDefaults.InsideMargin,
                                    onClick = { if (entry.kind != GuestDirectory.Kind.Unavailable) load(entry.key) },
                                )
                            }
                        } else {
                            MiuixCard(
                                modifier = Modifier.miuixCardInset(),
                                onClick = { if (entry.kind == GuestDirectory.Kind.Regular) toggle(entry) },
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
        MiuixConfirmDialog(
            confirmClear, "清空文件选择", "清空这台虚拟机的文件选择？", "清空",
            { confirmClear = false; draft = draft.copy(files = emptyList()) }, { confirmClear = false },
        )
    } else {
        MaterialFilePicker(
            path = path, rows = rows, error = error, draft = draft, blur = blur, floating = floating,
            initialized = initialized, saving = saving, backdrop = backdrop,
            onNavigate = go, onToggle = toggle, onConfirm = confirm,
            onClear = { confirmClear = true }, onBack = { navigator.pop() },
        )
        if (confirmClear) AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空文件选择") },
            text = { Text("清空这台虚拟机的文件选择？") },
            confirmButton = { TextButton(onClick = { confirmClear = false; draft = draft.copy(files = emptyList()) }) { Text("清空") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MaterialFilePicker(
    path: String,
    rows: List<GuestDirectory.Entry>?,
    error: String?,
    draft: GuestExportWorkspace.Draft,
    blur: Boolean,
    floating: Boolean,
    initialized: Boolean,
    saving: Boolean,
    backdrop: LayerBackdrop?,
    onNavigate: (String) -> Unit,
    onToggle: (GuestDirectory.Entry) -> Unit,
    onConfirm: () -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val listState = rememberLazyListState()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            Column(
                modifier = Modifier
                    .verseBoxMaterial3BlurEffect(backdrop)
                    .background(backdrop.getMaterial3AppBarColor()),
            ) {
                LargeFlexibleTopAppBar(
                    windowInsets = TopAppBarDefaults.windowInsets.add(WindowInsets(left = 12.dp)),
                    title = { Text(PickFilesTitle) },
                    scrollBehavior = scroll,
                    navigationIcon = { Row { ExpressiveBackButton { onBack() }; Spacer(Modifier.size(16.dp)) } },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        scrolledContainerColor = Color.Transparent,
                    ),
                )
                GuestBreadcrumbs(path, miuix = false, onNavigate = onNavigate)
            }
        },
        bottomBar = {
            GuestSelectionBar(
                miuix = false, floating = floating, blur = blur, backdrop = backdrop,
                count = draft.files.size, canClear = draft.files.isNotEmpty() && !saving,
                onClear = onClear,
            )
        },
        floatingActionButton = {
            if (initialized && !saving) SmallExtendedFloatingActionButton(
                icon = { Icon(AppIcons.Check, null) },
                text = { Text("确认") },
                onClick = onConfirm,
            )
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().then(backdrop?.let { Modifier.layerBackdrop(it) } ?: Modifier),
            contentPadding = padding + PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val content = rows
            when {
                content == null -> item { PageLoadingIndicator("正在读取文件…", Modifier.fillParentMaxSize()) }
                content.isEmpty() -> item { Text(error ?: "此文件夹为空", Modifier.padding(16.dp)) }
                else -> itemsIndexed(content, key = { _, entry -> entry.key }) { index, entry ->
                    val selected = draft.files.any { it.key == entry.key }
                    val shape = when {
                        content.size == 1 -> singleShape
                        index == 0 -> topShape
                        index == content.lastIndex -> bottomShape
                        else -> middleShape
                    }
                    Card(
                        onClick = {
                            if (entry.kind == GuestDirectory.Kind.Directory) onNavigate(entry.key)
                            else if (entry.kind == GuestDirectory.Kind.Regular) onToggle(entry)
                        },
                        modifier = Modifier.animateItem(),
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
                                if (entry.kind == GuestDirectory.Kind.Directory) {
                                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null)
                                } else if (selected) {
                                    Icon(AppIcons.Check, "已选择", tint = MaterialTheme.colorScheme.primary)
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

/** 目录指示器：与其它页面一样由库的滚动容器承载，只负责导航，不做装饰。 */
@Composable
private fun GuestBreadcrumbs(path: String, miuix: Boolean, onNavigate: (String) -> Unit) {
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
            val click = Modifier.clickable(enabled = !current) { onNavigate(item.first) }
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
private fun GuestSelectionBar(
    miuix: Boolean,
    floating: Boolean,
    blur: Boolean,
    backdrop: LayerBackdrop?,
    count: Int,
    canClear: Boolean,
    onClear: () -> Unit,
) {
    val label = "已选择 " + count + " 个文件"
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

private fun selectionSummary(count: Int): String =
    if (count == 0) "未选择" else "已选择 " + count + " 项"

private fun Long.listingTime(): String = java.time.Instant.ofEpochMilli(this)
    .atZone(java.time.ZoneId.systemDefault())
    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

private fun GuestDirectory.Entry.listingSummary(): String {
    val time = modified?.toMillis()?.let { it.listingTime() } ?: "未知时间"
    val detail = if (kind == GuestDirectory.Kind.Directory) {
        childCount?.let { if (it == 0) "空" else it.toString() + "项" } ?: "无法读取"
    } else {
        size?.formatSize() ?: "—"
    }
    return time + " > " + detail
}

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

private fun GuestExportArchive.Progress.displayText(): String {
    val label = when (phase) {
        GuestExportArchive.Phase.Checking -> "正在校验"
        GuestExportArchive.Phase.Copying -> "正在复制"
        GuestExportArchive.Phase.Packing -> "正在打包"
        GuestExportArchive.Phase.Reused -> "复用已准备的文件"
        GuestExportArchive.Phase.Saving -> "正在保存"
    }
    return label + " " + index + "/" + count + " · " + bytes + " 字节"
}