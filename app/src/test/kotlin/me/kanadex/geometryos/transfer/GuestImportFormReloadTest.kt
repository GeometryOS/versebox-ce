// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
class GuestImportFormReloadTest {
    @Test fun reloadPicksUpSelectionWrittenByAnotherPage() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val drafts = GuestImportDrafts(context, "vm-reload")
        drafts.save(ImportDraft().selecting(ImportDraft.Category.File, listOf(ImportDraft.Source("content://f", "photo.jpg"))))

        val form = GuestImportForm(drafts, CoroutineScope(Dispatchers.Unconfined))
        awaitIdle { !form.busy }
        assertEquals(listOf("content://f"), form.draft.files.map { it.key })

        drafts.save(ImportDraft().selecting(ImportDraft.Category.Application, listOf(ImportDraft.Source("com.a", "Alpha"))))
        form.reloadNow()

        assertEquals(listOf("com.a"), form.draft.applications.map { it.key })
        assertTrue(form.draft.files.isEmpty())
    }

    private fun awaitIdle(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 2_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("等待状态超时", condition())
    }
}
