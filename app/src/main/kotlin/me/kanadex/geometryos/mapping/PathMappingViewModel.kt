// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.mapping

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.a10vm.runtime.VmRegistry
import io.a10vm.ui.verse.AppState
import io.a10vm.ui.verse.LocalAppState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// 路径映射两个页面的视图状态与动作：列表页（增删、刷新、权限）与编辑页（填写、校验、提交）。
// 页面只渲染 State、只发 Action；落库、建链、审计与记录都在 PathMappingOperation。

internal data class PathMappingState(
    val rules: List<PathMappingRule> = emptyList(),
    val isLoading: Boolean = true,
    val refreshing: Boolean = false,
    val canEdit: Boolean = true,
    val permissionGranted: Boolean = true,
    val error: String? = null,
    val message: String? = null,
    val pendingDelete: PathMappingRule? = null,
    val working: Boolean = false,
) {
    val isEmpty: Boolean get() = !isLoading && rules.isEmpty()
    val blockedReason: String? get() = when {
        !permissionGranted -> "需要「所有文件访问」权限才能把宿主目录交给虚拟机"
        !canEdit -> "虚拟机正在启动，稍后再改路径映射"
        else -> null
    }
}

internal sealed interface PathMappingListAction {
    data object Refresh : PathMappingListAction
    data class RequestDelete(val rule: PathMappingRule) : PathMappingListAction
    data object ConfirmDelete : PathMappingListAction
    data object DismissDelete : PathMappingListAction
    data object DismissMessage : PathMappingListAction
}

internal class PathMappingListViewModel(
    private val context: Context,
    private val appState: AppState,
    private val vmId: String,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(PathMappingState())
    val state: StateFlow<PathMappingState> = _state.asStateFlow()

    init {
        refresh()
        // 注册表每次写入都会 +1：规则的增删改（包括同进程其它页面发起的）在这里被看见，
        // 列表因此是实时刷新的，不依赖"新建完手动再刷一次"。
        scope.launch {
            VmRegistry.get(context).revision.drop(1).collect { load(announce = false) }
        }
        scope.launch {
            appState.runtimes.collect { runtimes ->
                val runtime = runtimes[vmId]
                // 启动准备阶段正在重建 rootfs，这时改规则会和重放抢同一个目录。
                _state.update { it.copy(canEdit = runtime == null || !runtime.busy || runtime.running) }
            }
        }
    }

    fun dispatch(action: PathMappingListAction) {
        when (action) {
            PathMappingListAction.Refresh -> refresh()
            is PathMappingListAction.RequestDelete -> _state.update { it.copy(pendingDelete = action.rule) }
            PathMappingListAction.DismissDelete -> _state.update { it.copy(pendingDelete = null) }
            PathMappingListAction.DismissMessage -> _state.update { it.copy(message = null, error = null) }
            PathMappingListAction.ConfirmDelete -> confirmDelete()
        }
    }

    fun refresh() = load(announce = true)

    private fun load(announce: Boolean) {
        if (announce) {
            _state.update { it.copy(isLoading = it.rules.isEmpty(), refreshing = it.rules.isNotEmpty()) }
        }
        scope.launch {
            val device = withContext(Dispatchers.IO) { VmRegistry.get(context).find(vmId) }
            if (device == null) {
                _state.update { it.copy(isLoading = false, refreshing = false, error = "这台虚拟机已不存在") }
                return@launch
            }
            val rules = withContext(Dispatchers.IO) { PathMappingOperation(context, device).list() }
            val granted = HostFolderAccess.isGranted(context)
            _state.update {
                it.copy(rules = rules, isLoading = false, refreshing = false, permissionGranted = granted, error = null)
            }
        }
    }

    private fun confirmDelete() {
        val rule = _state.value.pendingDelete ?: return
        if (_state.value.working) return
        _state.update { it.copy(pendingDelete = null, working = true) }
        scope.launch {
            val device = withContext(Dispatchers.IO) { VmRegistry.get(context).find(vmId) }
            if (device == null) {
                _state.update { it.copy(working = false, error = "这台虚拟机已不存在") }
                return@launch
            }
            val result = withContext(Dispatchers.IO) { PathMappingOperation(context, device).delete(rule.id) }
            val rules = withContext(Dispatchers.IO) { PathMappingOperation(context, device).list() }
            _state.update {
                it.copy(
                    working = false,
                    rules = rules,
                    message = result.exceptionOrNull()?.message ?: "已删除路径映射 " + rule.name,
                )
            }
        }
    }
}

internal data class PathMappingEditorState(
    val ruleId: String? = null,
    val name: String = "",
    val hostPath: String = "",
    val guestDirectory: String = "",
    val permissionGranted: Boolean = true,
    val loaded: Boolean = false,
    val working: Boolean = false,
    val rejection: String? = null,
    val error: String? = null,
    val saved: Boolean = false,
) {
    val isNew: Boolean get() = ruleId == null
    val canSubmit: Boolean get() = loaded && !working && hostPath.isNotBlank() && guestDirectory.isNotBlank()
    val linkSummary: String get() = if (guestDirectory.isBlank()) "未选择" else guestDirectory
    val hostSummary: String get() = hostPath.ifBlank { "未选择" }
}

internal sealed interface PathMappingEditorAction {
    data class SetName(val value: String) : PathMappingEditorAction
    data class SetHostPath(val value: String) : PathMappingEditorAction
    data class SetGuestDirectory(val value: String) : PathMappingEditorAction
    data object Submit : PathMappingEditorAction
    data object Reload : PathMappingEditorAction
    data object DismissRejection : PathMappingEditorAction
    data object DismissError : PathMappingEditorAction
}

internal class PathMappingEditorViewModel(
    private val context: Context,
    private val vmId: String,
    private val ruleId: String?,
    private val scope: CoroutineScope,
) {
    private val store = PathMappingDraftStore(context, vmId)
    private var saveJob: kotlinx.coroutines.Job? = null
    private val _state = MutableStateFlow(PathMappingEditorState(ruleId = ruleId))
    val state: StateFlow<PathMappingEditorState> = _state.asStateFlow()

    init { reload() }

    fun dispatch(action: PathMappingEditorAction) {
        when (action) {
            is PathMappingEditorAction.SetName -> update { it.copy(name = action.value) }
            // 两个路径都要立刻落盘：接下来可能马上跳去系统选择器或内建选择器，回来要读到它们。
            is PathMappingEditorAction.SetHostPath -> update(immediate = true) { it.copy(hostPath = action.value) }
            is PathMappingEditorAction.SetGuestDirectory -> update(immediate = true) { it.copy(guestDirectory = action.value) }
            PathMappingEditorAction.Reload -> reload()
            PathMappingEditorAction.Submit -> submit()
            PathMappingEditorAction.DismissRejection -> _state.update { it.copy(rejection = null) }
            PathMappingEditorAction.DismissError -> _state.update { it.copy(error = null) }
        }
    }

    /**
     * 进页面时恢复草稿。
     *
     * 草稿按实例保存，所以只认同一个 ruleId：新建页读到编辑中的草稿会覆盖掉它，
     * 反过来编辑另一条规则也不能沿用上一条的内容。
     */
    fun reload() {
        _state.update { it.copy(loaded = false) }
        scope.launch {
            val device = withContext(Dispatchers.IO) { VmRegistry.get(context).find(vmId) }
            val draft = withContext(Dispatchers.IO) { store.load() }
            val granted = HostFolderAccess.isGranted(context)
            val existing = if (device == null || ruleId == null) null else withContext(Dispatchers.IO) {
                PathMappingOperation(context, device).list().firstOrNull { it.id == ruleId }
            }
            val usable = draft.takeIf { it.ruleId == ruleId && !it.isEmpty }
            val seed = usable ?: existing?.let {
                PathMappingDraftStore.Draft(it.id, it.name, it.hostPath, it.guestDirectory)
            } ?: PathMappingDraftStore.Draft(ruleId = ruleId)
            _state.update {
                PathMappingEditorState(
                    ruleId = ruleId,
                    name = seed.name,
                    hostPath = seed.hostPath,
                    guestDirectory = seed.guestDirectory,
                    permissionGranted = granted,
                    loaded = true,
                    error = if (device == null) "这台虚拟机已不存在" else null,
                )
            }
        }
    }

    private fun update(immediate: Boolean = false, change: (PathMappingEditorState) -> PathMappingEditorState) {
        _state.update(change)
        persist(immediate)
    }

    private fun persist(immediate: Boolean = false) {
        val snapshot = _state.value
        if (!snapshot.loaded) return
        val draft = PathMappingDraftStore.Draft(snapshot.ruleId, snapshot.name, snapshot.hostPath, snapshot.guestDirectory)
        // 每次按键都写盘会把 IO 线程打满；合并到 300 毫秒一次，离开本页前必有一次落盘。
        saveJob?.cancel()
        saveJob = scope.launch {
            if (!immediate) kotlinx.coroutines.delay(300)
            withContext(Dispatchers.IO) { runCatching { store.save(draft) } }
        }
    }

    private fun submit() {
        val snapshot = _state.value
        if (!snapshot.canSubmit) {
            _state.update { it.copy(rejection = "请先把宿主目录与虚拟机目录都选好") }
            return
        }
        if (!snapshot.permissionGranted) {
            _state.update { it.copy(rejection = "需要「所有文件访问」权限，链接才能指向宿主目录") }
            return
        }
        PathMappingPolicy.hostPathProblem(snapshot.hostPath)?.let { problem ->
            _state.update { it.copy(rejection = problem) }
            return
        }
        _state.update { it.copy(working = true, error = null) }
        scope.launch {
            val device = withContext(Dispatchers.IO) { VmRegistry.get(context).find(vmId) }
            if (device == null) {
                _state.update { it.copy(working = false, error = "这台虚拟机已不存在") }
                return@launch
            }
            val operation = PathMappingOperation(context, device)
            val result = withContext(Dispatchers.IO) {
                if (ruleId == null) operation.create(snapshot.name, snapshot.hostPath, snapshot.guestDirectory)
                else operation.update(ruleId, snapshot.name, snapshot.hostPath, snapshot.guestDirectory)
            }
            result.exceptionOrNull()?.let { failure ->
                // 冲突、重名、上限都在提交这一刻判定，选择器不做业务判断。
                _state.update { it.copy(working = false, rejection = failure.message ?: "保存路径映射失败") }
                return@launch
            }
            withContext(Dispatchers.IO) { runCatching { store.clear() } }
            _state.update { it.copy(working = false, saved = true) }
        }
    }
}

@Composable
internal fun rememberPathMappingListViewModel(vmId: String): PathMappingListViewModel {
    val context = androidx.compose.ui.platform.LocalContext.current
    val appState = LocalAppState.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    return remember(appState, context, scope, vmId) {
        PathMappingListViewModel(context, appState, vmId, scope)
    }
}

@Composable
internal fun rememberPathMappingEditorViewModel(vmId: String, ruleId: String?): PathMappingEditorViewModel {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    return remember(context, scope, vmId, ruleId) {
        PathMappingEditorViewModel(context, vmId, ruleId, scope)
    }
}
