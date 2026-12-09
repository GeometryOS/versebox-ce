// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.page.main.widget.setting

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.systemBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// 右下角悬浮按钮随列表滚动的收起与回位。
// 判据是指针位移而不是可见项位置：列表很短、没有可滚内容时仍然能收到位移，也能收起。
// 收起后按钮要整块落到列表下方，位移量由按钮高度、外边距与页面底部那一层共同决定。

private const val FlipDistance = 50f
private val FabHeight = 56.dp
private val FabMargin = 20.dp
private const val FlipMillis = 350

// 平移量必须是 State：调用方在组合里读它才会重建，否则收起后页面不重组，按钮停在原地。
class ScrollAwareFab(val offset: State<Dp>, val connection: NestedScrollConnection)

/**
 * 宿主壳里的悬浮按钮与页面里的列表之间的一根线。
 *
 * 按钮挂在主壳的 Scaffold 上（要参与 Tab 切换的显隐），列表在页面里，两者不在同一棵组合树；
 * 页面把 [offset] 写进来，壳读它做位移，机制仍只有 [rememberScrollAwareFab] 一份。
 */
@Stable
class ScrollAwayFabState {
    var offset by mutableStateOf(0.dp)
}

/**
 * @param bottomInset 按钮下方那一层的高度，也就是页面底部让位给底栏或选择栏的量。
 *   收起时要越过它才算真的离开屏幕。
 */
@Composable
fun rememberScrollAwareFab(listState: LazyListState, bottomInset: Dp = 0.dp): ScrollAwareFab {
    var visible by remember(listState) { mutableStateOf(true) }
    var travel by remember(listState) { mutableFloatStateOf(0f) }
    val connection = remember(listState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                travel += available.y
                if (travel < -FlipDistance) {
                    if (visible) visible = false
                    travel = 0f
                } else if (travel > FlipDistance) {
                    if (!visible) visible = true
                    travel = 0f
                }
                return Offset.Zero
            }
        }
    }
    val hidden = FabHeight + FabMargin + bottomInset +
        WindowInsets.systemBars.asPaddingValues().calculateBottomPadding()
    val offset = animateDpAsState(
        targetValue = if (visible) 0.dp else hidden,
        animationSpec = tween(durationMillis = FlipMillis),
        label = "ScrollAwareFab",
    )
    return ScrollAwareFab(offset, connection)
}
