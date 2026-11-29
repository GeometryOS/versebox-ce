// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.audit

/*
 * 缓冲容量上限。按容量算，不按时间算：写满之后新日志覆盖最老的整段，
 * 所以一次长会话不会因为"跑了两小时"就把早期的崩溃行挤掉，只有真的写满才会。
 *
 * 取值集合同时是设置页的选项来源，label 也是设置导入导出里存的那个值。
 */
enum class LogBufferCapacity(val label: String, kib: Int) {
    K256("256K", 256),
    K512("512K", 512),
    M1("1M", 1024),
    M2("2M", 2048),
    M4("4M", 4096),
    M8("8M", 8192),
    M16("16M", 16384);

    val bytes: Int = kib * 1024

    companion object {
        val DEFAULT = M4

        fun decode(value: String?): LogBufferCapacity = entries.firstOrNull { it.label == value } ?: DEFAULT
    }
}
