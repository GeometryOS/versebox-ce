// SPDX-License-Identifier: GPL-3.0-only
package io.a10vm.ui.page.transfer

import me.kanadex.geometryos.transfer.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.a10vm.ui.verse.LocalAppState
import io.a10vm.ui.vm.VmActions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import io.a10vm.ui.icons.AppIcons
import io.a10vm.ui.icons.AppMiuixIcons
import io.a10vm.ui.page.main.vm.VmSearchBarHost
import io.a10vm.ui.page.main.widget.setting.BaseWidget
import io.a10vm.ui.page.main.widget.setting.PageLoadingIndicator
import io.a10vm.ui.page.main.widget.setting.SegmentedColumn
import io.a10vm.ui.page.miuix.vm.MiuixVmSearchSurface
import io.a10vm.ui.page.miuix.vm.MiuixVmSearchTopBarField
import io.a10vm.ui.page.miuix.vm.VmSearchStatus
import io.a10vm.ui.page.miuix.widgets.MiuixConfirmDialog
import io.a10vm.ui.page.miuix.widgets.MiuixPageLoading
import io.a10vm.ui.page.miuix.widgets.MiuixSettingsScaffold
import io.a10vm.ui.page.miuix.widgets.miuixCardInset
import io.a10vm.ui.page.miuix.widgets.MiuixListMetrics
import io.a10vm.ui.page.miuix.widgets.miuixSection
import io.a10vm.ui.theme.getMaterial3AppBarColor
import io.a10vm.ui.theme.bottomShape
import io.a10vm.ui.theme.middleShape
import io.a10vm.ui.theme.singleShape
import io.a10vm.ui.theme.topShape
import top.yukonga.miuix.kmp.blur.layerBackdrop
import io.a10vm.ui.theme.rememberMaterial3BlurBackdrop
import io.a10vm.ui.theme.verseBoxMaterial3BlurEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon as MiuixIcon
import top.yukonga.miuix.kmp.basic.IconButton as MiuixIconButton
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.window.WindowListPopup

@Composable
internal fun GuestImportScreen(id: String, miuix: Boolean, blur: Boolean, done: () -> Unit, pickApps: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val form = remember(id, context, scope) { GuestImportForm(GuestImportDrafts(context, id), scope) }
    val runtimes by LocalAppState.current.runtimes.collectAsStateWithLifecycle()
    val enabled = !form.busy && runtimes[id]?.let(VmActions::canImport) == true
    val apk = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        form.documents(ImportDraft.Category.Package, it)
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        form.documents(ImportDraft.Category.File, it)
    }
    val pick: (ImportDraft.Category) -> Unit = { category ->
        when (category) {
            ImportDraft.Category.Application -> pickApps()
            ImportDraft.Category.Package -> apk.launch(arrayOf("application/vnd.android.package-archive"))
            ImportDraft.Category.File -> files.launch(arrayOf("*/*"))
        }
    }
    LaunchedEffect(form.submitted) { if (form.submitted) done() }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        form.reload()
        onPauseOrDispose {}
    }
    if (miuix) MiuixGuestImportForm(blur, form, enabled, pick, done)
    else MaterialGuestImportForm(blur, form, enabled, pick, done)
}

private const val ImportTitle = "导入到虚拟机"
private const val PickerTitle = "选择应用"
private const val ClearTitle = "清空待导入内容"
private const val ClearMessage = "清空这台虚拟机的三类待导入选择？"

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MaterialGuestImportForm(
    blur: Boolean, form: GuestImportForm, enabled: Boolean,
    pick: (ImportDraft.Category) -> Unit, back: () -> Unit,
) {
    var clear by remember { mutableStateOf(false) }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val backdrop = rememberMaterial3BlurBackdrop(blur)
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            LargeFlexibleTopAppBar(
                modifier = Modifier.verseBoxMaterial3BlurEffect(backdrop),
                title = { Text(ImportTitle) }, scrollBehavior = scroll,
                navigationIcon = { IconButton(onClick = back) { Icon(AppIcons.ArrowBack, "返回") } },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = backdrop.getMaterial3AppBarColor(),
                    scrolledContainerColor = backdrop.getMaterial3AppBarColor(),
                ),
            )
        },
        floatingActionButton = {
            if (enabled && !form.draft.isEmpty) SmallExtendedFloatingActionButton(
                modifier = Modifier.padding(bottom = 16.dp),
                icon = { Icon(AppIcons.Check, null) }, text = { Text("导入") }, onClick = form::submit,
            )
        },
    ) { padding ->
        LazyColumn(contentPadding = padding + PaddingValues(bottom = 96.dp)) {
            item {
                SegmentedColumn(title = "应用") {
                    item {
                        BaseWidget(title = "从本机已安装应用选择", description = form.draft.selectionSummary(ImportDraft.Category.Application),
                            enabled = enabled, onClick = { pick(ImportDraft.Category.Application) })
                    }
                }
            }
            item {
                SegmentedColumn(title = "APK") {
                    item {
                        BaseWidget(title = "选择 APK 安装", description = form.draft.selectionSummary(ImportDraft.Category.Package),
                            enabled = enabled, onClick = { pick(ImportDraft.Category.Package) })
                    }
                }
            }
            item {
                SegmentedColumn(title = "文件") {
                    item {
                        BaseWidget(title = "选择文件导入", description = form.draft.selectionSummary(ImportDraft.Category.File),
                            enabled = enabled, onClick = { pick(ImportDraft.Category.File) })
                    }
                }
            }
            item {
                SegmentedColumn {
                    item {
                        BaseWidget(title = ClearTitle, icon = AppIcons.Delete, enabled = enabled && !form.draft.isEmpty,
                            titleStyle = MaterialTheme.typography.titleMedium.copy(color = MaterialTheme.colorScheme.error),
                            onClick = { clear = true })
                    }
                }
            }
            form.error?.let { error -> item { Text(error, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) } }
        }
    }
    if (clear) AlertDialog(
        onDismissRequest = { clear = false }, title = { Text(ClearTitle) }, text = { Text(ClearMessage) },
        confirmButton = { TextButton(onClick = { clear = false; form.clear() }) { Text("清空") } },
        dismissButton = { TextButton(onClick = { clear = false }) { Text("取消") } },
    )
}

@Composable
internal fun MiuixGuestImportForm(
    blur: Boolean, form: GuestImportForm, enabled: Boolean,
    pick: (ImportDraft.Category) -> Unit, back: () -> Unit,
) {
    var clear by remember { mutableStateOf(false) }
    MiuixSettingsScaffold(title = ImportTitle, enableBlur = blur, closeButton = true, topBarActions = {
        val confirm = enabled && !form.draft.isEmpty
        MiuixIconButton(onClick = form::submit, enabled = confirm) {
            MiuixIcon(AppMiuixIcons.Ok, "导入",
                tint = if (confirm) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.disabledOnSurface)
        }
    }) {
        miuixSection("应用") {
            BasicComponent(title = "从本机已安装应用选择",
                summary = form.draft.selectionSummary(ImportDraft.Category.Application),
                enabled = enabled, onClick = { pick(ImportDraft.Category.Application) })
        }
        miuixSection("APK") {
            BasicComponent(title = "选择 APK 安装",
                summary = form.draft.selectionSummary(ImportDraft.Category.Package),
                enabled = enabled, onClick = { pick(ImportDraft.Category.Package) })
        }
        miuixSection("文件") {
            BasicComponent(title = "选择文件导入",
                summary = form.draft.selectionSummary(ImportDraft.Category.File),
                enabled = enabled, onClick = { pick(ImportDraft.Category.File) })
        }
        miuixSection {
            BasicComponent(title = ClearTitle, enabled = enabled && !form.draft.isEmpty,
                titleColor = BasicComponentDefaults.titleColor(color = MiuixTheme.colorScheme.error),
                onClick = { clear = true })
        }
        form.error?.let { error -> item { BasicComponent(title = error) } }
    }
    MiuixConfirmDialog(clear, ClearTitle, ClearMessage, "清空", { clear = false; form.clear() }, { clear = false })
}

/**
 * 选择页状态：清单只加载一次；排序与过滤在后台重算，重算期间保留上一次的可见列表，
 * 因此换排序不会把列表换成加载态。
 */
private class PickerState(
    private val loadRows: suspend () -> Pair<List<ImportDraft.Source>, List<AppEntry>>,
    private val saveRows: suspend (List<ImportDraft.Source>) -> Unit,
    private val scope: CoroutineScope,
) {
    var visible by mutableStateOf<List<AppEntry>>(emptyList())
        private set
    var loaded by mutableStateOf(false)
        private set
    var query by mutableStateOf("")
        private set
    var order by mutableStateOf(SourceOrder.Name)
        private set
    var reverse by mutableStateOf(false)
        private set
    var selectedKeys by mutableStateOf<Set<String>>(emptySet())
        private set
    private val sources = LinkedHashMap<String, ImportDraft.Source>()
    private var apps: List<AppEntry> = emptyList()
    private var job: Job? = null
    private var write: Job? = null
    var error by mutableStateOf<String?>(null)
        private set

    fun finish(back: () -> Unit) { scope.launch { write?.join(); if (error == null) back() } }

    fun start() {
        scope.launch {
            try {
                val (selection, rows) = loadRows()
                selection.forEach { sources[it.key] = it }
                selectedKeys = sources.keys.toSet()
                apps = rows
                visible = withContext(Dispatchers.Default) { projectSources(rows, query, order, reverse) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "读取应用失败"
            }
            loaded = true
        }
    }

    fun updateQuery(value: String) { if (value != query) { query = value; recompute() } }
    fun updateOrder(value: SourceOrder) { order = value; recompute() }
    fun toggleReverse() { reverse = !reverse; recompute() }

    fun toggle(row: AppEntry) {
        if (sources.remove(row.source.key) == null) sources[row.source.key] = row.source
        selectedKeys = sources.keys.toSet()
        val next = apps.filter { it.source.key in sources }.map { it.source } + sources.values
        val previous = write
        write = scope.launch {
            previous?.join()
            try { saveRows(next.distinctBy { it.key }); error = null }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "保存应用选择失败" }
        }
    }

    private fun recompute() {
        job?.cancel()
        val q = query
        val o = order
        val r = reverse
        val source = apps
        job = scope.launch {
            val out = withContext(Dispatchers.Default) { projectSources(source, q, o, r) }
            if (q == query && o == order && r == reverse) visible = out
        }
    }
}

@Composable
internal fun GuestAppPickerScreen(id: String, miuix: Boolean, blur: Boolean, export: Boolean = false, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = remember(id, export) {
        val drafts = GuestImportDrafts(context, id)
        PickerState(
            loadRows = {
                if (!export) drafts.load().applications to InstalledAppCatalog.load(context)
                else io.a10vm.runtime.VmService.guestExport(id) { operation, session ->
                    operation.draft().apps to operation.apps(checkNotNull(session) { "请先启动虚拟机" }).map {
                        AppEntry(it.source, 0, 0, it.icon)
                    }
                }
            },
            saveRows = { rows ->
                if (!export) drafts.save(drafts.load().selecting(ImportDraft.Category.Application, rows))
                else io.a10vm.runtime.VmService.guestExport(id) { operation, _ -> operation.updateDraft(operation.draft().copy(apps = rows)) }
            },
            scope = scope,
        )
    }
    val finish = { state.finish(back) }
    LaunchedEffect(Unit) { state.start() }
    var menu by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var search by remember { mutableStateOf(VmSearchStatus("搜索应用")) }
    if (miuix) MiuixAppPicker(blur, state, search, { status -> search = status; state.updateQuery(status.query) },
        menu, { menu = it }, finish)
    else MaterialAppPicker(blur, state, expanded, { expanded = it }, menu, { menu = it }, finish)
}

private fun appRows(
    state: PickerState, miuix: Boolean,
): LazyListScope.() -> Unit = {
    if (state.error != null) {
        item { if (miuix) BasicComponent(title = state.error.orEmpty()) else Text(state.error.orEmpty(), Modifier.padding(16.dp)) }
    } else if (!state.loaded) {
        item {
            if (miuix) MiuixPageLoading("正在读取应用…", Modifier.fillParentMaxSize())
            else PageLoadingIndicator("正在读取应用…", Modifier.fillParentMaxSize())
        }
    } else if (state.visible.isEmpty()) {
        item {
            if (miuix) BasicComponent(title = "没有匹配的应用") else Text("没有匹配的应用", Modifier.padding(16.dp))
        }
    } else {
        itemsIndexed(state.visible, key = { _, row -> row.source.key }) { index, row ->
            val checked by remember(row.source.key) { derivedStateOf { row.source.key in state.selectedKeys } }
            if (miuix) Card(
                modifier = Modifier.miuixCardInset(),
                onClick = { state.toggle(row) },
                pressFeedbackType = PressFeedbackType.Sink,
                showIndication = true,
            ) {
                BasicComponent(
                    title = row.source.label,
                    summary = row.source.key,
                    titleColor = BasicComponentDefaults.titleColor(
                        color = if (checked) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                    ),
                    startAction = { AppIcon(row, 40) },
                    endActions = {
                        if (checked) MiuixIcon(AppMiuixIcons.Ok, "已选择", tint = MiuixTheme.colorScheme.primary)
                    },
                )
            } else {
                val shape = when {
                    state.visible.size == 1 -> singleShape
                    index == 0 -> topShape
                    index == state.visible.lastIndex -> bottomShape
                    else -> middleShape
                }
                Card(
                    onClick = { state.toggle(row) },
                    modifier = Modifier.animateItem(),
                    shape = shape,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceBright),
                ) {
                    ListItem(
                        leadingContent = { AppIcon(row, 40) },
                        headlineContent = {
                            Text(row.source.label,
                                color = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                        },
                        supportingContent = { Text(row.source.key) },
                        trailingContent = {
                            if (checked) Icon(AppIcons.Check, "已选择", tint = MaterialTheme.colorScheme.primary)
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
            }
        }
    }
}

@Composable
private fun AppIcon(row: AppEntry, size: Int) {
    val packageName = row.source.key
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(null, row) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                (row.guestIcon?.invoke() ?: if (row.guestIcon == null) context.packageManager.getApplicationIcon(packageName) else null)
                    ?.toBitmap(size * 2, size * 2)?.asImageBitmap()
            }.getOrNull()
        }
    }
    val image = bitmap
    if (image != null) Image(image, null, Modifier.size(size.dp)) else Spacer(Modifier.size(size.dp))
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MaterialAppPicker(
    blur: Boolean, state: PickerState, expanded: Boolean, onExpanded: (Boolean) -> Unit,
    menu: Boolean, onMenu: (Boolean) -> Unit, back: () -> Unit,
) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val backdrop = rememberMaterial3BlurBackdrop(blur)
    val listState = rememberLazyListState()
    val searchState = rememberLazyListState()
    val content = appRows(state, false)
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            Column {
                LargeFlexibleTopAppBar(
                    modifier = Modifier.verseBoxMaterial3BlurEffect(backdrop),
                    windowInsets = TopAppBarDefaults.windowInsets.add(WindowInsets(left = 12.dp)),
                    title = { Text(PickerTitle) }, scrollBehavior = scroll,
                    navigationIcon = { IconButton(onClick = back) { Icon(AppIcons.ArrowBack, "返回") } },
                    actions = {
                        Box {
                            IconButton(onClick = { onMenu(true) }) { Icon(AppIcons.Filter, "排序") }
                            DropdownMenuPopup(expanded = menu, onDismissRequest = { onMenu(false) }) {
                                DropdownMenuGroup(shapes = MenuDefaults.groupShape(index = 0, count = 2)) {
                                    SourceOrder.entries.forEachIndexed { index, option ->
                                        SelectableDropdownMenuItem(
                                            selected = state.order == option,
                                            onClick = { state.updateOrder(option); onMenu(false) },
                                            text = { Text(option.text) },
                                            selectedLeadingIcon = {
                                                Icon(AppIcons.Check, null, Modifier.size(MenuDefaults.LeadingIconSize))
                                            },
                                            shapes = MenuDefaults.itemShape(index = index, count = SourceOrder.entries.size),
                                        )
                                    }
                                }
                                Spacer(Modifier.height(MenuDefaults.GroupSpacing))
                                DropdownMenuGroup(shapes = MenuDefaults.groupShape(index = 1, count = 2)) {
                                    CheckableDropdownMenuItem(
                                        text = { Text("反向排序") },
                                        checked = state.reverse,
                                        checkedLeadingIcon = {
                                            Icon(AppIcons.Check, null, Modifier.size(MenuDefaults.LeadingIconSize))
                                        },
                                        onCheckedChange = { state.toggleReverse(); onMenu(false) },
                                        shapes = MenuDefaults.itemShape(index = 0, count = 1),
                                    )
                                }
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = backdrop.getMaterial3AppBarColor(),
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        scrolledContainerColor = backdrop.getMaterial3AppBarColor(),
                    ),
                )
                VmSearchBarHost(state.query, state::updateQuery, expanded, onExpanded, Modifier.fillMaxWidth()) { bottom ->
                    LazyColumn(
                        state = searchState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp + bottom),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        content = content,
                    )
                }
            }
        },
        floatingActionButton = {
            SmallExtendedFloatingActionButton(
                modifier = Modifier.padding(bottom = 16.dp),
                icon = { Icon(AppIcons.Check, null) }, text = { Text("确认") }, onClick = back,
            )
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .then(backdrop?.let { Modifier.layerBackdrop(it) } ?: Modifier),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = padding.calculateTopPadding(),
                bottom = padding.calculateBottomPadding() + 96.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            content = content,
        )
    }
}

@Composable
private fun MiuixAppPicker(
    blur: Boolean, state: PickerState, search: VmSearchStatus, onSearch: (VmSearchStatus) -> Unit,
    menu: Boolean, onMenu: (Boolean) -> Unit, back: () -> Unit,
) {
    val content = appRows(state, true)
    BackHandler { if (!search.isCollapsed()) onSearch(search.copy(stage = VmSearchStatus.Stage.Collapsing)) else back() }
    Box {
        MiuixSettingsScaffold(
            title = PickerTitle,
            enableBlur = blur,
            closeButton = true,
            belowTopBar = { MiuixVmSearchTopBarField(search, onStatusChange = onSearch) },
            topBarActions = {
                Box {
                    MiuixIconButton(onClick = { onMenu(true) }, holdDownState = menu) {
                        MiuixIcon(AppMiuixIcons.Tune, "排序")
                    }
                    WindowListPopup(show = menu, alignment = PopupPositionProvider.Align.End,
                        onDismissRequest = { onMenu(false) }) {
                        ListPopupColumn {
                            val size = SourceOrder.entries.size + 1
                            SourceOrder.entries.forEachIndexed { index, option ->
                                DropdownImpl(text = option.text, optionSize = size,
                                    isSelected = state.order == option, index = index,
                                    onSelectedIndexChange = { state.updateOrder(option); onMenu(false) })
                            }
                            HorizontalDivider()
                            DropdownImpl(text = "反向排序", optionSize = size,
                                isSelected = state.reverse, index = SourceOrder.entries.size,
                                onSelectedIndexChange = { state.toggleReverse(); onMenu(false) })
                        }
                    }
                }
                MiuixIconButton(onClick = back) { MiuixIcon(AppMiuixIcons.Ok, "确认") }
            },
        ) {
            if (!search.shouldExpand()) content(this)
        }
        MiuixVmSearchSurface(search, onSearch) {
            val listState = rememberLazyListState()
            LaunchedEffect(state.query) { listState.scrollToItem(0) }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().imePadding(),
                contentPadding = PaddingValues(top = MiuixListMetrics.SectionGap, bottom = 16.dp + MiuixListMetrics.SectionGap),
                verticalArrangement = Arrangement.spacedBy(MiuixListMetrics.SectionGap),
                content = content,
            )
        }
    }
}
