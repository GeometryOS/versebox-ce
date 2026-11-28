// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.page.miuix.vm

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.compose.ui.zIndex
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.a10vm.ui.page.miuix.widgets.MiuixListMetrics
import top.yukonga.miuix.kmp.basic.InputField
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 虚拟机列表的搜索层（Miuix 分支），折叠输入框与展开后的整页结果由同一个状态机驱动。
 *
 * 展开不是"把 InputField 撑大"，而是一层盖住列表的独立表面：顶边距从折叠输入框在窗口里的位置
 * 动画到状态栏下沿，期间用不透明底色遮住底下的列表，并吞掉所有触摸，避免用户点到看不见的卡片。
 *
 * 输入框只用库里的 [InputField]，展开层的层级、位移与取消按钮由本文件负责，参考实现是
 * SukiSU-Nova 超级用户页的 SearchStatus 与 SearchPager。
 */

/** 展开后输入框顶边距等于状态栏高度加这个值，多出来的部分由 300ms 位移吸收。 */
private val ExpandedTopGap = 5.dp

/** 折叠输入框下沿到下一行的间距，与展开层里输入框的下边距取同一个值。 */
private val FieldBottomGap = 6.dp

/** 旋转屏幕后保留展开态与查询，与列表自身的滚动状态一致。 */
val VmSearchStatusSaver: Saver<VmSearchStatus, Any> = listSaver(
    save = { listOf(it.label, it.query, it.stage.name, it.offsetY.value) },
    restore = {
        VmSearchStatus(
            label = it[0] as String,
            query = it[1] as String,
            stage = VmSearchStatus.Stage.valueOf(it[2] as String),
            offsetY = (it[3] as Float).dp,
        )
    },
)

data class VmSearchStatus(
    val label: String,
    val query: String = "",
    val stage: Stage = Stage.Collapsed,
    val offsetY: Dp = 0.dp,
) {
    fun isExpanded() = stage == Stage.Expanded
    fun isCollapsed() = stage == Stage.Collapsed
    fun shouldExpand() = stage == Stage.Expanded || stage == Stage.Expanding
    fun shouldCollapsed() = stage == Stage.Collapsed || stage == Stage.Collapsing
    fun isAnimatingExpand() = stage == Stage.Expanding

    fun onAnimationComplete(): VmSearchStatus = when (stage) {
        Stage.Expanding -> copy(stage = Stage.Expanded)
        Stage.Collapsing -> copy(query = "", stage = Stage.Collapsed)
        else -> this
    }

    enum class Stage { Expanded, Expanding, Collapsed, Collapsing }
}

/**
 * 折叠态输入框，摆在列表骨架的顶栏下方。
 *
 * 它同时承担测量职责：把自身在窗口里的 Y 记进 [VmSearchStatus.offsetY]，展开层才知道从哪里起飞。
 * 展开期间保持组合但透明，否则测量值会在动画途中变成零，第二次展开就会从屏幕顶端开始。
 */
@Composable
internal fun MiuixVmSearchTopBarField(
    status: VmSearchStatus,
    onStatusChange: (VmSearchStatus) -> Unit,
    topPadding: Dp = MiuixListMetrics.SectionGap,
) {
    val density = LocalDensity.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (status.isCollapsed()) 1f else 0f)
            .onGloballyPositioned { coordinates ->
                with(density) {
                    val offset = coordinates.positionInWindow().y.toDp()
                    if (status.offsetY != offset) onStatusChange(status.copy(offsetY = offset))
                }
            }
            .then(
                if (status.isCollapsed()) {
                    Modifier.pointerInput(Unit) {
                        detectTapGestures {
                            onStatusChange(status.copy(stage = VmSearchStatus.Stage.Expanding))
                        }
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        InputField(
            query = "",
            onQueryChange = { },
            onSearch = { },
            expanded = false,
            onExpandedChange = { },
            enabled = false,
            label = status.label,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .padding(top = topPadding, bottom = FieldBottomGap),
        )
    }
}

/**
 * 展开层。调用方把它放在页面最后一个子节点，它才盖得住顶栏与列表。
 *
 * 收起动画没结束前仍然吸收触摸，否则最后 300ms 里用户点到的是正在淡出的结果行。
 */
@Composable
internal fun MiuixVmSearchSurface(
    status: VmSearchStatus,
    onStatusChange: (VmSearchStatus) -> Unit,
    topPadding: Dp = MiuixListMetrics.SectionGap,
    results: @Composable () -> Unit,
) {
    val systemBarsTop = WindowInsets.systemBars.asPaddingValues().calculateTopPadding()
    val surfaceColor = MiuixTheme.colorScheme.surface
    // 动画完成与取消都按最新状态结算：点结果时页面会直接把阶段置为 Collapsed，
    // 若这里用组合时的旧值，迟到的完成回调会把已经收起的搜索又推回 Expanded。
    val latest by rememberUpdatedState(status)
    val animatedTop by animateDpAsState(
        targetValue = if (status.shouldExpand()) systemBarsTop + ExpandedTopGap else max(status.offsetY, 0.dp),
        animationSpec = tween(durationMillis = 300, easing = LinearOutSlowInEasing),
        label = "VmSearchSurfaceTop",
    ) {
        onStatusChange(latest.onAnimationComplete())
    }
    val surfaceAlpha by animateFloatAsState(
        targetValue = if (status.shouldExpand()) 1f else 0f,
        animationSpec = tween(durationMillis = 200, easing = LinearOutSlowInEasing),
        label = "VmSearchSurfaceAlpha",
    )
    val collapse = { onStatusChange(latest.copy(query = "", stage = VmSearchStatus.Stage.Collapsing)) }
    if (status.shouldExpand()) {
        val navEventState = rememberNavigationEventState(NavigationEventInfo.None)
        NavigationBackHandler(state = navEventState, isBackEnabled = true, onBackCompleted = collapse)
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(5f)
            .drawBehind { drawRect(surfaceColor.copy(alpha = surfaceAlpha)) }
            .then(
                if (!status.isCollapsed()) {
                    Modifier
                        .pointerInput(Unit) { detectTapGestures { } }
                        .draggable(
                            state = rememberDraggableState { },
                            orientation = Orientation.Horizontal,
                        )
                } else {
                    Modifier
                },
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = animatedTop)
                .then(if (status.isCollapsed()) Modifier else Modifier.background(surfaceColor)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!status.isCollapsed()) {
                Box(modifier = Modifier.weight(1f).background(surfaceColor)) {
                    InputField(
                        query = status.query,
                        onQueryChange = { onStatusChange(status.copy(query = it)) },
                        onSearch = { },
                        expanded = true,
                        onExpandedChange = { },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(top = topPadding, bottom = FieldBottomGap),
                    )
                }
            }
            AnimatedVisibility(
                visible = status.isExpanded() || status.isAnimatingExpand(),
                enter = expandHorizontally() + slideInHorizontally(initialOffsetX = { it }),
                exit = shrinkHorizontally() + slideOutHorizontally(targetOffsetX = { it }),
            ) {
                Text(
                    text = "取消",
                    fontWeight = FontWeight.Bold,
                    color = MiuixTheme.colorScheme.primary,
                    modifier = Modifier
                        .padding(start = 4.dp, end = 16.dp, top = topPadding, bottom = FieldBottomGap)
                        .clickable(interactionSource = null, indication = null) { collapse() },
                )
            }
        }
        AnimatedVisibility(
            visible = status.isExpanded(),
            modifier = Modifier.fillMaxSize().zIndex(1f),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            results()
        }
    }
}
