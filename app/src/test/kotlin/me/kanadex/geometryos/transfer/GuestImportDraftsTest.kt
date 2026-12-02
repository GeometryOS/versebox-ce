// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GuestImportDraftsTest {
    @Test fun draftsStayPerInstanceAndReplaceInPlace() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val first = GuestImportDrafts(context, "vm-a")
        val second = GuestImportDrafts(context, "vm-b")

        first.save(ImportDraft().selecting(ImportDraft.Category.Application, listOf(ImportDraft.Source("com.a", "Alpha"))))
        second.save(ImportDraft().selecting(ImportDraft.Category.File, listOf(ImportDraft.Source("content://f", "photo.jpg"))))

        assertEquals(listOf("com.a"), first.load().applications.map { it.key })
        assertTrue(second.load().applications.isEmpty())
        assertEquals(listOf("content://f"), second.load().files.map { it.key })
    }

    @Test fun exportWorkspaceRetainsPublishedOutputAcrossRecoveryAndIsolatesDeletion() {
        val context = RuntimeEnvironment.getApplication()
        val first = GuestExportWorkspace(context, "export-a")
        val second = GuestExportWorkspace(context, "export-b")
        val draft = GuestExportWorkspace.Draft(files = listOf(ImportDraft.Source("Download/example.txt", "example.txt")))
        first.updateDraft(draft)
        second.updateDraft(draft)
        val stage = first.newStage(1)
        val archive = GuestExportArchive()
        val artifact = archive.prepare(stage, "VM", draft.selection, {
            listOf(GuestExportArchive.Source(it.key) { "example".byteInputStream() })
        })
        val saved = first.publish(1, draft, artifact)
        val interrupted = first.newStage(2)
        java.nio.file.Files.write(interrupted.resolve("partial"), byteArrayOf(1))
        first.discardInterrupted(2)
        first.discardInterrupted(1)
        assertTrue(java.nio.file.Files.notExists(interrupted))
        assertTrue(java.nio.file.Files.isRegularFile(saved.artifact.path))
        assertEquals(saved, GuestExportWorkspace(context, "export-a").load().ready)
        first.clear()
        assertEquals(GuestExportWorkspace.State(), first.load())
        assertTrue(java.nio.file.Files.notExists(saved.artifact.path))
        assertEquals(draft, second.load().draft)
    }

    @Test fun replacingDraftDropsOtherCategories() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val drafts = GuestImportDrafts(context, "vm-c")
        drafts.save(
            ImportDraft()
                .selecting(ImportDraft.Category.Application, listOf(ImportDraft.Source("com.a", "Alpha")))
                .selecting(ImportDraft.Category.File, listOf(ImportDraft.Source("content://f", "photo.jpg"))),
        )
        drafts.save(ImportDraft().selecting(ImportDraft.Category.File, listOf(ImportDraft.Source("content://g", "clip.mp4"))))

        val loaded = drafts.load()
        assertTrue(loaded.applications.isEmpty())
        assertEquals(listOf("content://g"), loaded.files.map { it.key })
    }
}
