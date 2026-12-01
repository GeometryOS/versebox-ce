// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportDraftTest {
    private val appA = ImportDraft.Source("com.sample.alpha", "Alpha")
    private val appB = ImportDraft.Source("com.sample.beta", "Beta")
    private val apk = ImportDraft.Source("content://apk/1", "installer.apk")
    private val file = ImportDraft.Source("content://file/1", "installer.apk")

    @Test fun keepsSelectionIndependentAcrossAllCategories() {
        val draft = ImportDraft()
            .selecting(ImportDraft.Category.Application, listOf(appA, appB))
            .selecting(ImportDraft.Category.Package, listOf(apk))
            .selecting(ImportDraft.Category.File, listOf(file))

        assertEquals(listOf(appA, appB), draft.applications)
        assertEquals(listOf(apk), draft.packages)
        assertEquals(listOf(file), draft.files)
    }

    @Test fun removingSelectionDoesNotClearOtherCategories() {
        val draft = ImportDraft(listOf(appA), listOf(apk), listOf(file))
            .selecting(ImportDraft.Category.Application, emptyList())

        assertTrue(draft.applications.isEmpty())
        assertEquals(listOf(apk), draft.packages)
        assertEquals(listOf(file), draft.files)
    }

    @Test fun planCreatesOneTaskPerAppOrApkAndOneBatchForFiles() {
        val plan = ImportDraft(listOf(appA, appB), listOf(apk), listOf(file, apk)).plan()

        assertEquals(4, plan.size)
        assertEquals(ImportDraft.Category.Application, plan[0].category)
        assertEquals(ImportDraft.Category.Application, plan[1].category)
        assertEquals(ImportDraft.Category.Package, plan[2].category)
        assertEquals(ImportDraft.Category.File, plan[3].category)
        assertEquals(listOf(file, apk), plan[3].sources)
    }

    @Test fun summaryUsesFirstSpecificNameAndCount() {
        assertEquals("installer.apk", ImportDraft.summarize(listOf(apk)))
        assertEquals("installer.apk 等2项", ImportDraft.summarize(listOf(apk, file)))
    }
}
