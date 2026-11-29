package me.kanadex.geometryos.audit.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceLogRetentionTest {
    private val cap = 1024L

    @Test
    fun `file under the cap is never touched`() {
        assertEquals(SourceLogRetention.Action.KEEP, SourceLogRetention.decide(512, 512, cap))
    }

    @Test
    fun `file over the cap stays until the buffer has read it`() {
        assertEquals(SourceLogRetention.Action.KEEP, SourceLogRetention.decide(2048, 1024, cap))
    }

    @Test
    fun `file over the cap is reset once it has been consumed`() {
        assertEquals(SourceLogRetention.Action.RESET, SourceLogRetention.decide(2048, 2048, cap))
    }

    @Test
    fun `zero cap disables the rule`() {
        assertEquals(SourceLogRetention.Action.KEEP, SourceLogRetention.decide(4096, 4096, 0L))
    }

    @Test
    fun `window log is trimmed only above its own cap`() {
        assertFalse(SourceLogRetention.exceedsWindow(1024, cap))
        assertTrue(SourceLogRetention.exceedsWindow(1025, cap))
        assertFalse(SourceLogRetention.exceedsWindow(4096, 0L))
    }
}
