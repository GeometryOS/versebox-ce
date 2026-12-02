// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GuestExportUiStateTest {
    @Test fun defaultsToExpandedForBothSections() = runBlocking {
        val state = GuestExportUiState(RuntimeEnvironment.getApplication(), "vm-a")
        assertEquals(GuestExportUiState.Expansion(true, true), state.load())
    }

    @Test fun sectionsAndInstancesPersistIndependently() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val first = GuestExportUiState(context, "vm-a")
        val second = GuestExportUiState(context, "vm-b")

        first.setApps(false)
        assertEquals(false, first.load().apps)
        assertEquals(true, first.load().files)
        assertEquals(GuestExportUiState.Expansion(true, true), second.load())

        first.setFiles(false)
        assertEquals(false, first.load().apps)
        assertEquals(false, first.load().files)
        assertEquals(GuestExportUiState.Expansion(true, true), second.load())
    }

    @Test fun clearingSelectionsKeepsCollapseState() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val workspace = GuestExportWorkspace(context, "vm-c")
        workspace.updateDraft(GuestExportWorkspace.Draft(files = listOf(ImportDraft.Source("Download/a.txt", "a.txt"))))
        val state = GuestExportUiState(context, "vm-c")
        state.setApps(false)
        state.setFiles(false)

        workspace.clear()

        assertEquals(GuestExportUiState.Expansion(false, false), GuestExportUiState(context, "vm-c").load())
    }
}
