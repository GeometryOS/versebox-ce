// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.audit.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveRecordTasksTest {
    @Test fun registersAndTerminatesOnlyTheRequestedRecord() {
        var first = 0
        var second = 0
        val a = ActiveRecordTasks.register(900_001L) { first++ }
        val b = ActiveRecordTasks.register(900_002L) { second++ }
        assertEquals(setOf(900_001L, 900_002L), ActiveRecordTasks.cancellable.value)

        assertTrue(ActiveRecordTasks.terminate(900_001L))
        assertEquals(1, first)
        assertEquals(0, second)
        assertEquals(setOf(900_002L), ActiveRecordTasks.cancellable.value)
        assertFalse(ActiveRecordTasks.terminate(900_001L))
        a.close()
        b.close()
        assertTrue(ActiveRecordTasks.cancellable.value.isEmpty())
    }

    @Test fun closedRegistrationCannotBeTerminated() {
        var fired = 0
        val entry = ActiveRecordTasks.register(900_003L) { fired++ }
        entry.close()
        assertFalse(ActiveRecordTasks.terminate(900_003L))
        assertEquals(0, fired)
    }
}
