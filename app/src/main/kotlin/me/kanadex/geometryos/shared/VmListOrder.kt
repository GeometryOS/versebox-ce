// SPDX-License-Identifier: GPL-3.0-only
package me.kanadex.geometryos.shared

import io.a10vm.runtime.VmDevice
import java.text.Normalizer
import java.util.Locale

// Projects registry rows into a stable order without replacing their identities.
data class VmListOrder(val field: Field = Field.Created, val direction: Direction = Direction.Descending) {
    enum class Field(val label: String) { Created("创建日期"), Booted("启动日期"), Name("名称") }
    enum class Direction(val label: String) { Ascending("升序"), Descending("降序") }

    fun encode() = field.name + "/" + direction.name

    companion object {
        fun decode(value: String?): VmListOrder {
            val fields = value.orEmpty().split('/')
            return VmListOrder(
                Field.entries.firstOrNull { it.name == fields.getOrNull(0) } ?: Field.Created,
                Direction.entries.firstOrNull { it.name == fields.getOrNull(1) } ?: Direction.Descending,
            )
        }
    }
}

// 一次投影的结果连同它对应的查询与排序，调用方据此判断这份结果是否还对应当前输入。
data class VmListRows(val query: String, val order: VmListOrder, val rows: List<VmDevice>) {
    fun isCurrent(query: String, order: VmListOrder) = this.query == query && this.order == order
}

internal class VmListProjection {
    private data class Entry(val device: VmDevice, val name: String)

    private var source: List<VmDevice>? = null
    private var order: VmListOrder? = null
    private var sorted = mutableListOf<Entry>()
    private var previousQuery: String? = null
    private var visible = emptyList<VmDevice>()

    fun visible(devices: List<VmDevice>, order: VmListOrder, query: String): List<VmDevice> {
        val orderChanged = this.order != order
        val sourceChanged = source !== devices
        if (orderChanged || sourceChanged) {
            val comparator = comparator(order)
            val previous = sorted.associateBy { it.device.id }
            if (orderChanged) {
                sorted = devices.map { entry(it, previous[it.id]) }.sortedWith(comparator).toMutableList()
            } else {
                val incoming = devices.associateBy { it.id }
                sorted.removeAll { incoming[it.device.id] != it.device }
                devices.forEach { device ->
                    val old = previous[device.id]
                    if (old?.device != device) {
                        val changed = entry(device, old)
                        val index = sorted.binarySearch(changed, comparator)
                        sorted.add(if (index < 0) -index - 1 else index, changed)
                    }
                }
            }
            source = devices
            this.order = order
        }
        val normalized = key(query)
        if (orderChanged || sourceChanged || normalized != previousQuery) {
            val terms = normalized.split(whitespace).filter(String::isNotEmpty)
            visible = sorted.asSequence().filter { row -> terms.all { it in row.name } }.map { it.device }.toList()
            previousQuery = normalized
        }
        return visible
    }

    private fun entry(device: VmDevice, previous: Entry?): Entry = when {
        previous?.device == device -> previous
        previous?.device?.name == device.name -> Entry(device, previous.name)
        else -> Entry(device, key(device.name))
    }

    private fun comparator(order: VmListOrder): Comparator<Entry> {
        val byField = when (order.field) {
            VmListOrder.Field.Created -> compareBy<Entry> { it.device.createdAt }
            VmListOrder.Field.Booted -> compareBy { it.device.bootAt }
            VmListOrder.Field.Name -> compareBy { it.name }
        }
        val directed = if (order.direction == VmListOrder.Direction.Descending) byField.reversed() else byField
        return compareBy<Entry> {
            when (order.field) {
                VmListOrder.Field.Created -> it.device.createdAt <= 0L
                VmListOrder.Field.Booted -> it.device.bootAt <= 0L
                VmListOrder.Field.Name -> false
            }
        }.then(directed).thenBy { it.device.id }
    }

    private fun key(text: String) = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    private companion object {
        val whitespace = Regex("[\\s\\p{Z}]+")
    }
}
