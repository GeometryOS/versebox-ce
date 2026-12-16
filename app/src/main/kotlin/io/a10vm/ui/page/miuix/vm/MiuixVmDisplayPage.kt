// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.page.miuix.vm

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import me.kanadex.geometryos.display.android.RecoveryPanel
import me.kanadex.geometryos.recovery.RecoveryImages
import androidx.compose.foundation.lazy.items
import io.a10vm.ui.icons.AppIcons
import io.a10vm.ui.page.miuix.widgets.MiuixPageLoading
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.a10vm.ui.icons.AppMiuixIcons
import io.a10vm.ui.navigation.LocalNavigator
import io.a10vm.ui.navigation.Route
import io.a10vm.ui.page.miuix.widgets.MiuixBlockingLoadingDialog
import io.a10vm.ui.page.miuix.widgets.MiuixConfirmDialog
import io.a10vm.ui.page.miuix.widgets.MiuixNoticeDialog
import io.a10vm.ui.page.miuix.widgets.MiuixSettingsScaffold
import io.a10vm.ui.page.miuix.widgets.miuixSection
import io.a10vm.ui.vm.VmActions
import io.a10vm.ui.verse.LocalAppState
import me.kanadex.geometryos.display.VmDisplayTexts
import me.kanadex.geometryos.shared.vmsettings.GuestSettings
import me.kanadex.geometryos.display.android.rememberGuestSettingsHost
import io.a10vm.ui.settings.rememberAppPreferences
import androidx.compose.ui.Modifier
import io.a10vm.ui.page.miuix.widgets.MiuixTipCard
import io.a10vm.ui.page.miuix.widgets.miuixCardInset
import me.kanadex.geometryos.display.android.GuestSettingAction
import me.kanadex.geometryos.display.android.rememberGuestSettingViewModel
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 分辨率（Miuix 分支）。
 *
 * 版式与「新建虚拟机 → 安卓版本」的选择页**逐项相同**：页面标题就是「分辨率」，
 * 一个 [miuixSection] 里若干 [BasicComponent]，选中项在 `endActions` 打一个库的 [Icon] 勾。
 * 没有额外说明文字、没有分组副标题、没有自己拼的行。
 *
 * 两个分支共用 [me.kanadex.geometryos.display.android.GuestSettingViewModel]：
 * 页面只 `collectAsStateWithLifecycle()` + `dispatch(...)`（docs/ui-rework/02 §3）。
 */
@Composable
fun MiuixVmDisplayPage(id: String?, useBlur: Boolean, settingKey: String? = GuestSettings.resolution.key, manage: Boolean = false) {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val appState = LocalAppState.current
    val setting = settingKey?.let { GuestSettings.find(it) ?: return }
    if (id == null && setting?.canFollowGlobal == false) return
    val viewModel = setting?.let { rememberGuestSettingViewModel(id, it) }
    val state = viewModel?.state?.collectAsStateWithLifecycle()?.value
    val title = if (manage) RecoveryImages.TITLE else setting?.title ?: GuestSettings.GLOBAL_TITLE
    val introduction = when {
        manage -> RecoveryPanel.GUIDE
        setting == null -> GuestSettings.GLOBAL_INTRODUCTION
        else -> setting.introduction
    }
    val recovery = setting === GuestSettings.recovery
    val picker = if (recovery) rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel?.dispatch(GuestSettingAction.ImportRecovery(uri))
    } else null
    if (recovery) LifecycleResumeEffect(viewModel) {
        viewModel?.dispatch(GuestSettingAction.RefreshRecovery)
        onPauseOrDispose { }
    }
    val defaults by rememberAppPreferences().guestDefaults.collectAsStateWithLifecycle()
    val host = rememberGuestSettingsHost()

    // 关机收尾完成：**先**退出两级页面并回到主页虚拟机 tab，**再**按标准入口启动。
    // 顺序不能反：先启动会把启动页盖在本页之上，用户按返回回到的是一张已经没用的设置页。
    // 也不在这里接管启动过程——启动页（FullscreenActivity）必须是用户看到的那一屏
    // （docs/display-settings/02 §3）。
    LaunchedEffect(state?.restartCompleted) {
        if (state?.restartCompleted != true || id == null) return@LaunchedEffect
        viewModel.dispatch(GuestSettingAction.ConsumeRestartCompleted)
        navigator.popUntil { key -> key is Route.Main }
        appState.requestVmTab()
        val device = appState.device(id) ?: return@LaunchedEffect
        VmActions.launch(context, appState, device, appState.runtime(id))
    }

    MiuixSettingsScaffold(
        title = title,
        enableBlur = useBlur,
        showBackButton = true,
        topBarActions = {
            if (picker != null) IconButton(onClick = { picker.launch(arrayOf("*/*")) }) {
                Icon(AppIcons.Download, contentDescription = RecoveryPanel.IMPORT)
            }
        },
    ) {
        introduction?.let { text ->
            item { MiuixTipCard(text = text, modifier = Modifier.miuixCardInset()) }
        }
        if (setting == null) {
            // 全局页按注册分类分组：同一分类下的设置共用一个小标题。
            GuestSettings.globalByCategory.forEach { (category, entries) ->
                miuixSection(category.title) {
                    entries.forEach { entry ->
                        BasicComponent(
                            title = entry.title,
                            summary = entry.summary(entry.globalToken(defaults[entry.key]), host),
                            onClick = { navigator.push(Route.GuestSetting(entry.key)) },
                        )
                    }
                }
            }
        } else if (recovery && state != null) {
            val panel = state.recovery
            if (panel == null && state.error == null) item {
                MiuixPageLoading(RecoveryPanel.LOADING, Modifier.fillParentMaxSize())
            }
            if (!manage && panel?.missing == true) item {
                MiuixTipCard(text = RecoveryPanel.MISSING, modifier = Modifier.miuixCardInset())
            }
            panel?.groups?.forEach { group ->
                if (group.title.isNotEmpty()) item(key = "recovery-" + group.title) { SmallTitle(text = group.title) }
                if (group.items.isEmpty()) miuixSection { BasicComponent(title = RecoveryPanel.EMPTY) }
                items(group.items, key = { it.token }) { option ->
                    Card(modifier = Modifier.animateItem().miuixCardInset()) {
                        if (manage) BasicComponent(title = option.title, summary = option.summary)
                        else BasicComponent(
                            title = option.title,
                            summary = option.summary,
                            enabled = state.savingToken != option.token,
                            onClick = { viewModel.dispatch(GuestSettingAction.Select(option.token)) },
                            endActions = {
                                if (option.token == state.selected) Icon(AppMiuixIcons.Ok,
                                    contentDescription = "已选择", tint = MiuixTheme.colorScheme.primary)
                            },
                        )
                    }
                }
            }
        } else if (state != null) miuixSection {
            state.options.forEach { option ->
                BasicComponent(
                    title = option.title,
                    summary = option.summary,
                    enabled = state.savingToken != option.token,
                    onClick = { viewModel.dispatch(GuestSettingAction.Select(option.token)) },
                    endActions = {
                        if (option.token == state.selected) {
                            Icon(
                                imageVector = AppMiuixIcons.Ok,
                                contentDescription = "已选择",
                                tint = MiuixTheme.colorScheme.primary,
                            )
                        }
                    },
                )
            }
        }
        if (state != null) setting.customInput?.let { input ->
            miuixSection(input.label) {
                TextField(value = state.customText, onValueChange = { viewModel.dispatch(GuestSettingAction.EditCustom(it)) }, label = input.label)
                BasicComponent(title = "保存", enabled = state.canSaveCustom && state.savingToken == null,
                    onClick = { viewModel.dispatch(GuestSettingAction.SaveCustom) })
            }
        }
    }

    if (state == null) return

    // 「重启」：标题/正文/积极/消极按钮全部来自策略库，两个分支一字不差。
    MiuixConfirmDialog(
        show = state.restartPrompt,
        title = VmDisplayTexts.RESTART_TITLE,
        message = VmDisplayTexts.RESTART_MESSAGE,
        confirmText = VmDisplayTexts.RESTART_CONFIRM,
        dismissText = VmDisplayTexts.RESTART_LATER,
        onConfirm = { viewModel.dispatch(GuestSettingAction.ConfirmRestart) },
        onDismissRequest = { viewModel.dispatch(GuestSettingAction.CancelRestart) },
    )

    // 关机收尾的加载框：文案只说「正在进行中，请稍候...」，不冒充启动进度。
    MiuixBlockingLoadingDialog(visible = state.working, text = VmDisplayTexts.IN_PROGRESS)

    state.error?.let { message ->
        MiuixNoticeDialog(
            show = true,
            title = title,
            message = message,
            confirmText = "好",
            onDismissRequest = { viewModel.dispatch(GuestSettingAction.DismissError) },
        )
    }
}
