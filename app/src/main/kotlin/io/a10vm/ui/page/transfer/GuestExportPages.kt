// SPDX-License-Identifier: GPL-3.0-only
package io.a10vm.ui.page.transfer

import me.kanadex.geometryos.transfer.*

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
import me.kanadex.geometryos.file.GuestPickerSlot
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
                        summary = selectionSummary(draft.files.size + draft.folders.size),
                        enabled = !busy,
                        onClick = {
                            navigator.push(Route.GuestFilePicker(id, GuestPickerSlot.ExportDraft.name, files = true, folders = true, single = false))
                        },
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
                            draft.folders.forEach { row ->
                                BasicComponent(title = row.label, summary = "文件夹 · " + row.key)
                            }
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
            onPickFiles = {
                navigator.push(Route.GuestFilePicker(id, GuestPickerSlot.ExportDraft.name, files = true, folders = true, single = false))
            },
            onClear = { clearConfirm = true },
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
                                description = selectionSummary(draft.files.size + draft.folders.size),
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
                        draft.folders.forEach { row ->
                            item(animatedVisibility = expansion.files) {
                                BaseWidget(title = row.label, description = "文件夹 · " + row.key)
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

private fun selectionSummary(count: Int): String =
    if (count == 0) "未选择" else "已选择 " + count + " 项"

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
