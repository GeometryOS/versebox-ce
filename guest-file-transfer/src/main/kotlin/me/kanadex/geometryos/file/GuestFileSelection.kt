// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.file

// 内建文件选择器的选择语义：允许选哪几类、单选还是多选、标题与计数怎么措辞、
// 确认时落定成什么、新建文件夹的名字怎么判。
// 页面只渲染这里给出的字符串与集合，两套主题不各写一遍判定。

enum class SelectableKind { File, Folder }

data class SelectionMode(val files: Boolean, val folders: Boolean) {
    init {
        require(files || folders) { "至少要允许选择一类" }
    }

    fun allows(kind: SelectableKind): Boolean = when (kind) {
        SelectableKind.File -> files
        SelectableKind.Folder -> folders
    }

    companion object {
        val FilesOnly = SelectionMode(files = true, folders = false)
        val FoldersOnly = SelectionMode(files = false, folders = true)
        val Both = SelectionMode(files = true, folders = true)
    }
}

enum class Multiplicity { Single, Multiple }

data class GuestFileSelection(
    val files: List<String> = emptyList(),
    val folders: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = files.isEmpty() && folders.isEmpty()
    val size: Int get() = files.size + folders.size

    fun isSelected(kind: SelectableKind, key: String): Boolean = keys(kind).contains(key)

    fun keys(kind: SelectableKind): List<String> = when (kind) {
        SelectableKind.File -> files
        SelectableKind.Folder -> folders
    }

    fun toggle(kind: SelectableKind, key: String, mode: SelectionMode, multiplicity: Multiplicity): GuestFileSelection {
        require(mode.allows(kind)) { "本次不允许选择这一类" }
        val current = keys(kind)
        val removing = key in current
        val next = if (multiplicity == Multiplicity.Single) {
            if (removing) emptyList() else listOf(key)
        } else {
            if (removing) current - key else current + key
        }
        // 单选不跨类：选了文件夹就清掉文件，反之亦然。
        val others = if (multiplicity == Multiplicity.Single) emptyList() else other(kind)
        return rewrite(kind, next).rewriteOther(kind, others)
    }

    fun clear(mode: SelectionMode): GuestFileSelection = GuestFileSelection(
        files = if (mode.files) files else emptyList(),
        folders = if (mode.folders) folders else emptyList(),
    )

    /**
     * 确认时的落定结果。单选且一个都没点时，以当前所在文件夹为准（含根目录）；
     * 多选不适用这一条，空选择直接拒绝。这条分支只在点了确认时发生，选择过程中不预填。
     */
    fun confirmation(
        currentFolder: String,
        mode: SelectionMode,
        multiplicity: Multiplicity,
    ): ConfirmOutcome {
        if (multiplicity == Multiplicity.Single) {
            if (size > 1) return ConfirmOutcome.Rejected("单选模式下只能选择一个项目")
            if (size == 1) return ConfirmOutcome.Accepted(this)
            if (!mode.folders) return ConfirmOutcome.Rejected("请先选择一个文件")
            return ConfirmOutcome.Accepted(GuestFileSelection(folders = listOf(currentFolder)))
        }
        if (isEmpty) return ConfirmOutcome.Rejected("请先选择要处理的项目")
        return ConfirmOutcome.Accepted(this)
    }

    private fun other(kind: SelectableKind) = when (kind) {
        SelectableKind.File -> folders
        SelectableKind.Folder -> files
    }

    private fun rewrite(kind: SelectableKind, value: List<String>) = when (kind) {
        SelectableKind.File -> copy(files = value)
        SelectableKind.Folder -> copy(folders = value)
    }

    private fun rewriteOther(kind: SelectableKind, value: List<String>) = when (kind) {
        SelectableKind.File -> copy(folders = value)
        SelectableKind.Folder -> copy(files = value)
    }

    companion object {
        fun of(files: List<String> = emptyList(), folders: List<String> = emptyList()) =
            GuestFileSelection(files.distinct(), folders.distinct())
    }
}

sealed interface ConfirmOutcome {
    data class Accepted(val selection: GuestFileSelection) : ConfirmOutcome
    data class Rejected(val message: String) : ConfirmOutcome
}

object GuestPickerText {
    fun title(mode: SelectionMode, multiplicity: Multiplicity): String {
        val target = when {
            mode.files && mode.folders -> "文件或文件夹"
            mode.folders -> "文件夹"
            else -> "文件"
        }
        return if (multiplicity == Multiplicity.Single) "选择一个" + target else "选择" + target
    }

    fun count(selection: GuestFileSelection, mode: SelectionMode): String {
        if (selection.isEmpty) return "未选择"
        val parts = buildList {
            if (mode.files && selection.files.isNotEmpty()) add(selection.files.size.toString() + " 个文件")
            if (mode.folders && selection.folders.isNotEmpty()) add(selection.folders.size.toString() + " 个文件夹")
        }
        return "已选择 " + parts.joinToString(" ")
    }

    fun confirmHint(mode: SelectionMode, multiplicity: Multiplicity): String? =
        if (multiplicity == Multiplicity.Single && mode.folders) "未选择时，将以当前文件夹为准" else null

    const val NEW_FOLDER_TITLE = "新建文件夹"
    const val NEW_FOLDER_HINT = "留空则不能创建"
    const val NEW_FOLDER_ACTION = "创建"
}

/** 新建文件夹的名字判据；重名直接拒绝，不做静默改名。 */
sealed interface FolderNameCheck {
    data object Ok : FolderNameCheck
    data class Rejected(val message: String) : FolderNameCheck
}

object GuestFolderNamePolicy {
    private const val MAX_LENGTH = 255

    fun validate(name: String, occupied: Collection<String>): FolderNameCheck {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return FolderNameCheck.Rejected("请填写文件夹名称")
        if (trimmed.length > MAX_LENGTH) return FolderNameCheck.Rejected("文件夹名称过长")
        if (trimmed == "." || trimmed == ".." || '/' in trimmed || '\\' in trimmed || '\u0000' in trimmed) {
            return FolderNameCheck.Rejected("文件夹名称不能包含斜杠或上级目录")
        }
        if (occupied.any { it == trimmed }) return FolderNameCheck.Rejected("当前目录下已有同名项目")
        return FolderNameCheck.Ok
    }
}
