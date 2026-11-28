// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.shared

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/*
 * 时间戳到用户可见文字的唯一样式来源。备份详情、备份列表、运行统计都调用这里，
 * 避免各页面各写一份格式。缺失或非法值统一输出“未知”。
 */
object TimestampText {
    private val dateTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

    fun dateTime(epochMillis: Long?, zone: ZoneId = ZoneId.systemDefault()): String =
        epochMillis?.takeIf { it > 0L }?.let { dateTime.withZone(zone).format(Instant.ofEpochMilli(it)) }.orEmpty()

    fun dateTimeOrUnknown(epochMillis: Long?, zone: ZoneId = ZoneId.systemDefault()): String =
        dateTime(epochMillis, zone).ifEmpty { "未知" }

    /** 时长按“x 小时 y 分 z 秒”给出，秒级精度；负数与 0 都按 0 处理。 */
    fun duration(millis: Long): String {
        val total = TimeUnit.MILLISECONDS.toSeconds(millis.coerceAtLeast(0L))
        val hours = total / 3600
        val minutes = total % 3600 / 60
        val seconds = total % 60
        return when {
            hours > 0 -> hours.toString() + " 小时 " + minutes + " 分 " + seconds + " 秒"
            minutes > 0 -> minutes.toString() + " 分 " + seconds + " 秒"
            else -> seconds.toString() + " 秒"
        }
    }
}