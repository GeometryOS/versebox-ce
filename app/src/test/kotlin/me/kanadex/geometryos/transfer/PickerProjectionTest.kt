// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.transfer

import org.junit.Assert.assertEquals
import org.junit.Test

class PickerProjectionTest {
    private val rows = listOf(
        AppEntry(ImportDraft.Source("com.beta", "Beta"), installed = 200, updated = 20),
        AppEntry(ImportDraft.Source("com.alpha", "Alpha"), installed = 100, updated = 30),
        AppEntry(ImportDraft.Source("com.gamma", "Gamma"), installed = 300, updated = 10),
    )

    @Test fun sortsByNamePackageInstallAndUpdateInBothDirections() {
        fun keys(order: SourceOrder, reverse: Boolean) =
            projectSources(rows, "", order, reverse).map { it.source.key }

        assertEquals(listOf("com.alpha", "com.beta", "com.gamma"), keys(SourceOrder.Name, false))
        assertEquals(listOf("com.gamma", "com.beta", "com.alpha"), keys(SourceOrder.Name, true))
        assertEquals(listOf("com.alpha", "com.beta", "com.gamma"), keys(SourceOrder.Package, false))
        assertEquals(listOf("com.alpha", "com.beta", "com.gamma"), keys(SourceOrder.Installed, false))
        assertEquals(listOf("com.gamma", "com.beta", "com.alpha"), keys(SourceOrder.Updated, false))
    }

    @Test fun matchesAllWordsAgainstLabelAndPackage() {
        val result = projectSources(rows, "beta com", SourceOrder.Name, false)
        assertEquals(listOf("com.beta"), result.map { it.source.key })
        assertEquals(rows.size, projectSources(rows, "   ", SourceOrder.Name, false).size)
        assertEquals(0, projectSources(rows, "missing", SourceOrder.Name, false).size)
    }
}
