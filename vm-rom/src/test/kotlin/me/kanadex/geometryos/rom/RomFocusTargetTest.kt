// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.rom

import org.junit.Assert.assertEquals
import org.junit.Test

class RomFocusTargetTest {
    private fun row(source: RomSource, payload: String) = RomRow(
        key = "android15@1.0.0",
        id = "android15",
        version = "1.0.0",
        displayName = "Android 15",
        description = "",
        androidVersion = "15",
        apiLevel = 35,
        source = source,
        state = RomState.Pending,
        payloadSha256 = payload,
    )

    @Test fun sameVersionRowsResolveToTheirOwnRowId() {
        val builtin = row(RomSource.Builtin, "new-content")
        val imported = row(RomSource.Imported, "old-content")
        val rows = listOf(builtin, imported)

        assertEquals(builtin, rows.focused(builtin.rowId, builtin.key))
        assertEquals(imported, rows.focused(imported.rowId, imported.key))
    }

    @Test fun missingRowIdFallsBackToTheVersionKey() {
        val builtin = row(RomSource.Builtin, "new-content")
        val imported = row(RomSource.Imported, "old-content")
        assertEquals(builtin, listOf(builtin, imported).focused(null, builtin.key))
    }

    @Test fun unknownRowIdFallsBackToVersionKey() {
        val builtin = row(RomSource.Builtin, "new-content")
        assertEquals(builtin, listOf(builtin).focused("builtin:android15@1.0.0@other", builtin.key))
    }
}
