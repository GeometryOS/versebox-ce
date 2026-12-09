// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.mapping

// 每台虚拟机独立的路径映射规则：上限、默认命名、链接名冲突、展示文案与审计排版。
// 规则本身不碰文件系统，落库与建链在 app 层；这里只回答"这条规则合不合法、显示成什么"。

data class PathMappingRule(
    val id: String,
    val name: String,
    val hostPath: String,
    val guestDirectory: String,
    val linkName: String,
) {
    val guestPath: String get() = join(guestDirectory, linkName)

    /** 列表副标题与审计结论共用的一行：宿主目录与客体链接位置。 */
    val summary: String get() = hostPath + " <=> 虚拟机" + guestPath

    companion object {
        fun join(directory: String, name: String): String {
            val base = directory.trimEnd('/')
            return if (base.isEmpty()) "/" + name else base + "/" + name
        }
    }
}

enum class MappingRejection {
    LimitReached,
    BlankName,
    InvalidHostPath,
    InvalidGuestDirectory,
    InvalidLinkName,
    LinkNameConflict,
    DuplicateRule,
}

sealed interface MappingCheck {
    data object Ok : MappingCheck
    data class Rejected(val reason: MappingRejection, val message: String) : MappingCheck
}

object PathMappingPolicy {
    const val LIMIT = 10

    /** 默认命名只补齐最小的空号，删掉规则后不会与既有名字撞车。 */
    fun defaultName(existing: Collection<PathMappingRule>): String {
        val used = existing.mapTo(mutableSetOf()) { it.name }
        for (index in 1..LIMIT) {
            val candidate = "规则" + index
            if (candidate !in used) return candidate
        }
        return "规则" + (existing.size + 1)
    }

    /** 链接名取宿主目录的最后一段；取不出来时返回 null，由调用方要求用户改选。 */
    fun linkNameFor(hostPath: String): String? = hostPath.trimEnd('/')
        .substringAfterLast('/')
        .trim()
        .takeIf { isPlainName(it) }

    fun validate(
        candidate: PathMappingRule,
        siblings: Collection<PathMappingRule>,
        occupiedEntries: Set<String>,
        isNew: Boolean,
    ): MappingCheck {
        if (candidate.name.isBlank()) return MappingCheck.Rejected(MappingRejection.BlankName, "请填写规则名称")
        if (isNew && siblings.size >= LIMIT) {
            return MappingCheck.Rejected(MappingRejection.LimitReached, "每台虚拟机最多 " + LIMIT + " 条路径映射")
        }
        if (!isAbsolute(candidate.hostPath)) {
            return MappingCheck.Rejected(MappingRejection.InvalidHostPath, "宿主目录必须是完整路径")
        }
        if (!isAbsolute(candidate.guestDirectory)) {
            return MappingCheck.Rejected(MappingRejection.InvalidGuestDirectory, "虚拟机目录必须是完整路径")
        }
        if (!isPlainName(candidate.linkName)) {
            return MappingCheck.Rejected(MappingRejection.InvalidLinkName, "链接名称不能包含斜杠或上级目录")
        }
        // 同一目录下不允许两条规则指向同一个链接名，否则第二条会覆盖第一条。
        val duplicatedByRule = siblings.any {
            it.id != candidate.id &&
                normalize(it.guestDirectory) == normalize(candidate.guestDirectory) &&
                it.linkName == candidate.linkName
        }
        if (duplicatedByRule) {
            return MappingCheck.Rejected(MappingRejection.LinkNameConflict, "该目录下已有同名映射")
        }
        // 目标位置已有同名文件或文件夹时拒绝创建，避免把用户数据顶掉。
        if (candidate.linkName in occupiedEntries) {
            return MappingCheck.Rejected(MappingRejection.LinkNameConflict, "该目录下已存在同名文件或文件夹")
        }
        if (siblings.any { it.id != candidate.id && it.hostPath == candidate.hostPath && normalize(it.guestPath) == normalize(candidate.guestPath) }) {
            return MappingCheck.Rejected(MappingRejection.DuplicateRule, "这条映射已经存在")
        }
        return MappingCheck.Ok
    }

    /** 审计与详情共用：旧值在上、箭头居中、新值在下，两边用等宽框对齐。 */
    fun changeBlock(before: String?, after: String?): String {
        val top = before?.takeIf { it.isNotBlank() } ?: "（未设置）"
        val bottom = after?.takeIf { it.isNotBlank() } ?: "（未设置）"
        val width = maxOf(top.length, bottom.length, 6) + 2
        val border = "┌" + "─".repeat(width) + "┐"
        val footer = "└" + "─".repeat(width) + "┘"
        return buildString {
            appendLine(border)
            appendLine("│" + pad(top, width) + "│")
            appendLine("│" + center("⇓⇑", width) + "│")
            appendLine("│" + pad(bottom, width) + "│")
            append(footer)
        }
    }

    fun hostPathProblem(path: String): String? = when {
        !isAbsolute(path) -> "请选择完整的宿主目录"
        !path.startsWith("/storage/") && !path.startsWith("/mnt/") -> "该目录不在共享存储内，虚拟机无法直接访问"
        else -> null
    }

    private fun pad(value: String, width: Int) = " " + value.padEnd(width - 2) + " "

    private fun center(value: String, width: Int): String {
        val room = width - value.length
        val left = room / 2
        return " ".repeat(left) + value + " ".repeat(room - left)
    }

    private fun isAbsolute(path: String): Boolean =
        path.startsWith('/') && ".." !in path.split('/') && path.length <= 4096

    private fun isPlainName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\u0000' !in name && name.length <= 255

    private fun normalize(path: String): String = path.trimEnd('/').ifEmpty { "/" }
}
