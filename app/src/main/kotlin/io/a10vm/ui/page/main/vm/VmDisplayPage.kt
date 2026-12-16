// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.page.main.vm

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import me.kanadex.geometryos.display.android.RecoveryPanel
import me.kanadex.geometryos.recovery.RecoveryImages
import io.a10vm.ui.page.main.widget.setting.ExpressiveBackButton
import io.a10vm.ui.page.main.widget.setting.BaseWidget
import io.a10vm.ui.page.main.widget.setting.PageLoadingIndicator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.a10vm.ui.icons.AppIcons
import io.a10vm.ui.navigation.LocalNavigator
import io.a10vm.ui.navigation.Route
import io.a10vm.ui.page.main.widget.setting.BlockingLoadingIndicator
import io.a10vm.ui.page.main.widget.setting.RadioButtonWidget
import io.a10vm.ui.page.main.widget.setting.SegmentedColumn
import io.a10vm.ui.theme.getMaterial3AppBarColor
import top.yukonga.miuix.kmp.blur.layerBackdrop
import io.a10vm.ui.theme.rememberMaterial3BlurBackdrop
import io.a10vm.ui.theme.verseBoxMaterial3BlurEffect
import io.a10vm.ui.vm.VmActions
import io.a10vm.ui.verse.LocalAppState
import me.kanadex.geometryos.display.VmDisplayTexts
import me.kanadex.geometryos.shared.vmsettings.GuestSettings
import me.kanadex.geometryos.display.android.rememberGuestSettingsHost
import io.a10vm.ui.settings.rememberAppPreferences
import io.a10vm.ui.page.main.widget.card.InfoTipCard
import io.a10vm.ui.page.main.widget.setting.NavigationItemWidget
import me.kanadex.geometryos.display.android.GuestSettingAction
import me.kanadex.geometryos.display.android.rememberGuestSettingViewModel

/**
 * 分辨率（Material 3 Expressive 分支）。
 *
 * 单选列表用组件库的 [RadioButtonWidget]（`BaseWidget` + M3 `RadioButton`，语义 Role.RadioButton，
 * 对勾/圆点与底色都由库画）；页面不手写选择行、不自己画选中态。
 *
 * 与 Miuix 分支共用同一个 ViewModel：页面只渲染 + `dispatch(...)`。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun VmDisplayPage(id: String?, useBlur: Boolean, settingKey: String? = GuestSettings.resolution.key, manage: Boolean = false) {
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
    val topAppBarState = rememberTopAppBarState()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(topAppBarState)
    val backdrop = rememberMaterial3BlurBackdrop(useBlur)

    // 时序与 Miuix 分支逐项相同：先退出两级页面 + 回到虚拟机 tab，再按标准入口启动。
    LaunchedEffect(state?.restartCompleted) {
        if (state?.restartCompleted != true || id == null) return@LaunchedEffect
        viewModel.dispatch(GuestSettingAction.ConsumeRestartCompleted)
        navigator.popUntil { key -> key is Route.Main }
        appState.requestVmTab()
        val device = appState.device(id) ?: return@LaunchedEffect
        VmActions.launch(context, appState, device, appState.runtime(id))
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            LargeFlexibleTopAppBar(
                modifier = Modifier.verseBoxMaterial3BlurEffect(backdrop),
                windowInsets = TopAppBarDefaults.windowInsets.add(WindowInsets(left = 12.dp)),
                title = { Text(title) },
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    ExpressiveBackButton { navigator.pop() }
                },
                actions = {
                    if (picker != null) IconButton(onClick = { picker.launch(arrayOf("*/*")) }) {
                        Icon(AppIcons.Download, contentDescription = RecoveryPanel.IMPORT)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = backdrop.getMaterial3AppBarColor(),
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                    scrolledContainerColor = backdrop.getMaterial3AppBarColor(),
                ),
            )
        },
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .then(backdrop?.let { Modifier.layerBackdrop(it) } ?: Modifier),
            contentPadding = PaddingValues(
                top = paddingValues.calculateTopPadding(),
                bottom = paddingValues.calculateBottomPadding() + 24.dp,
            ),
        ) {
            introduction?.let { text -> item { InfoTipCard(text = text) } }
            if (setting == null) {
                // 全局页按注册分类分组：同一分类下的设置共用一个小标题。
                GuestSettings.globalByCategory.forEach { (category, entries) ->
                    item(key = category.key) {
                        SegmentedColumn(title = category.title) {
                            entries.forEach { entry ->
                                item(key = entry.key) {
                                    NavigationItemWidget(
                                        icon = AppIcons.guestSetting(entry.key),
                                        title = entry.title,
                                        description = entry.summary(entry.globalToken(defaults[entry.key]), host),
                                        onClick = { navigator.push(Route.GuestSetting(entry.key)) },
                                    )
                                }
                            }
                        }
                    }
                }
            } else if (recovery && state != null) {
                val panel = state.recovery
                if (panel == null && state.error == null) item {
                    PageLoadingIndicator(RecoveryPanel.LOADING, Modifier.fillParentMaxSize())
                }
                if (!manage && panel?.missing == true) item { InfoTipCard(text = RecoveryPanel.MISSING) }
                panel?.groups?.forEach { group ->
                    item(key = "recovery-" + group.title) {
                        SegmentedColumn(modifier = Modifier.animateItem(), title = group.title) {
                            if (group.items.isEmpty()) item {
                                BaseWidget(title = RecoveryPanel.EMPTY, iconPlaceholder = false)
                            }
                            group.items.forEach { option ->
                                item(key = option.token) {
                                    if (manage) BaseWidget(title = option.title, description = option.summary, icon = AppIcons.Update)
                                    else RadioButtonWidget(
                                        title = option.title,
                                        description = option.summary,
                                        selected = option.token == state.selected,
                                        enabled = state.savingToken != option.token,
                                        onClick = { viewModel.dispatch(GuestSettingAction.Select(option.token)) },
                                    )
                                }
                            }
                        }
                    }
                }
            } else if (state != null) item {
                SegmentedColumn {
                    state.options.forEach { option ->
                        item(key = option.token) {
                            RadioButtonWidget(
                                title = option.title,
                                description = option.summary,
                                selected = option.token == state.selected,
                                enabled = state.savingToken != option.token,
                                onClick = { viewModel.dispatch(GuestSettingAction.Select(option.token)) },
                            )
                        }
                    }
                }
            }
            if (state != null) setting.customInput?.let { input ->
                item {
                    SegmentedColumn(title = input.label) {
                        item {
                            OutlinedTextField(value = state.customText,
                                onValueChange = { viewModel.dispatch(GuestSettingAction.EditCustom(it)) },
                                label = { Text(input.label) }, singleLine = true)
                        }
                        item {
                            TextButton(enabled = state.canSaveCustom && state.savingToken == null,
                                onClick = { viewModel.dispatch(GuestSettingAction.SaveCustom) }) { Text("保存") }
                        }
                    }
                }
            }
        }
    }

    if (state == null) return
    if (state.restartPrompt) {
        AlertDialog(
            onDismissRequest = { viewModel.dispatch(GuestSettingAction.CancelRestart) },
            title = { Text(VmDisplayTexts.RESTART_TITLE) },
            text = { Text(VmDisplayTexts.RESTART_MESSAGE) },
            confirmButton = {
                TextButton(onClick = { viewModel.dispatch(GuestSettingAction.ConfirmRestart) }) {
                    Text(VmDisplayTexts.RESTART_CONFIRM)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dispatch(GuestSettingAction.CancelRestart) }) {
                    Text(VmDisplayTexts.RESTART_LATER)
                }
            },
        )
    }

    BlockingLoadingIndicator(visible = state.working, text = VmDisplayTexts.IN_PROGRESS, backdrop = backdrop)

    state.error?.let { message ->
        AlertDialog(
            onDismissRequest = { viewModel.dispatch(GuestSettingAction.DismissError) },
            title = { Text(title) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { viewModel.dispatch(GuestSettingAction.DismissError) }) { Text("好") }
            },
        )
    }
}
