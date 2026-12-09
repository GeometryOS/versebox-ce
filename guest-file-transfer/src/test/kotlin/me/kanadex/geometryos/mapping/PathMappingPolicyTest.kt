// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.mapping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PathMappingPolicyTest {
    private fun rule(
        id: String = "r1",
        name: String = "规则1",
        host: String = "/storage/emulated/0/DCIM",
        directory: String = "/storage/emulated/0",
        link: String = "DCIM",
    ) = PathMappingRule(id, name, host, directory, link)

    @Test fun defaultNameFillsTheSmallestGap() {
        val existing = listOf(rule(id = "a", name = "规则1"), rule(id = "b", name = "规则3"))
        assertEquals("规则2", PathMappingPolicy.defaultName(existing))
        assertEquals("规则1", PathMappingPolicy.defaultName(emptyList()))
    }

    @Test fun linkNameComesFromHostDirectory() {
        assertEquals("DCIM", PathMappingPolicy.linkNameFor("/storage/emulated/0/DCIM/"))
        assertEquals(null, PathMappingPolicy.linkNameFor("/"))
    }

    @Test fun limitIsTenPerInstance() {
        val existing = (1..PathMappingPolicy.LIMIT).map { rule(id = "r" + it, name = "规则" + it, link = "link" + it) }
        val check = PathMappingPolicy.validate(rule(id = "new", name = "规则X"), existing, emptySet(), isNew = true)
        assertEquals(MappingRejection.LimitReached, (check as MappingCheck.Rejected).reason)
    }

    @Test fun rejectsNameAlreadyTakenInGuestDirectory() {
        val check = PathMappingPolicy.validate(rule(), emptyList(), setOf("DCIM"), isNew = true)
        assertEquals(MappingRejection.LinkNameConflict, (check as MappingCheck.Rejected).reason)
    }

    @Test fun rejectsSecondRuleWithSameLink() {
        val existing = listOf(rule(id = "a", link = "DCIM"))
        val check = PathMappingPolicy.validate(rule(id = "b", name = "规则2"), existing, emptySet(), isNew = true)
        assertEquals(MappingRejection.LinkNameConflict, (check as MappingCheck.Rejected).reason)
    }

    @Test fun editingKeepsItsOwnSlot() {
        val existing = listOf(rule(id = "a"))
        val check = PathMappingPolicy.validate(rule(id = "a", name = "规则1"), existing, emptySet(), isNew = false)
        assertTrue(check is MappingCheck.Ok)
    }

    @Test fun rejectsTraversalAndRelativePaths() {
        assertEquals(MappingRejection.InvalidHostPath, (PathMappingPolicy.validate(rule(host = "DCIM"), emptyList(), emptySet(), true) as MappingCheck.Rejected).reason)
        assertEquals(MappingRejection.InvalidGuestDirectory, (PathMappingPolicy.validate(rule(directory = "storage"), emptyList(), emptySet(), true) as MappingCheck.Rejected).reason)
        assertEquals(MappingRejection.InvalidLinkName, (PathMappingPolicy.validate(rule(link = "a/b"), emptyList(), emptySet(), true) as MappingCheck.Rejected).reason)
    }

    @Test fun changeBlockKeepsBothSidesAndArrow() {
        val block = PathMappingPolicy.changeBlock("/storage/emulated/0/DCIM", "/storage/emulated/0/Gallery")
        val lines = block.lines()
        assertTrue(block.contains("⇓⇑"))
        assertTrue(block.contains("/storage/emulated/0/DCIM"))
        assertTrue(block.contains("/storage/emulated/0/Gallery"))
        assertEquals(lines.first().length, lines.last().length)
        assertTrue(lines.all { it.length == lines.first().length })
    }

    @Test fun hostPathProblemOnlyAcceptsSharedStorage() {
        assertEquals("请选择完整的宿主目录", PathMappingPolicy.hostPathProblem("DCIM"))
        assertEquals("该目录不在共享存储内，虚拟机无法直接访问", PathMappingPolicy.hostPathProblem("/data/local/tmp/x"))
        assertEquals(null, PathMappingPolicy.hostPathProblem("/storage/emulated/0/DCIM"))
    }
}
