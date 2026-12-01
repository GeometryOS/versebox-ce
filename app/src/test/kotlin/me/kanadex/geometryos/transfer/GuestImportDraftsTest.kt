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
