// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.page.main.vm

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ExpandedFullScreenContainedSearchBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SearchBar
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.SearchBarState
import androidx.compose.material3.SearchBarValue
import androidx.compose.material3.rememberContainedSearchBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.a10vm.ui.icons.AppIcons
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * 虚拟机列表的搜索宿主（Material 3 分支），折叠输入框与全屏结果页是同一个 SearchBarState。
 *
 * 输入框只有一份 [SearchBarDefaults.InputField]，折叠时挂在 [SearchBar] 下，展开时由
 * [ExpandedFullScreenContainedSearchBar] 接过去铺满全屏，所以展开是同一个控件在长大，
 * 不是另开一页。结果列表由调用方通过 [results] 传入，条目键与主列表一致。
 *
 * 展开态归调用方持有（[expanded]），因为结果跳转要先收搜索再进二级页；本组件只做同步，
 * 不自己留第二份状态。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun VmSearchBarHost(
    query: String,
    onQueryChange: (String) -> Unit,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    results: @Composable ColumnScope.(bottomPadding: Dp) -> Unit,
) {
    val barState = rememberContainedSearchBarState()
    val textState = rememberTextFieldState()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val latestQuery by rememberUpdatedState(query)

    val collapse: () -> Unit = {
        onQueryChange("")
        onExpandedChange(false)
        focusManager.clearFocus()
        keyboard?.hide()
    }

    LaunchedEffect(expanded) {
        if (expanded && barState.targetValue != SearchBarValue.Expanded) barState.animateToExpanded()
        if (!expanded && barState.targetValue != SearchBarValue.Collapsed) barState.animateToCollapsed()
    }
    LaunchedEffect(barState) {
        snapshotFlow { barState.targetValue }
            .distinctUntilChanged()
            .collect { onExpandedChange(it == SearchBarValue.Expanded) }
    }
    LaunchedEffect(query) {
        if (textState.text.toString() != query) textState.setTextAndPlaceCursorAtEnd(query)
    }
    LaunchedEffect(textState) {
        snapshotFlow { textState.text.toString() }
            .distinctUntilChanged()
            .collect { if (it != latestQuery) onQueryChange(it) }
    }
    BackHandler(enabled = expanded) { collapse() }

    val inputField: @Composable () -> Unit = {
        VmSearchInput(
            textState = textState,
            barState = barState,
            expanded = expanded,
            onBack = collapse,
            onClear = {
                textState.setTextAndPlaceCursorAtEnd("")
                onQueryChange("")
            },
        )
    }

    Column(modifier) {
        SearchBar(
            state = barState,
            inputField = inputField,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 13.dp),
        )
    }
    ExpandedFullScreenContainedSearchBar(
        state = barState,
        inputField = inputField,
        windowInsets = {
            SearchBarDefaults.fullScreenWindowInsets.only(
                WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
            )
        },
        content = {
            results(SearchBarDefaults.fullScreenWindowInsets.asPaddingValues().calculateBottomPadding())
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VmSearchInput(
    textState: TextFieldState,
    barState: SearchBarState,
    expanded: Boolean,
    onBack: () -> Unit,
    onClear: () -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    SearchBarDefaults.InputField(
        textFieldState = textState,
        searchBarState = barState,
        onSearch = {
            focusManager.clearFocus()
            keyboard?.hide()
        },
        leadingIcon = {
            if (expanded) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.padding(end = 8.dp),
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                ) { Icon(AppIcons.ArrowBack, contentDescription = "退出搜索") }
            } else {
                Icon(AppIcons.Search, contentDescription = null)
            }
        },
        trailingIcon = {
            if (expanded && textState.text.isNotEmpty()) {
                IconButton(onClick = onClear) { Icon(AppIcons.Close, contentDescription = "清空搜索") }
            }
        },
    )
}
