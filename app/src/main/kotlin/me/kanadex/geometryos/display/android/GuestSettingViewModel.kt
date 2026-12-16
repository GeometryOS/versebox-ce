// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.display.android

import android.content.Context
import android.net.Uri
import io.a10vm.records.RecordCollector
import io.a10vm.records.RecordKind
import io.a10vm.records.RecordStatus
import java.io.File
import me.kanadex.geometryos.recovery.RecoveryImages
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import io.a10vm.ui.settings.rememberAppPreferences
import io.a10vm.ui.settings.AppPreferences
import me.kanadex.geometryos.shared.vmsettings.GuestSetting
import me.kanadex.geometryos.shared.vmsettings.GuestSettingOption
import me.kanadex.geometryos.shared.vmsettings.GuestSettings
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import io.a10vm.runtime.VmDevice

import io.a10vm.ui.verse.AppState
import io.a10vm.ui.verse.LocalAppState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kanadex.geometryos.display.DisplayChangePolicy
import me.kanadex.geometryos.display.HostDisplay
import me.kanadex.geometryos.display.VmDisplayTexts

@Composable
internal fun rememberGuestSettingsHost(): HostDisplay {
    val context = androidx.compose.ui.platform.LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(context, configuration) { DisplaySettings.hostDisplay(context) }
}

@Composable
internal fun guestSettingSummary(device: VmDevice?, setting: GuestSetting): String {
    val defaults by rememberAppPreferences().guestDefaults.collectAsStateWithLifecycle()
    val host = rememberGuestSettingsHost()
    return device?.let { setting.summary(setting.resolve(GuestSettings.selection(it, setting), defaults), host) }.orEmpty()
}

/**
 * 分辨率设置页的视图状态。**没有 Compose 类型**（`docs/ui-rework/02` §1）。
 *
 * 页面只需要三件事：画 [options]（单选列表）、按 [restartPrompt] 决定弹不弹「重启」、
 * 按 [working] 决定盖不盖「正在进行中，请稍候...」。
 */
internal data class GuestSettingState(
    val recovery: RecoveryPanel? = null,
    val customText: String = "",
    val canSaveCustom: Boolean = false,
    val selected: String? = null,
    /** 只有被点的那一行处于保存中；其余行保持原样，避免整列一起变灰。 */
    val savingToken: String? = null,
    val options: List<GuestSettingOption> = emptyList(),
    /** 需要重启才能生效：非空 = 页面要显示「重启」对话框。 */
    val restartPrompt: Boolean = false,
    /** 关机收尾中：页面盖加载框，文案固定 [VmDisplayTexts.IN_PROGRESS]。 */
    val working: Boolean = false,
    /** 关机完成：页面据此退出本页 + 虚拟机设置页、回到主页虚拟机 tab、再按标准流程启动。 */
    val restartCompleted: Boolean = false,
    val error: String? = null,
)

private data class GuestSettingDerivation(val token: String, val options: List<GuestSettingOption>)

internal data class RecoveryPanel(val groups: List<Group>, val missing: Boolean) {
    data class Group(val title: String, val items: List<GuestSettingOption>)

    companion object {
        const val IMPORT = "导入 Recovery 镜像"
        const val LOADING = "正在读取 Recovery…"
        const val GUIDE = "仅支持与当前应用使用相同运行程序的 VerseBox 镜像，不能直接使用手机的 Recovery。可在全局默认设置或单台虚拟机的运行设置中选择镜像。"
        const val EMPTY = "尚未导入镜像，点右上角可选择兼容的 VerseBox .img 文件。"
        const val MISSING = "所选镜像已丢失，请重新导入或选择其他镜像。"

        fun create(images: List<RecoveryImages.Image>, effective: String, options: List<GuestSettingOption>): RecoveryPanel {
            val follow = options.filter { it.token == GuestSettings.FOLLOW }
            val groups = buildList {
                if (follow.isNotEmpty()) add(Group("", follow))
                for (builtin in listOf(true, false)) {
                    val rows = images.filter { it.builtin == builtin }.map { image ->
                        GuestSettingOption(image.token, RecoveryImages.title(image.token),
                            if (builtin) "内置 · ARM64" else "%.1f MiB".format(image.size / 1048576.0))
                    }
                    add(Group(if (builtin) "内置 Recovery" else "已导入", rows))
                }
            }
            return RecoveryPanel(groups, images.none { it.token == effective })
        }
    }
}

/** 分辨率设置页的全部动作。 */
internal sealed interface GuestSettingAction {
    data object RefreshRecovery : GuestSettingAction
    data class ImportRecovery(val uri: Uri) : GuestSettingAction
    data class Select(val token: String) : GuestSettingAction
    data class EditCustom(val text: String) : GuestSettingAction
    data object SaveCustom : GuestSettingAction
    data object ConfirmRestart : GuestSettingAction
    data object CancelRestart : GuestSettingAction
    data object ConsumeRestartCompleted : GuestSettingAction
    data object DismissError : GuestSettingAction
}

/**
 * 分辨率设置的唯一逻辑实现，Miuix 与 Material 3 两个页面共用（`docs/ui-rework/02` §3）。
 *
 * 三件事只在这里做一次：
 * 1. **写库**（经 `AppState.setGuestSetting` → `VmRegistry.setGuestSetting`，读回自证 + 审计 + 记录）；
 * 2. **判定要不要重启**（`DisplayChangePolicy`，唯一判据；页面不许自己写 if）；
 * 3. **关机时序**：`AppState.stop` 是同一条标准关机入口，之后只等"回到空闲"，
 *    绝不在这里接管启动——启动由页面按标准 `VmActions.launch` 发起（见 `docs/display-settings/02` 时序图）。
 */
internal class GuestSettingViewModel(
    private val context: Context,
    private val appState: AppState,
    private val vmId: String?,
    private val setting: GuestSetting,
    private val host: HostDisplay,
    private val scope: CoroutineScope,
) {
    private companion object {
        /** 等关机真正结束的上限：与 `AppState.stop` 的任务卡片清理同一个量级。 */
        const val STOP_TIMEOUT_MILLIS = 90_000L
        const val STOP_POLL_MILLIS = 200L
    }

    private val preferences = AppPreferences.get(context)
    private val _state = MutableStateFlow(GuestSettingState())
    private val images = MutableStateFlow<List<RecoveryImages.Image>?>(null)
    private val library by lazy { RecoveryImages(File(context.filesDir, "recovery")) { context.assets.open(it) } }
    val state: StateFlow<GuestSettingState> = _state.asStateFlow()

    init {
        scope.launch {
            combine(appState.devices, preferences.guestDefaults, images) { devices, defaults, rows ->
                val device = devices.firstOrNull { it.id == vmId }
                if (vmId != null && device == null) return@combine null
                val token = if (device == null) setting.globalToken(defaults[setting.key])
                else setting.selectedToken(GuestSettings.selection(device, setting))
                val options = setting.options(host, defaults, device != null)
                GuestSettingDerivation(token, options) to rows?.let { RecoveryPanel.create(it, setting.resolve(token, defaults), options) }
            }
                // 列表只在选中值或选项内容真的变了才重建；单行保存不再触发整页重排。
                .distinctUntilChanged()
                .collect { result ->
                    _state.update { it.copy(selected = result?.first?.token, options = result?.first?.options.orEmpty(),
                        recovery = result?.second) }
                }
        }
    }

    fun dispatch(action: GuestSettingAction) {
        when (action) {
            GuestSettingAction.RefreshRecovery -> loadImages(null)
            is GuestSettingAction.ImportRecovery -> loadImages(action.uri)
            is GuestSettingAction.Select -> select(action.token)
            is GuestSettingAction.EditCustom -> _state.update {
                it.copy(customText = action.text, canSaveCustom = setting.customToken(action.text) != null)
            }
            GuestSettingAction.SaveCustom -> setting.customToken(_state.value.customText)?.let(::select)
            GuestSettingAction.ConfirmRestart -> confirmRestart()
            GuestSettingAction.CancelRestart -> _state.update { it.copy(restartPrompt = false) }
            GuestSettingAction.ConsumeRestartCompleted -> _state.update { it.copy(restartCompleted = false) }
            GuestSettingAction.DismissError -> _state.update { it.copy(error = null) }
        }
    }

    private var loading: kotlinx.coroutines.Job? = null

    private fun loadImages(uri: Uri?) {
        if (setting !== GuestSettings.recovery || state.value.working) return
        loading?.cancel()
        if (uri != null) _state.update { it.copy(working = true) }
        loading = scope.launch {
            try {
                images.value = withContext(Dispatchers.IO) {
                    if (uri != null) {
                        val started = System.currentTimeMillis()
                        val result = runCatching {
                            checkNotNull(context.contentResolver.openInputStream(uri)) { "无法打开镜像" }
                                .use(library::importImage)
                        }
                        val detail = result.fold({ "已导入 " + RecoveryImages.title(it) },
                            { "Recovery 导入失败，" + (it.message ?: "请检查镜像格式") })
                        RecordCollector.recordMeta(context, "recovery", RecoveryImages.TITLE, "", null, 0,
                            RecordKind.RECOVERY_IMPORT, if (result.isSuccess) RecordStatus.SUCCESS else RecordStatus.FAILED,
                            detail, started, listOf(detail), result.exceptionOrNull())
                        result.getOrThrow()
                    }
                    library.list()
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                _state.update { it.copy(error = failure.message ?: "无法读取 Recovery 镜像，请检查文件") }
            } finally {
                if (uri != null) _state.update { it.copy(working = false) }
            }
        }
    }

    private fun select(token: String) {
        if (setting === GuestSettings.recovery && token != GuestSettings.FOLLOW &&
            images.value?.none { it.token == token } != false) return
        val snapshot = _state.value
        if (snapshot.savingToken != null || snapshot.working || snapshot.restartPrompt || snapshot.selected == token) return
        _state.update { it.copy(savingToken = token, error = null) }
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                if (vmId == null) preferences.setGuestDefault(setting.key, token)
                else appState.setGuestSetting(vmId, setting, token)
            }
            val needsRestart = saved && setting.requiresRestart && vmId != null && appState.runtime(vmId).let {
                DisplayChangePolicy.requiresRestart(it.running, it.busy, it.stopping)
            }
            _state.update {
                it.copy(savingToken = null, restartPrompt = needsRestart, error = VmDisplayTexts.SAVE_FAILED.takeUnless { saved })
            }
        }
    }

    /**
     * 用户点了「确定」：走**标准关机**，把加载框盖到关机结束为止。
     *
     * 这里**不做**任何"顺便把虚拟机重新拉起来"的动作：启动由页面在收到
     * [GuestSettingState.restartCompleted] 之后按标准入口 `VmActions.launch` 发起。
     * 这样启动过程仍然由启动页（FullscreenActivity）呈现，不会被这个加载框接管
     * （`docs/display-settings/02` §3 时序）。
     */
    private fun confirmRestart() {
        val vmId = vmId ?: return
        _state.update { it.copy(restartPrompt = false, working = true) }
        appState.stop(vmId)
        scope.launch {
            val deadline = System.currentTimeMillis() + STOP_TIMEOUT_MILLIS
            while (System.currentTimeMillis() < deadline) {
                val runtime = appState.runtime(vmId)
                if (io.a10vm.ui.vm.VmActions.settled(runtime)) {
                    _state.update { it.copy(working = false, restartCompleted = true) }
                    return@launch
                }
                delay(STOP_POLL_MILLIS)
            }
            // 超时：撤掉加载框、留在本页并提示。不启动、不跳转。
            _state.update { it.copy(working = false, error = VmDisplayTexts.STOP_TIMEOUT) }
        }
    }
}

@Composable
internal fun rememberGuestSettingViewModel(vmId: String?, setting: GuestSetting): GuestSettingViewModel {
    val appState = LocalAppState.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val host = rememberGuestSettingsHost()
    return remember(appState, context, scope, vmId, setting, host) {
        GuestSettingViewModel(context, appState, vmId, setting, host, scope)
    }
}
