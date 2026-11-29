// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.audit.policy

/*
 * 客体源日志文件的容量裁决。
 *
 * 源文件只是缓冲的输入，不是保留目标：它被缓冲读完就可以清零，内容已经在缓冲里。
 * 没读完时一律不动。宁可让文件暂时超限，也不能在"读完"和"清零"之间丢掉还没进缓冲的行。
 */
object SourceLogRetention {
    enum class Action { KEEP, RESET }

    /**
     * [size] 是文件当前字节，[consumed] 是缓冲已经读到的位置。
     * 只有"到达上限"且"已经读完"才返回 [Action.RESET]。
     */
    fun decide(size: Long, consumed: Long, capBytes: Long): Action = when {
        capBytes <= 0L -> Action.KEEP
        size < capBytes -> Action.KEEP
        consumed < size -> Action.KEEP
        else -> Action.RESET
    }

    /** 显示日志只保留尾部，不参与客体的行式缓冲。 */
    fun exceedsWindow(size: Long, capBytes: Long): Boolean = capBytes > 0L && size > capBytes
}
