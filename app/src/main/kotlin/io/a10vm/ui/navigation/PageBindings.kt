// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.navigation

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import me.kanadex.geometryos.network.AdbDraft
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import me.kanadex.geometryos.display.android.GuestSettingAction
import me.kanadex.geometryos.network.NetworkAdbViewModel
import me.kanadex.geometryos.privacy.PrivacyViewModel
import me.kanadex.geometryos.privacy.PanelSection
import androidx.activity.compose.LocalActivity
import io.a10vm.ui.MainActivity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.a10vm.runtime.VmDevice
import io.a10vm.ui.settings.rememberAppPreferences
import io.a10vm.ui.verse.LocalAppState
import me.kanadex.geometryos.backup.BackupViewModel
import me.kanadex.geometryos.display.HostDisplay
import me.kanadex.geometryos.display.android.DisplaySettings
import me.kanadex.geometryos.display.android.GuestSettingViewModel
import me.kanadex.geometryos.mapping.PathMappingEditorViewModel
import me.kanadex.geometryos.mapping.PathMappingListViewModel
import me.kanadex.geometryos.rom.RomDetailViewModel
import me.kanadex.geometryos.rom.RomListMode
import me.kanadex.geometryos.rom.RomListViewModel
import me.kanadex.geometryos.rom.android.RomVersionViewModel
import me.kanadex.geometryos.shared.vmsettings.GuestSetting
import me.kanadex.geometryos.shared.vmsettings.GuestSettings

/*
 * 两套页面按相同的导航参数持有 ViewModel。备份流程跨页延续，
 * 由导航容器提供同一个实例，其余状态随页面离开组合而释放。
 */
internal val LocalBackup = staticCompositionLocalOf<BackupViewModel> { error("Backup navigation host missing") }

@Composable
internal fun rememberVmPrivacy(id: String, page: PanelSection): PrivacyViewModel {
    val activity = LocalActivity.current as MainActivity
    val scope = rememberCoroutineScope()
    val model = remember(activity, id, page) { PrivacyViewModel(activity, id, activity.permissions, scope, page) }
    LifecycleStartEffect(model) {
        val permissions = model.observe()
        val network = model.observeNetwork()
        onStopOrDispose {
            permissions.cancel()
            network?.cancel()
        }
    }
    LifecycleResumeEffect(model) {
        model.resume()
        onPauseOrDispose { }
    }
    return model
}

@Composable
internal fun rememberVmNetwork(id: String): NetworkAdbViewModel {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    return rememberSaveable(id, saver = Saver<NetworkAdbViewModel, AdbDraft>(
        save = { it.snapshot },
        restore = { NetworkAdbViewModel(context, id, scope, it) },
    )) { NetworkAdbViewModel(context, id, scope) }
}

@Composable
internal fun recoveryCountSummary(): String {
    val model = rememberGuestSettingViewModel(null, GuestSettings.recovery)
    val state by model.state.collectAsStateWithLifecycle()
    LifecycleResumeEffect(model) {
        model.dispatch(GuestSettingAction.RefreshRecovery)
        onPauseOrDispose { }
    }
    return state.recovery?.summary.orEmpty()
}

@Composable
internal fun rememberBackupViewModel(): BackupViewModel {
    val context = LocalContext.current.applicationContext
    val appState = LocalAppState.current
    val scope = rememberCoroutineScope()
    return remember(context, appState, scope) { BackupViewModel(context, appState, scope) }
}

@Composable
internal fun rememberGuestSettingsHost(): HostDisplay {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(context, configuration) { DisplaySettings.hostDisplay(context) }
}

@Composable
internal fun guestSettingSummary(device: VmDevice?, setting: GuestSetting): String {
    val defaults by rememberAppPreferences().guestDefaults.collectAsStateWithLifecycle()
    val host = rememberGuestSettingsHost()
    return device?.let { setting.summary(setting.resolve(GuestSettings.selection(it, setting), defaults), host) }.orEmpty()
}

@Composable
internal fun rememberGuestSettingViewModel(vmId: String?, setting: GuestSetting): GuestSettingViewModel {
    val appState = LocalAppState.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val host = rememberGuestSettingsHost()
    return remember(appState, context, scope, vmId, setting, host) {
        GuestSettingViewModel(context, appState, vmId, setting, host, scope)
    }
}

@Composable
fun rememberRomDetailViewModel(rowId: String, mode: RomListMode, backupId: String? = null): RomDetailViewModel {
    val context = LocalContext.current
    val appState = LocalAppState.current
    val scope = rememberCoroutineScope()
    return remember(context, appState, scope, rowId, mode, backupId) {
        RomDetailViewModel(context, appState, scope, rowId, mode, backupId)
    }
}

@Composable
fun rememberRomListViewModel(mode: RomListMode = RomListMode.Manage): RomListViewModel {
    val context = LocalContext.current
    val appState = LocalAppState.current
    val scope = rememberCoroutineScope()
    return remember(context, appState, scope, mode) {
        RomListViewModel(context, appState, scope, mode)
    }
}

@Composable
fun rememberRomVersionViewModel(vmId: String): RomVersionViewModel {
    val appState = LocalAppState.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember(appState, context, scope, vmId) {
        RomVersionViewModel(context, appState, vmId, scope)
    }
}

@Composable
internal fun rememberPathMappingListViewModel(vmId: String): PathMappingListViewModel {
    val context = LocalContext.current
    val appState = LocalAppState.current
    val scope = rememberCoroutineScope()
    return remember(appState, context, scope, vmId) {
        PathMappingListViewModel(context, appState, vmId, scope)
    }
}

@Composable
internal fun rememberPathMappingEditorViewModel(vmId: String, ruleId: String?): PathMappingEditorViewModel {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember(context, scope, vmId, ruleId) {
        PathMappingEditorViewModel(context, vmId, ruleId, scope)
    }
}
