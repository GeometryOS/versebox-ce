// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package me.kanadex.geometryos.ui.privacy

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.a10vm.ui.navigation.rememberVmPrivacy
import io.a10vm.ui.boot.BootAction
import io.a10vm.ui.boot.PermissionChoice
import io.a10vm.ui.boot.RomGate
import io.a10vm.ui.icons.AppIcons
import io.a10vm.ui.icons.AppMiuixIcons
import io.a10vm.ui.navigation.LocalNavigator
import io.a10vm.ui.navigation.Route
import io.a10vm.ui.page.MaterialSettingChoice
import io.a10vm.ui.page.MaterialSettingsScaffold
import io.a10vm.ui.page.SettingsConfirm
import io.a10vm.ui.page.main.vm.MaterialNameDialog
import io.a10vm.ui.page.main.widget.card.InfoTipCard
import io.a10vm.ui.page.main.widget.setting.*
import io.a10vm.ui.page.miuix.vm.MiuixNameDialog
import io.a10vm.ui.page.miuix.widgets.*
import io.a10vm.ui.theme.miuixSheetCardColors
import io.a10vm.ui.util.isGestureNavigation
import kotlinx.coroutines.launch
import me.kanadex.geometryos.privacy.*
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults as MiButtonDefaults
import top.yukonga.miuix.kmp.basic.Card as MiCard
import top.yukonga.miuix.kmp.basic.CardDefaults as MiCardDefaults
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text as MiText
import top.yukonga.miuix.kmp.basic.TextButton as MiTextButton
import top.yukonga.miuix.kmp.preference.WindowSpinnerPreference
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowBottomSheet

/*
 * 管理页和子页共用列表与授权确认。启动时只有 BootHost 可以展示权限清单，
 * 窗口动画结束后再向闸门提交本次操作。
 */
@Composable
internal fun PrivacyPage(id: String, section: String, miuix: Boolean, useBlur: Boolean) {
    val page = PanelSection.valueOf(section)
    val content = rememberPrivacyPanel(id, miuix, page)
    if (miuix) MiuixSettingsScaffold(title = page.title, enableBlur = useBlur, showBackButton = true,
        content = content)
    else MaterialSettingsScaffold(page.title, useBlur, content = content)
}

@Composable
internal fun rememberPrivacyPanel(
    id: String, miuix: Boolean, page: PanelSection = PanelSection.OVERVIEW,
): LazyListScope.() -> Unit {
    val navigator = LocalNavigator.current
    val model = rememberVmPrivacy(id, page)
    val panel by model.panel.collectAsStateWithLifecycle()
    val prompt by model.prompt.collectAsStateWithLifecycle()
    val error by model.error.collectAsStateWithLifecycle()
    var editing by remember(id, page) { mutableStateOf<PrivacyRow?>(null) }

    val current = panel
    if (current != null) {
        editing?.let { row -> EditValue(miuix, row, current, model) { editing = null } }
        prompt?.let { key ->
            current.gaps[key]?.let { grant ->
                val button = if (grant.route == GrantRoute.REQUEST) "申请" else "去设置"
                SettingsConfirm(miuix, "授予" + key.label + "权限？", grant.guide(key), button, "仅开启",
                    accept = { model.authorize(key) }, cancel = { model.prompt.value = null })
            }
        }
    }
    error?.let {
        if (miuix) MiuixNoticeDialog(true, "无法更新设置", it, "关闭") { model.error.value = null }
        else AlertDialog(onDismissRequest = { model.error.value = null }, text = { Text(it) },
            confirmButton = { TextButton(onClick = { model.error.value = null }) { Text("关闭") } })
    }
    if (current == null) return {
        if (page != PanelSection.OVERVIEW) item {
            if (miuix) MiuixPageLoading("正在读取设置…", Modifier.fillParentMaxSize())
            else Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        }
    }

    val groups = current.groups(page)
    val render: @Composable (PrivacyRow) -> Unit = { row ->
        val open: () -> Unit = {
            if (row.target != null) navigator.push(Route.VmPrivacy(id, row.target.name))
            else editing = row
        }
        val select: (Int) -> Unit = { index ->
            when (row.field) {
                PrivacyField.POSITION -> {
                    val mode = PositionMode.entries[index]
                    if (mode == PositionMode.FIXED && current.profile[PrivacyField.COORDINATES].isBlank())
                        editing = PrivacyRow("自定义位置", "", PrivacyField.COORDINATES)
                    else model.edit(PrivacyField.POSITION, mode.name)
                }
                PrivacyField.GPU -> model.edit(PrivacyField.GPU, if (index == 0) "" else row.choices[index])
                else -> Unit
            }
        }
        if (miuix) MiRow(row, current.warning(row), open, select) { model.toggle(row, it) }
        else MaterialRow(row, current.warning(row), open, select) { model.toggle(row, it) }
    }
    return {
        page.capability?.let { key ->
            current.gaps[key]?.let { grant ->
                item(key = "permission-tip:${key.name}") {
                    Box(Modifier.animateItem()) {
                        PermissionTip(miuix, key, grant) { model.authorize(key) }
                    }
                }
            }
        }
        groups.forEach { (title, rows) ->
            val sectionKey = "privacy:${page.name}:$title"
            if (miuix) miuixSection(title.takeIf { it.isNotBlank() }, key = sectionKey) {
                rows.forEach { row ->
                    AnimatedVisibility(visible = row.visible, enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()) { render(row) }
                }
            } else item(key = sectionKey) {
                SegmentedColumn(modifier = Modifier.animateItem(), title = title) {
                    rows.forEach { row -> item(key = row.title, animatedVisibility = row.visible) { render(row) } }
                }
            }
        }
    }
}

@Composable
private fun EditValue(miuix: Boolean, row: PrivacyRow, panel: PrivacyPanel, model: PrivacyViewModel, dismiss: () -> Unit) {
    val field = checkNotNull(row.field)
    if (field == PrivacyField.RESET_ID) {
        SettingsConfirm(miuix, "重置 Android ID？", "下次启动时，虚拟机内的应用将获得新的 Android ID，部分应用可能需要重新登录。",
            "重置", "取消", { model.resetId(); dismiss() }, dismiss)
        return
    }
    val initial = remember(field) {
        if (field == PrivacyField.SERIAL) row.description else panel.profile[field].ifEmpty { panel.network[field].orEmpty() }
    }
    var text by remember(field) { mutableStateOf(initial) }
    var error by remember(field) { mutableStateOf<String?>(null) }
    val edit: (String) -> Unit = { text = it; error = null }
    val save: () -> Unit = {
        try {
            if (text != initial || field == PrivacyField.COORDINATES) {
                model.applyValue(panel.profile, field, text)
                model.edit(field, text)
            }
            dismiss()
        } catch (failure: IllegalArgumentException) {
            error = failure.message
        }
    }
    val hint = when (field) {
        PrivacyField.COORDINATES -> "纬度, 经度"
        PrivacyField.MODEL -> "留空跟随虚拟机名称"
        PrivacyField.SERIAL -> "序列号"
        else -> "留空恢复默认值"
    }
    val randomize: (@Composable () -> Unit)? = if (!field.canGenerate) null else ({
        val generate = { edit(field.generate()) }
        if (miuix) {
            top.yukonga.miuix.kmp.basic.IconButton(onClick = generate) {
                top.yukonga.miuix.kmp.basic.Icon(AppIcons.Shuffle, contentDescription = "随机生成" + row.title)
            }
        } else IconButton(onClick = generate) {
            Icon(AppIcons.Shuffle, contentDescription = "随机生成" + row.title)
        }
    })
    if (miuix) MiuixNameDialog(row.title, hint, text, error, edit, dismiss, save, trailingIcon = randomize)
    else MaterialNameDialog(row.title, hint, text, error, edit, dismiss, save, trailingIcon = randomize)
}

private const val MISSING = "未实际授权"

@Composable
private fun MiRow(row: PrivacyRow, warning: Boolean, open: () -> Unit, select: (Int) -> Unit, toggle: (Boolean) -> Unit) {
    when {
        row.choices.isNotEmpty() -> WindowSpinnerPreference(title = row.title,
            items = row.choices.map { DropdownItem(title = it) },
            selectedIndex = row.choices.indexOf(row.description).coerceAtLeast(0), onSelectedIndexChange = select)
        else -> BasicComponent(
            enabled = row.enabled,
            onClick = { if (row.checked != null) toggle(!row.checked) else open() },
            endActions = {
                if (row.checked != null) top.yukonga.miuix.kmp.basic.Switch(
                    checked = row.checked, enabled = row.enabled, onCheckedChange = toggle)
                else if (row.target != null) {
                    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
                    top.yukonga.miuix.kmp.basic.Icon(AppMiuixIcons.ArrowRight, contentDescription = null,
                        modifier = Modifier.size(10.dp, 16.dp).align(Alignment.CenterVertically).scale(direction, 1f),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions)
                }
            },
        ) {
            val colors = MiuixTheme.colorScheme
            Row(verticalAlignment = Alignment.CenterVertically) {
                MiText(row.title, Modifier.weight(1f, fill = false), fontWeight = FontWeight.Medium,
                    fontSize = MiuixTheme.textStyles.headline1.fontSize,
                    color = if (row.enabled) colors.onBackground else colors.disabledOnSecondaryVariant)
                AnimatedVisibility(warning, enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()) {
                    val scheme = miuixErrorScheme()
                    MiuixBadge(MISSING, modifier = Modifier.padding(start = 8.dp),
                        textColor = scheme.error, containerColor = scheme.errorContainer)
                }
            }
            Crossfade(row.description, label = "PrivacyValue") { value ->
                MiText(value, fontSize = MiuixTheme.textStyles.body2.fontSize,
                    color = if (row.enabled) colors.onSurfaceVariantSummary else colors.disabledOnSecondaryVariant)
            }
        }
    }
}

@Composable
private fun MaterialRow(row: PrivacyRow, warning: Boolean, open: () -> Unit, select: (Int) -> Unit, toggle: (Boolean) -> Unit) {
    val badge: (@Composable () -> Unit)? = if (row.capability == null) null else ({
        AnimatedVisibility(warning, enter = fadeIn() + expandHorizontally(),
            exit = fadeOut() + shrinkHorizontally()) {
            Surface(modifier = Modifier.padding(start = 8.dp), shape = CircleShape,
                color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer) {
                Text(MISSING, Modifier.padding(horizontal = 8.dp, vertical = 3.dp), style = MaterialTheme.typography.labelSmall)
            }
        }
    })
    when {
        row.choices.isNotEmpty() -> MaterialSettingChoice(row.title, row.choices,
            row.choices.indexOf(row.description).coerceAtLeast(0), select)
        row.checked != null -> SwitchWidget(title = row.title, description = row.description, titleBadge = badge, animateDescription = true,
            iconPlaceholder = false, enabled = row.enabled, checked = row.checked, onCheckedChange = toggle)
        row.target != null -> NavigationItemWidget(title = row.title, description = row.description,
            titleBadge = badge, animateDescription = true, iconPlaceholder = false, onClick = open)
        else -> BaseWidget(title = row.title, description = row.description, enabled = row.enabled, animateDescription = true,
            iconPlaceholder = false, onClick = open)
    }
}

@Composable
private fun PermissionTip(miuix: Boolean, key: Capability, grant: HostGrant, authorize: () -> Unit) {
    val message = buildAnnotatedString {
        append(grant.guide(key))
        append(" ")
        withLink(LinkAnnotation.Clickable("authorize", styles = null) { authorize() }) {
            withStyle(SpanStyle(textDecoration = TextDecoration.Underline)) {
                append(if (grant.route == GrantRoute.REQUEST) "立即授权" else "去设置")
            }
        }
    }
    if (miuix) MiuixTipCard("", modifier = Modifier.miuixCardInset(), warning = message)
    else InfoTipCard("", icon = AppIcons.Info, warning = message)
}

private const val IGNORE = "我已确认不使用这些权限，后续启动虚拟机将不会提醒，想使用时我会在“设置”中主动授权"

@Composable
internal fun PermissionSheet(miuix: Boolean, gate: RomGate, action: (BootAction) -> Unit) = key(gate) {
    var selected by remember { mutableStateOf(PermissionChoice.SKIP) }
    var pending by remember { mutableStateOf<BootAction.RespondToGate?>(null) }
    val finish = { action(pending ?: selected.response(gate, confirm = false)) }
    val select: (PermissionChoice) -> Unit = { option ->
        if (pending == null) selected = if (selected == option) PermissionChoice.SKIP else option
    }
    if (miuix) {
        WindowBottomSheet(
            show = pending == null, title = gate.title, insideMargin = DpSize(16.dp, 16.dp),
            backgroundColor = MiuixTheme.colorScheme.surfaceContainerHigh,
            startAction = {
                val dismiss = LocalDismissState.current
                MiuixBackButton(icon = AppMiuixIcons.Close, iconTint = MiuixTheme.colorScheme.onSurface,
                    contentDescription = gate.dismissText.orEmpty(), onClick = {
                        dismiss?.invoke() ?: run { pending = selected.response(gate, confirm = false) }
                    })
            },
            onDismissRequest = { if (pending == null) pending = selected.response(gate, confirm = false) },
            onDismissFinished = finish,
        ) {
            SheetContent(true, gate, selected, select) { confirm ->
                if (pending == null) pending = selected.response(gate, confirm)
            }
        }
    } else {
        val state = rememberBottomSheetState(initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
        val scope = rememberCoroutineScope()
        ModalBottomSheet(sheetState = state, onDismissRequest = { if (pending == null) finish() }) {
            SheetContent(false, gate, selected, select) { confirm ->
                if (pending == null) {
                    pending = selected.response(gate, confirm)
                    scope.launch {
                        try {
                            state.hide()
                        } finally {
                            if (!state.isVisible) finish() else pending = null
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetContent(
    miuix: Boolean, gate: RomGate, selected: PermissionChoice,
    select: (PermissionChoice) -> Unit, decide: (Boolean) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (!miuix) item {
                Text(gate.title, Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.headlineSmall)
            }
            gate.permissions.forEach { (key, grant) ->
                item(key.name) {
                    val detail = grant.reason + "\n" + key.purpose +
                        if (grant.route == GrantRoute.REQUEST) "" else "\n" + grant.guide(key)
                    PermissionCard(miuix, key.label, detail, Modifier.animateItem().fillMaxWidth())
                }
            }
            item(key = "suggestions") {
                if (miuix) Column(Modifier.animateItem()) {
                    SmallTitle(text = "建议", insideMargin = PaddingValues(12.dp, 8.dp))
                    MiCard(Modifier.fillMaxWidth().padding(bottom = 8.dp), colors = miuixSheetCardColors()) {
                        MiuixCheckboxWidget(title = "授权", insideMargin = PaddingValues(12.dp),
                            checked = selected == PermissionChoice.AUTHORIZE) { select(PermissionChoice.AUTHORIZE) }
                        MiuixCheckboxWidget(title = "不再提醒", description = IGNORE, insideMargin = PaddingValues(12.dp),
                            checked = selected == PermissionChoice.IGNORE) { select(PermissionChoice.IGNORE) }
                    }
                } else SegmentedColumn(modifier = Modifier.animateItem(), title = "建议") {
                    item { BaseWidget(title = "授权", iconPlaceholder = false, onClick = { select(PermissionChoice.AUTHORIZE) }) {
                        Checkbox(checked = selected == PermissionChoice.AUTHORIZE, onCheckedChange = null)
                    } }
                    item { BaseWidget(title = "不再提醒", description = IGNORE, iconPlaceholder = false,
                        onClick = { select(PermissionChoice.IGNORE) }) {
                        Checkbox(checked = selected == PermissionChoice.IGNORE, onCheckedChange = null)
                    } }
                }
            }
        }
        PermissionButtons(miuix, gate, selected != PermissionChoice.SKIP, decide)
    }
}

@Composable
private fun PermissionCard(miuix: Boolean, title: String, detail: String, modifier: Modifier) {
    if (miuix) {
        val scheme = miuixErrorScheme()
        MiCard(modifier, colors = MiCardDefaults.defaultColors(
            color = scheme.errorContainer, contentColor = scheme.onErrorContainer)) {
            MiText(title, color = scheme.error, fontWeight = FontWeight.Bold, style = MiuixTheme.textStyles.body1,
                modifier = Modifier.fillMaxWidth().padding(16.dp, 16.dp, 16.dp, 8.dp))
            top.yukonga.miuix.kmp.basic.HorizontalDivider(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), color = scheme.outline)
            MiText(detail, color = scheme.onErrorContainer, style = MiuixTheme.textStyles.body2,
                modifier = Modifier.fillMaxWidth().padding(16.dp, 8.dp, 16.dp, 16.dp))
        }
    } else Card(modifier.padding(horizontal = 16.dp), colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            Text(detail, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun PermissionButtons(miuix: Boolean, gate: RomGate, hasSelection: Boolean, decide: (Boolean) -> Unit) {
    val inset = if (miuix) Modifier.navigationBarsPadding().padding(top = 8.dp, bottom = if (isGestureNavigation()) 24.dp else 0.dp)
        else Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    BoxWithConstraints(Modifier.fillMaxWidth().then(inset)) {
        val positiveWidth = (maxWidth - 8.dp) / 2
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val skip = gate.dismissText.orEmpty()
            if (miuix) {
                val colors = MiuixTheme.colorScheme
                MiTextButton(text = skip, modifier = Modifier.weight(1f), onClick = { decide(false) },
                    colors = MiButtonDefaults.textButtonColors(
                        color = if (MiuixTheme.isDynamicColor) colors.secondaryContainer else colors.secondaryVariant,
                        textColor = if (MiuixTheme.isDynamicColor) colors.onSecondaryContainer else colors.onSecondaryVariant,
                    ))
            } else FilledTonalButton(onClick = { decide(false) }, modifier = Modifier.weight(1f)) { Text(skip) }
            AnimatedVisibility(visible = hasSelection,
                enter = fadeIn() + expandHorizontally(expandFrom = Alignment.End),
                exit = fadeOut() + shrinkHorizontally(shrinkTowards = Alignment.End)) {
                val button = Modifier.padding(start = 8.dp).width(positiveWidth)
                if (miuix) MiTextButton(text = gate.confirmText, modifier = button, enabled = hasSelection,
                    colors = MiButtonDefaults.textButtonColorsPrimary(), onClick = { decide(true) })
                else Button(onClick = { decide(true) }, enabled = hasSelection, modifier = button) { Text(gate.confirmText) }
            }
        }
    }
}
