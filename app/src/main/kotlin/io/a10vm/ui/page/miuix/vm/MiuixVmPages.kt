// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.page.miuix.vm

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.a10vm.runtime.RenameResult
import io.a10vm.ui.icons.AppIcons
import io.a10vm.ui.navigation.rememberVmNetwork
import me.kanadex.geometryos.shared.vmsettings.GuestSettingCategories
import me.kanadex.geometryos.shared.vmsettings.VmSettingDispatcher
import top.yukonga.miuix.kmp.basic.BadgedBox
import io.a10vm.ui.page.miuix.settings.MiuixVmCountBadge
import io.a10vm.ui.icons.AppMiuixIcons
import io.a10vm.ui.navigation.LocalNavigator
import io.a10vm.ui.navigation.Route
import io.a10vm.ui.page.miuix.widgets.MiuixBackButton
import io.a10vm.ui.page.miuix.widgets.MiuixHintTextField
import io.a10vm.ui.page.miuix.widgets.MiuixSettingsScaffold
import io.a10vm.ui.page.miuix.widgets.MiuixConfirmDialog
import io.a10vm.ui.page.miuix.widgets.MiuixStatusCard
import io.a10vm.ui.page.miuix.widgets.miuixCardInset
import io.a10vm.ui.page.miuix.widgets.miuixSection
import io.a10vm.ui.theme.getMiuixAppBarColor
import io.a10vm.ui.theme.rememberMiuixBlurBackdrop
import io.a10vm.ui.theme.verseBoxMiuixBlurEffect
import io.a10vm.ui.vm.CreateVmAction
import me.kanadex.geometryos.shared.VmErrorTextPolicy
import io.a10vm.ui.vm.VmActions
import me.kanadex.geometryos.display.VmDisplayTexts
import io.a10vm.ui.navigation.guestSettingSummary
import me.kanadex.geometryos.shared.vmsettings.GuestSettings
import io.a10vm.ui.vm.rememberCreateVmViewModel
import io.a10vm.ui.vm.startAndOpen
import io.a10vm.ui.verse.LocalAppState
import io.a10vm.ui.verse.LogCollectionState
import io.a10vm.ui.verse.VmRuntime
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.window.WindowListPopup
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import top.yukonga.miuix.kmp.window.WindowDialog


/**
 * 新建虚拟机（Miuix 分支）。
 *
 * 版式对齐安装器的编辑配置页：
 * - 左上角「关闭 ×」，右上角「保存 ✓」（创建）；
 * - 名称输入框裸露在页面最上方（不在卡片里），聚焦时描 2dp primary 边框；
 * - 安卓版本是独立的一行入口，跳到选择页选完回来，本页不铺一列 ROM；
 * - 输入中的侧滑返回会被未保存确认拦住（路由层已关侧滑，这里再兜一层返回键）。
 */
@Composable
fun MiuixCreateVmPage(useBlur: Boolean, route: Route.CreateVm) {
    val navigator = LocalNavigator.current
    val appState = LocalAppState.current
    val viewModel = rememberCreateVmViewModel(route)
    val state by viewModel.state.collectAsStateWithLifecycle()

    // 选中项的唯一真相是 AppState.createVmRomId，由 CreateVmViewModel 自己订阅；
    // 页面不再转发一次（docs/ui-rework/02 §3：UI 只渲染 + 发 Action）。

    MiuixSettingsScaffold(
        title = "新建虚拟机",
        enableBlur = useBlur,
        closeButton = true,
        imePadding = true,
        topBarActions = {
            IconButton(onClick = { viewModel.dispatch(CreateVmAction.Create) }) {
                Icon(imageVector = AppMiuixIcons.Ok, contentDescription = "保存")
            }
        },
    ) {
        item {
            MiuixHintTextField(
                value = state.name,
                onValueChange = { viewModel.dispatch(CreateVmAction.SetName(it)) },
                labelText = "名称",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp, horizontal = 12.dp),
            )
        }
        item {
            SmallTitle("ROM")
            Card(modifier = Modifier.miuixCardInset()) {
                BasicComponent(
                    title = "ROM",
                    // 摘要由逻辑层拼好：`Android 15 V1.0.0 · 内置`（含版本号与来源）。
                    summary = state.romSummary.ifBlank { "未选择" },
                    onClick = { navigator.push(Route.RomList(pickForCreate = true)) },
                )
            }
        }
        miuixSection("备份与恢复") {
            BasicComponent(title = "从备份创建", summary = state.backupSummary,
                onClick = { navigator.push(Route.BackupList(pick = true)) })
        }
        state.error?.let {
            item {
                Text(
                    text = it,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        item { Spacer(Modifier.navigationBarsPadding()) }
    }

    // 创建成功 → 跳管理页
    LaunchedEffect(state.createdId) {
        val id = state.createdId ?: return@LaunchedEffect
        viewModel.dispatch(CreateVmAction.ConsumeCreated)
        navigator.pop()
        navigator.push(Route.VmManage(id))
    }
}
/**
 * 虚拟机管理（Miuix 分支）。
 *
 * 版式：
 * 1. 顶部状态卡 —— 与主页「子系统限制」卡同一解剖，直接反映 运行中 / 正在准备 / 未运行 / 操作未完成；
 * 2. 卡片与列表之间的**强调色主按钮** —— 未运行=启动虚拟机，运行中=进入桌面，忙碌=禁用；
 * 3. 名称与运行统计两张事实卡 —— 与主页数字卡同一解剖，紧跟在主按钮之后；
 * 4. 下面才是分组的操作列表（显示 / 停止 / 检查 / 测试桌面 / 导入 / 相机麦克风 / 记录 / 删除）。
 *
 * 可用性统一由 [VmActions] 判断，间距由 [MiuixSettingsScaffold] + [miuixSection] 统一给。
 */
@Composable
fun MiuixVmManagePage(id: String, useBlur: Boolean) {
    val backup = io.a10vm.ui.navigation.LocalBackup.current
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val appState = LocalAppState.current
    val devices by appState.devices.collectAsStateWithLifecycle()
    val runtimes by appState.runtimes.collectAsStateWithLifecycle()
    val device = devices.firstOrNull { it.id == id }
    val runtime = runtimes[id] ?: VmRuntime()

    var showRename by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    val collection by appState.logCollectionState.collectAsStateWithLifecycle()
    var confirmCollection by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    val romTitle = appState.exactRomOf(device)?.title
    // 版本管理入口的摘要：这台虚拟机现在用的是哪一版（由逻辑层拼，页面不判 ROM 状态）。
    val romVersionSummary = remember(device?.id, device?.romId) {
        val spec = appState.exactRomOf(device)
        if (spec == null) me.kanadex.geometryos.rom.RomTexts.VERSION_SUMMARY_NONE
        else me.kanadex.geometryos.rom.RomTexts.versionSummary(
            spec.name,
            me.kanadex.geometryos.rom.RomKeys.versionOf(spec.id),
        )
    }
    val tone = VmActions.tone(runtime)
    // 管理页大状态卡与主页「子系统限制」卡同款解剖：容器色随状态走。
    val statusContainer = when (tone) {
        VmActions.Tone.Error -> MiuixTheme.colorScheme.errorContainer
        VmActions.Tone.Active -> MiuixTheme.colorScheme.primaryContainer
        VmActions.Tone.Busy -> MiuixTheme.colorScheme.tertiaryContainer
        VmActions.Tone.Idle -> MiuixTheme.colorScheme.secondaryContainer
    }
    val statusContent = when (tone) {
        VmActions.Tone.Error -> MiuixTheme.colorScheme.onErrorContainer
        VmActions.Tone.Active -> MiuixTheme.colorScheme.onPrimaryContainer
        VmActions.Tone.Busy -> MiuixTheme.colorScheme.onTertiaryContainer
        VmActions.Tone.Idle -> MiuixTheme.colorScheme.onSecondaryContainer
    }
    val statusDetail = when (tone) {
        VmActions.Tone.Error -> "上一次操作没有走完。可以先去「查看运行记录」看卡在哪，或直接重新启动。"
        VmActions.Tone.Active -> "关掉窗口后，可以从这里重新进入虚拟机。"
        VmActions.Tone.Busy -> "正在准备启动，窗口会自动弹出来，稍等一下就好。"
        VmActions.Tone.Idle -> "还没有启动。点下面的蓝色按钮启动这台虚拟机。"
    }
    val logPreview = remember(runtime.detail) { VmErrorTextPolicy.preview(runtime.detail) }
    val statsSummary = device?.bootAt?.takeIf { it > 0L }
        ?.let { me.kanadex.geometryos.shared.TimestampText.dateTime(it) } ?: "尚未成功启动"

    val primaryLabel = VmActions.launchLabel(runtime) + "虚拟机"
    // 分辨率这一行的小标题：由策略库按「这台虚拟机的模式 + 宿主真实几何」算出来，
    // 页面不拼字符串、不读 DisplayMetrics（docs/display-settings/02 §2）。
    val displaySummary = guestSettingSummary(device, GuestSettings.resolution)
    val screenOff = GuestSettings.backgroundScreenOff
    val screenOffSummary = guestSettingSummary(device, screenOff)
    val recovery = GuestSettings.recovery
    val recoverySummary = guestSettingSummary(device, recovery)
    val network = rememberVmNetwork(id)
    val adb by network.connection.collectAsStateWithLifecycle()
    val count by network.runningTasks.collectAsStateWithLifecycle()

    MiuixSettingsScaffold(
        title = device?.name ?: "虚拟机",
        enableBlur = useBlur,
        showBackButton = true,
        topBarActions = {
            IconButton(onClick = { navigator.push(Route.VmTaskQueue(id)) }) {
                BadgedBox(badge = { if (count > 0) MiuixVmCountBadge(count) }) {
                    Icon(AppIcons.History, contentDescription = "当前虚拟机任务队列")
                }
            }
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { menuOpen = true }, holdDownState = menuOpen) {
                    Icon(AppIcons.MoreVert, contentDescription = "更多")
                }
                WindowListPopup(show = menuOpen, alignment = PopupPositionProvider.Align.End,
                    onDismissRequest = { menuOpen = false }) {
                    ListPopupColumn {
                        BasicComponent(
                            title = me.kanadex.geometryos.recovery.RecoveryImages.START,
                            enabled = device != null && VmActions.canStart(runtime),
                            onClick = {
                                menuOpen = false
                                device?.let { VmActions.startRecovery(context, appState, it) }
                            },
                        )
                        if (VmActions.showStopMenu(runtime)) BasicComponent(
                            title = "停止虚拟机",
                            titleColor = BasicComponentDefaults.titleColor(color = MiuixTheme.colorScheme.error),
                            onClick = {
                                menuOpen = false
                                confirmStop = true
                            },
                        )
                    }
                }
            }
        },
    ) {
        // 1. 状态大卡：主页同款解剖（背景大图标 + 标题 + 说明），容器色随状态区分
        item {
            MiuixStatusCard(
                modifier = Modifier.miuixCardInset(),
                title = VmActions.stateLabel(runtime),
                description = statusDetail,
                logPreview = logPreview,
                containerColor = statusContainer,
                contentColor = statusContent,
                iconTint = statusContent,
                actionText = "系统：" + (romTitle ?: device?.romId ?: "未知"),
                onClick = { device?.let { VmActions.launch(context, appState, it, runtime) } },
            )
        }

        // 2. 卡片与列表之间的强调色主按钮
        item {
            Button(
                modifier = Modifier
                    .miuixCardInset()
                    .fillMaxWidth(),
                onClick = { device?.let { VmActions.launch(context, appState, it, runtime) } },
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text(text = primaryLabel, style = MiuixTheme.textStyles.button)
            }
        }

        // 3. 名称与运行统计：与主页数字卡同一解剖，放在启动按钮与「显示」之间。
        item {
            Row(
                modifier = Modifier
                    .miuixCardInset()
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MiuixVmFactCard(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    title = "重命名",
                    value = device?.name ?: "虚拟机",
                    onClick = { showRename = true },
                )
                MiuixVmFactCard(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    title = "运行统计",
                    value = statsSummary,
                    onClick = { navigator.push(Route.VmStats(id)) },
                )
            }
        }

        if (VmActions.canStop(runtime)) miuixSection("电源") {
            BasicComponent(
                title = "停止虚拟机",
                titleColor = BasicComponentDefaults.titleColor(color = MiuixTheme.colorScheme.error),
                summary = "结束本次运行",
                onClick = { confirmStop = true },
            )
        }
        miuixSection(GuestSettings.resolution.category.title) {
            BasicComponent(
                title = VmDisplayTexts.TITLE,
                summary = displaySummary,
                onClick = { navigator.push(Route.VmDisplay(id)) },
            )
            BasicComponent(
                title = screenOff.title,
                summary = screenOffSummary,
                onClick = { navigator.push(Route.GuestSetting(screenOff.key, id)) },
            )
        }

        // 5. 操作分组。「运行」的第一行固定是 ROM 版本管理（docs/rom-package/14-版本管理/01 §2）。
        miuixSection(recovery.category.title) {
            BasicComponent(
                title = me.kanadex.geometryos.rom.RomTexts.VERSION_ENTRY_TITLE,
                summary = romVersionSummary,
                // 入口必须是**直接 push 一个 NavPage**（与「分辨率」逐项相同），
                // 不许走 AppState 请求：请求路径为了回到 Main 会先 popUntil 再 push，
                // 用户看到的是硬切、没有转场（docs/ui-rework/01 §1.1 第 3 条）。
                onClick = { navigator.push(Route.VmRomVersion(id)) },
            )
            BasicComponent(
                title = recovery.title,
                summary = recoverySummary,
                onClick = { navigator.push(Route.GuestSetting(recovery.key, id)) },
            )
            BasicComponent(
                title = "检查运行环境",
                summary = "诊断 GPU / 输入 / 存储是否就绪",
                enabled = VmActions.canInspect(runtime),
                onClick = { appState.inspect(id) },
            )
            BasicComponent(
                title = "测试桌面",
                summary = "只验证桌面能不能起来",
                enabled = VmActions.canInspect(runtime),
                onClick = { appState.checkDesktop(id) },
            )
        }


        miuixSection("应用与文件") {
            BasicComponent(title = "导入", summary = "导入应用文件到虚拟机", enabled = VmActions.canImport(runtime),
                onClick = { navigator.push(Route.VmImport(id)) })
            BasicComponent(title = "导出", summary = "从虚拟机导出内容", enabled = VmActions.canImport(runtime), onClick = { navigator.push(Route.VmExport(id)) })
            BasicComponent(title = "路径映射", summary = "把实体机的文件夹链接进虚拟机",
                onClick = { navigator.push(Route.PathMapping(id)) })
        }

        miuixSection(GuestSettingCategories.NETWORK.title) {
            BasicComponent(
                title = VmSettingDispatcher.ADB_TITLE,
                summary = adb.summary,
                onClick = { navigator.push(Route.NetworkAdb(id)) },
            )
            BasicComponent(
                title = "设置手机 Wi-Fi",
                summary = "网络不通时先看宿主连接",
                onClick = {
                    runCatching {
                        context.startActivity(
                            android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                },
            )
        }

        miuixSection("相机与声音") {
            BasicComponent(
                title = "开启麦克风",
                summary = "允许客体录音",
                enabled = VmActions.canImport(runtime),
                onClick = { appState.enableMicrophone(id) },
            )
            BasicComponent(
                title = "开启相机",
                summary = "允许客体拍照",
                enabled = VmActions.canImport(runtime),
                onClick = { appState.enableCamera(id) },
            )
        }

        miuixSection("备份") {
            BasicComponent(title = "备份虚拟机", enabled = VmActions.canBackup(runtime), onClick = {
                backup.dispatch(me.kanadex.geometryos.backup.BackupAction.Capture(id))
            })
        }
        miuixSection("记录与删除") {
            BasicComponent(
                title = "查看运行记录",
                summary = "只看这台虚拟机的记录",
                onClick = {
                    appState.openRecordsFor(id)
                    navigator.popUntil { it is Route.Main }
                },
            )
            BasicComponent(title = "收集宿主日志并归档", summary = "收集当前实例缓冲区中的宿主日志", onClick = { confirmCollection = true })
            BasicComponent(
                title = "删除这台虚拟机",
                summary = "数据目录会被一并删除，不可恢复",
                enabled = VmActions.canDelete(runtime),
                onClick = { confirmDelete = true },
            )
        }
    }

    if (showRename && device != null) {
        MiuixRenameDialog(
            device = device,
            onDismiss = { showRename = false },
            onConfirm = { newName ->
                val result = appState.rename(device.id, newName)
                appState.recordRename(device, result is RenameResult.Renamed, VmActions.renameMessage(result))
                if (result is RenameResult.Renamed) showRename = false
                result
            },
        )
    }

    MiuixConfirmDialog(show = confirmCollection, title = "收集宿主日志？",
        message = "将当前实例的宿主启动与操作日志保存到记录中心。", confirmText = "收集",
        onConfirm = { confirmCollection = false; appState.collectLogs(id) },
        onDismissRequest = { confirmCollection = false })
    io.a10vm.ui.page.miuix.widgets.MiuixBlockingLoadingDialog(
        visible = collection == LogCollectionState.Working, text = "正在归档日志…")
    val collectionMessage = when (val result = collection) {
        is LogCollectionState.Done -> result.message
        is LogCollectionState.Failed -> result.message
        else -> null
    }
    MiuixConfirmDialog(show = collectionMessage != null, title = "收集宿主日志",
        message = collectionMessage.orEmpty(), confirmText = "确定",
        onConfirm = appState::dismissLogCollection, onDismissRequest = appState::dismissLogCollection)

    MiuixConfirmDialog(
        show = confirmStop,
        title = "停止虚拟机？",
        message = "将结束这台虚拟机的当前运行。",
        confirmText = "停止",
        onConfirm = {
            confirmStop = false
            appState.stop(id)
        },
        onDismissRequest = { confirmStop = false },
    )

    // 删除确认：唯一容器是库的 WindowDialog（经 MiuixConfirmDialog 薄封装），
    // 不再自己拼 Card + TextButton —— 那种写法没有 dim、返回键与按钮等宽语义
    // （docs/ui-rework/01 §5.1 / §5.6）。
    MiuixConfirmDialog(
        show = confirmDelete && device != null,
        title = device?.let { "删除 " + it.name } ?: "删除虚拟机？",
        message = "这台虚拟机的数据目录会被一并删除，无法恢复。",
        confirmText = "删除",
        onConfirm = {
            val target = device
            confirmDelete = false
            if (target != null) {
                appState.delete(target.id)
                navigator.pop()
            }
        },
        onDismissRequest = { confirmDelete = false },
    )
}

/**
 * 一张「小字标签 + 大字数值」的卡，与主页数字卡同一解剖。
 *
 * 大字随内容收缩，下限 18sp：虚拟机名可能很长，但缩到标签字号就等于换了一种信息层级。
 */
@Composable
private fun MiuixVmFactCard(modifier: Modifier = Modifier, title: String, value: String, onClick: () -> Unit) {
    Card(
        modifier = modifier,
        insideMargin = PaddingValues(16.dp),
        onClick = onClick,
        showIndication = true,
        pressFeedbackType = PressFeedbackType.Tilt,
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.Start,
        ) {
            Text(
                modifier = Modifier.fillMaxWidth(),
                text = title,
                fontWeight = FontWeight.Medium,
                fontSize = 15.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            BasicText(
                text = value,
                maxLines = 1,
                style = TextStyle(
                    fontSize = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                ),
                autoSize = TextAutoSize.StepBased(minFontSize = 18.sp, maxFontSize = 26.sp, stepSize = 1.sp),
            )
        }
    }
}
