// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.file

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestFileSelectionTest {
    private val files = SelectionMode.FilesOnly
    private val folders = SelectionMode.FoldersOnly
    private val both = SelectionMode.Both

    @Test fun titleFollowsModeAndMultiplicity() {
        assertEquals("选择文件", GuestPickerText.title(files, Multiplicity.Multiple))
        assertEquals("选择文件夹", GuestPickerText.title(folders, Multiplicity.Multiple))
        assertEquals("选择文件或文件夹", GuestPickerText.title(both, Multiplicity.Multiple))
        assertEquals("选择一个文件夹", GuestPickerText.title(folders, Multiplicity.Single))
        assertEquals("选择一个文件或文件夹", GuestPickerText.title(both, Multiplicity.Single))
    }

    @Test fun countOnlyMentionsAllowedKinds() {
        val selection = GuestFileSelection.of(files = listOf("a", "b"), folders = listOf("c"))
        assertEquals("已选择 2 个文件 1 个文件夹", GuestPickerText.count(selection, both))
        assertEquals("已选择 2 个文件", GuestPickerText.count(selection, files))
        assertEquals("已选择 1 个文件夹", GuestPickerText.count(selection, folders))
        assertEquals("未选择", GuestPickerText.count(GuestFileSelection(), both))
    }

    @Test fun singleConfirmWithoutSelectionUsesCurrentFolder() {
        val outcome = GuestFileSelection().confirmation("/storage/emulated/0/Download", folders, Multiplicity.Single)
        assertTrue(outcome is ConfirmOutcome.Accepted)
        assertEquals(listOf("/storage/emulated/0/Download"), (outcome as ConfirmOutcome.Accepted).selection.folders)
    }

    @Test fun singleConfirmKeepsExplicitFolderInsteadOfCurrentFolder() {
        val selection = GuestFileSelection(folders = listOf("/storage/emulated/0/DCIM"))
        val outcome = selection.confirmation("/storage/emulated/0/Download", folders, Multiplicity.Single)
        assertEquals(listOf("/storage/emulated/0/DCIM"), (outcome as ConfirmOutcome.Accepted).selection.folders)
    }

    @Test fun filesOnlySingleWithoutSelectionIsRejected() {
        val outcome = GuestFileSelection().confirmation("/storage/emulated/0", files, Multiplicity.Single)
        assertTrue(outcome is ConfirmOutcome.Rejected)
    }

    @Test fun multipleConfirmRequiresSomethingSelected() {
        assertTrue(GuestFileSelection().confirmation("/storage/emulated/0", both, Multiplicity.Multiple) is ConfirmOutcome.Rejected)
    }

    @Test fun singleModeReplacesPreviousSelection() {
        val first = GuestFileSelection().toggle(SelectableKind.Folder, "/a", folders, Multiplicity.Single)
        val second = first.toggle(SelectableKind.Folder, "/b", folders, Multiplicity.Single)
        assertEquals(listOf("/b"), second.folders)
    }

    @Test fun toggleFollowsMode() {
        val outcome = runCatching { GuestFileSelection().toggle(SelectableKind.Folder, "/a", files, Multiplicity.Multiple) }
        assertTrue(outcome.isFailure)
    }

    @Test fun clearDropsKindsTheModeForbids() {
        val selection = GuestFileSelection.of(files = listOf("a"), folders = listOf("b"))
        assertEquals(GuestFileSelection(files = listOf("a")), selection.clear(files))
        assertEquals(GuestFileSelection(folders = listOf("b")), selection.clear(folders))
    }

    @Test fun folderNameRejectsEmptyTraversalAndDuplicates() {
        assertTrue(GuestFolderNamePolicy.validate("  ", emptyList()) is FolderNameCheck.Rejected)
        assertTrue(GuestFolderNamePolicy.validate("a/b", emptyList()) is FolderNameCheck.Rejected)
        assertTrue(GuestFolderNamePolicy.validate("..", emptyList()) is FolderNameCheck.Rejected)
        assertTrue(GuestFolderNamePolicy.validate("DCIM", listOf("DCIM")) is FolderNameCheck.Rejected)
        assertTrue(GuestFolderNamePolicy.validate("DCIM", listOf("Download")) is FolderNameCheck.Ok)
    }
}
