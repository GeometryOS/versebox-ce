// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.shared

import io.a10vm.runtime.VmDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VmListOrderTest {
    private fun vm(id: String, name: String, created: Long, booted: Long) = VmDevice(
        id = id, name = name, romId = "android15", root = "devices/$id",
        runtimeDir = "devices/$id/vm", windowDir = "devices/$id/native-window",
        createdAt = created, bootAt = booted,
    )

    @Test fun sortsByTimeAndNameInBothDirections() {
        val rows = listOf(vm("1", "Beta", 100, 0), vm("2", "Alpha", 200, 400), vm("3", "Alpine", 200, 300))
        val projection = VmListProjection()
        assertEquals(listOf("2", "3", "1"), projection.visible(rows, VmListOrder(), "").map { it.id })
        assertEquals(listOf("2", "3", "1"), projection.visible(rows, VmListOrder(VmListOrder.Field.Booted), "").map { it.id })
        assertEquals(listOf("2", "3", "1"), projection.visible(rows, VmListOrder(VmListOrder.Field.Name, VmListOrder.Direction.Ascending), "").map { it.id })
        assertEquals(listOf("1", "3", "2"), projection.visible(rows, VmListOrder(VmListOrder.Field.Name), "").map { it.id })
    }

    @Test fun reordersRenamedRowsAndPreservesUnchangedInstancesAcrossEdits() {
        val first = vm("1", "Alpha", 100, 0)
        val second = vm("2", "Beta", 200, 0)
        val order = VmListOrder(VmListOrder.Field.Name, VmListOrder.Direction.Ascending)
        val projection = VmListProjection()
        assertEquals(listOf("1", "2"), projection.visible(listOf(first, second), order, "").map { it.id })
        val renamed = first.copy(name = "Zulu")
        val inserted = vm("3", "Gamma", 300, 0)
        val updated = projection.visible(listOf(renamed, second.copy(), inserted), order, "")
        assertEquals(listOf("2", "3", "1"), updated.map { it.id })
        assertSame(second, updated.first())
        assertEquals(listOf("3", "1"), projection.visible(listOf(renamed, inserted), order, "").map { it.id })
        assertEquals(listOf("1"), projection.visible(listOf(renamed, inserted), order, "ＺＵＬＵ").map { it.id })
    }

    @Test fun normalizesQueriesAndRestoresPreferenceValue() {
        val rows = listOf(vm("1", "Android 15 虚拟机", 1, 1), vm("2", "Android 10 虚拟机", 2, 2))
        val projection = VmListProjection()
        assertEquals(listOf("1"), projection.visible(rows, VmListOrder(), " android   15 ").map { it.id })
        assertEquals(VmListOrder(VmListOrder.Field.Name, VmListOrder.Direction.Ascending),
            VmListOrder.decode("Name/Ascending"))
    }

    // 搜索不是另一次列表装配：查询只是现有顺序上的过滤，改名与删除要立刻反映在结果里。
    @Test fun searchFiltersTheCurrentOrderAndFollowsRenamesAndDeletes() {
        val rows = listOf(
            vm("1", "工作机", 500, 900),
            vm("2", "测试机 A", 400, 800),
            vm("3", "测试机 B", 300, 0),
            vm("4", "游戏机", 200, 700),
            vm("5", "备份机", 100, 600),
        )
        val projection = VmListProjection()
        val byCreated = VmListOrder()
        assertEquals(listOf("1", "2", "3", "4", "5"), projection.visible(rows, byCreated, "").map { it.id })
        assertEquals(listOf("2", "3"), projection.visible(rows, byCreated, "测试机").map { it.id })
        assertEquals(listOf("2", "3"), projection.visible(
            rows,
            VmListOrder(VmListOrder.Field.Name, VmListOrder.Direction.Ascending),
            "测试机",
        ).map { it.id })
        assertEquals(listOf("3", "2"), projection.visible(
            rows,
            VmListOrder(VmListOrder.Field.Name, VmListOrder.Direction.Descending),
            "测试机",
        ).map { it.id })

        val renamed = rows.map { if (it.id == "1") it.copy(name = "测试机 C") else it }
        assertEquals(listOf("1", "2", "3"), projection.visible(renamed, byCreated, "测试机").map { it.id })

        val withoutB = renamed.filterNot { it.id == "3" }
        assertEquals(listOf("1", "2"), projection.visible(withoutB, byCreated, "测试机").map { it.id })
        assertTrue(projection.visible(withoutB, byCreated, "   ").size == withoutB.size)
    }

    // 旧查询的结果不许冒充新查询的结果，页面靠这份判定决定显示结果还是加载态。
    @Test fun projectionRowsCarryTheirOwnQueryAndOrder() {
        val rows = listOf(vm("1", "Alpha", 100, 0), vm("2", "Beta", 200, 0))
        val order = VmListOrder()
        val snapshot = VmListRows("al", order, rows)
        assertTrue(snapshot.isCurrent("al", order))
        assertFalse(snapshot.isCurrent("alp", order))
        assertFalse(snapshot.isCurrent("al", order.copy(direction = VmListOrder.Direction.Ascending)))
    }
}
