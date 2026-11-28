// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package io.a10vm.ui.page.miuix.vm

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.a10vm.ui.page.miuix.widgets.MiuixPageLoading
import io.a10vm.ui.page.miuix.widgets.MiuixSettingsScaffold
import io.a10vm.ui.page.miuix.widgets.miuixSection
import io.a10vm.ui.vm.rememberVmStatsViewModel
import top.yukonga.miuix.kmp.basic.BasicComponent

/*
 * 运行统计（Miuix 分支）。与 Material 3 分支共用同一份状态与文案来源，
 * 只是换成 miuix 的骨架与条目组件。
 */
@Composable
internal fun MiuixVmStatsPage(id: String, useBlur: Boolean) {
    val viewModel = rememberVmStatsViewModel(id)
    val state by viewModel.state.collectAsStateWithLifecycle()

    MiuixSettingsScaffold(
        title = "运行统计",
        enableBlur = useBlur,
        showBackButton = true,
        bottomContentPadding = 24.dp,
    ) {
        if (state.isLoading) {
            item(key = "loading") {
                MiuixPageLoading("正在读取运行统计…", Modifier.fillParentMaxSize())
            }
        } else if (state.missing) {
            miuixSection("运行统计") {
                BasicComponent(title = "这台虚拟机已不存在", summary = "它可能已被删除。")
            }
        } else {
            miuixSection("运行统计") {
                BasicComponent(title = "创建日期", summary = state.created)
                BasicComponent(
                    title = "最新启动日期",
                    summary = state.booted,
                )
                BasicComponent(title = "运行时长", summary = state.duration)
            }
        }
    }
}
