// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.privacy

import android.content.Context
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import io.a10vm.guestruntime.HostSensorBridge
import io.a10vm.runtime.VmDevice
import io.a10vm.runtime.VmRegistry
import io.a10vm.runtime.VmService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.kanadex.geometryos.privacy.PrivacyField.*
import me.kanadex.geometryos.shared.vmsettings.GuestSettingCategories
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/*
 * 两套设置页共享字段顺序、默认值和校验。编辑时只提交变化的字段，
 * 以注册表当前值合并，避免后台页面覆盖另一个窗口刚提交的开关。
 */
internal enum class PanelSection(val title: String, val capability: Capability? = null) {
    OVERVIEW(GuestSettingCategories.PRIVACY.title), NETWORK("网络", Capability.WIFI),
    SENSORS("传感器", Capability.STEPS), LOCATION("地理位置", Capability.POSITION), HARDWARE("硬件信息")
}

internal val Capability.label get() = when (this) {
    Capability.CAMERA -> "相机"
    Capability.MICROPHONE -> "麦克风"
    Capability.WIFI -> "Wi-Fi 列表"
    Capability.POSITION -> "地理位置"
    Capability.STEPS -> "身体活动"
    Capability.CLIPBOARD_READ -> "读取剪贴板"
    Capability.CLIPBOARD_WRITE -> "写入剪贴板"
}

internal val Capability.purpose get() = when (this) {
    Capability.CAMERA -> "允许虚拟机使用实体机相机拍照和录像。"
    Capability.MICROPHONE -> "允许虚拟机使用实体机麦克风录音。"
    Capability.WIFI -> "读取附近的 Wi-Fi 网络需要实体机的精确位置权限。"
    Capability.POSITION -> "将实体机的实时位置提供给这台虚拟机。"
    Capability.STEPS -> "允许虚拟机读取步数和步行事件。"
    Capability.CLIPBOARD_READ -> "将实体机复制的文本同步到当前虚拟机。"
    Capability.CLIPBOARD_WRITE -> "将当前虚拟机复制的文本同步到实体机。"
}

internal fun HostGrant.guide(key: Capability) = when (route) {
    GrantRoute.LOCATION_SETTINGS -> "请在实体机的定位设置中开启位置信息。"
    GrantRoute.APP_SETTINGS -> if (key.clipboardOp != null) "请在应用信息的权限管理中检查剪贴板读写权限。"
        else "请在应用信息的“权限”中允许" + (if (key.location) "精确位置" else key.label) + "。"
    else -> key.purpose
}

internal data class PrivacyRow(
    val title: String, val description: String, val field: PrivacyField? = null,
    val target: PanelSection? = null, val checked: Boolean? = null, val sensor: Int? = null,
    val capability: Capability? = null, val enabled: Boolean = true, val choices: List<String> = emptyList(),
    val visible: Boolean = true,
)

/** 保存本次开机两端实际枚举的类型。传感器读数不落盘，未知结果不推断为不支持。 */
internal data class SensorInventory(val linked: Boolean, val offered: Set<Int>, val guest: Set<Int>) {
    companion object {
        private val updates = MutableStateFlow(0L)
        val revision = updates.asStateFlow()

        private fun file(root: File) = File(root, "guest-sensors.json")
        private fun key(device: VmDevice) = JSONArray(listOf(
            device.id, device.romId, device.romPayload, device.romSource,
        )).toString()

        @Synchronized fun clear(root: File) {
            file(root).delete()
            updates.value++
        }

        @Synchronized fun record(root: File, device: VmDevice, inventory: SensorInventory) {
            val target = file(root)
            val data = JSONObject().put("binding", key(device)).put("linked", inventory.linked)
                .put("offered", JSONArray(inventory.offered.sorted()))
                .put("guest", JSONArray(inventory.guest.sorted())).toString().toByteArray()
            try {
                val temp = Files.createTempFile(root.toPath(), "guest-sensors", ".tmp")
                try {
                    Files.write(temp, data)
                    Files.move(temp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temp)
                }
                updates.value++
            } catch (failure: java.io.IOException) {
                android.util.Log.w("VmSensors", "Cannot save sensor inventory", failure)
            }
        }

        @Synchronized fun read(root: File, device: VmDevice): SensorInventory? = try {
            val data = JSONObject(file(root).readText())
            fun types(name: String): Set<Int> {
                val values = data.getJSONArray(name)
                return (0 until values.length()).mapTo(mutableSetOf()) { values.getInt(it) }
            }
            if (data.getString("binding") != key(device)) null
            else SensorInventory(data.getBoolean("linked"), types("offered"), types("guest"))
        } catch (_: java.io.IOException) {
            null
        } catch (_: org.json.JSONException) {
            null
        }
    }
}

internal data class PrivacyPanel(
    val name: String, val profile: InstancePrivacy, val gaps: Map<Capability, HostGrant>,
    val available: Set<Int>, val inventory: SensorInventory?, val id: String,
    val network: Map<PrivacyField, String> = emptyMap(),
) {
    fun warning(row: PrivacyRow) = row.capability in gaps && row.checked != false

    fun groups(section: PanelSection): Map<String, List<PrivacyRow>> {
        val identity = profile.identity(name, id)
        fun link(page: PanelSection, summary: String) =
            PrivacyRow(page.title, summary, target = page, capability = page.capability)
        fun field(title: String, key: PrivacyField, fallback: String = "暂不可用", enabled: Boolean = true) =
            PrivacyRow(title, network[key] ?: profile[key].ifEmpty { fallback }, key, enabled = enabled)
        fun toggle(title: String, key: PrivacyField, capability: Capability? = null, enabled: Boolean = true,
                   summary: String = if (profile.enabled(key)) "已开启" else "已关闭") =
            PrivacyRow(title, summary, key, checked = profile.enabled(key), capability = capability, enabled = enabled)
        return when (section) {
            PanelSection.OVERVIEW -> linkedMapOf(
                section.title to listOf(
                    link(PanelSection.NETWORK, "Wi-Fi 和网络接口"),
                    toggle("相机", CAMERA, Capability.CAMERA),
                    toggle("麦克风", MICROPHONE, Capability.MICROPHONE),
                    link(PanelSection.SENSORS, "管理可用的传感器"),
                    link(PanelSection.LOCATION, positionModes[profile.position.ordinal]),
                    link(PanelSection.HARDWARE, identity.getValue("ro.product.model")),
                ),
                "共享" to listOf(toggle("共享剪贴板", CLIPBOARD,
                    gaps.keys.firstOrNull { it.clipboardOp != null } ?: Capability.CLIPBOARD_READ,
                    summary = "在当前虚拟机与实体机之间同步文本")),
            )
            PanelSection.NETWORK -> linkedMapOf(
                "Wi-Fi 网络信息" to listOf(
                    toggle("共享真机 Wi-Fi 列表", SHARE_WIFI, Capability.WIFI),
                    toggle("跟随实体机", FOLLOW_WIFI, enabled = profile.shareWifi,
                        summary = "使用当前连接的网络名称和 BSSID").copy(visible = profile.shareWifi),
                    field("Wi-Fi SSID", SSID, "VerseBox", !profile.followWifi),
                    field("Wi-Fi BSSID", BSSID, enabled = !profile.followWifi),
                ),
                "网络接口" to listOf(
                    field("网卡 MAC 地址", MAC), field("网卡 IPv4 地址", IPV4),
                    field("默认网关 (IPv4)", GATEWAY), field("IPv6 路由前缀 (/64)", PREFIX),
                    field("首选 DNS (IPv4)", DNS4), field("备用 DNS (IPv6)", DNS6),
                ),
            )
            PanelSection.LOCATION -> mapOf("" to listOf(
                PrivacyRow("定位类型", positionModes[profile.position.ordinal], POSITION, choices = positionModes),
                field("自定义位置", COORDINATES, "未设置", profile.position == PositionMode.FIXED),
            ))
            PanelSection.SENSORS -> mapOf("" to InstancePrivacy.sensorTypes.mapIndexed { index, type ->
                val on = profile.allowsSensor(type)
                val summary = when {
                    type !in available -> "实体机不支持"
                    !on -> "已关闭"
                    inventory == null -> "待启动检测"
                    !inventory.linked -> "当前系统尚未接入"
                    type in InstancePrivacy.stepSensors && Capability.STEPS in gaps -> "已开启"
                    type !in inventory.offered -> "重启虚拟机后生效"
                    type !in inventory.guest -> "当前系统未提供此传感器"
                    else -> "已开启"
                }
                PrivacyRow(sensorNames[index], summary, checked = on, sensor = type, enabled = type in available,
                    capability = Capability.STEPS.takeIf { type in InstancePrivacy.stepSensors })
            })
            PanelSection.HARDWARE -> linkedMapOf(
                "设备信息" to listOf(field("型号", MODEL, name), field("品牌", BRAND, "versebox"),
                    field("产品名", PRODUCT, "系统默认"), field("设备名", DEVICE, "系统默认"),
                    field("制造商", MANUFACTURER, "系统默认")),
                "设备 ID" to listOf(field("序列号", SERIAL, identity.getValue("ro.serialno")),
                    PrivacyRow("Android ID", "点击重置 Android ID", RESET_ID)),
                "处理器信息" to listOf(PrivacyRow("GPU 信息", profile[GPU].ifEmpty { gpuModels.first() },
                    GPU, choices = gpuModels)),
            )
        }
    }

    companion object {
        val positionModes = listOf("关闭", "真机实时位置", "自定义位置")
        val gpuModels = listOf("使用真机参数") + InstancePrivacy.gpuModels
        val sensorNames = listOf("陀螺仪", "加速度传感器", "方向传感器", "温度传感器", "压力传感器",
            "重力传感器", "光线传感器", "距离传感器", "湿度传感器", "磁场传感器", "计步器", "步测器")
    }
}

internal class PrivacyViewModel(
    context: Context, val id: String, private val dispatcher: PermissionDispatcher, private val scope: CoroutineScope,
    private val page: PanelSection,
) {
    private val app = context.applicationContext
    private val lock = Mutex()
    private val content = MutableStateFlow<PrivacyPanel?>(null)
    val panel = content.asStateFlow()
    val prompt = MutableStateFlow<Capability?>(null)
    val error = MutableStateFlow<String?>(null)

    private suspend fun serialized(action: suspend () -> Unit) {
        try {
            lock.withLock { action() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error.value = failure.message ?: "无法更新权限设置"
        }
    }

    private suspend fun read() = withContext(Dispatchers.IO) {
        val registry = VmRegistry.get(app)
        val device = checkNotNull(registry.find(id)) { "虚拟机已不存在" }
        val sensors = if (page == PanelSection.SENSORS)
            HostSensorBridge.availableSensors(app.getSystemService(SensorManager::class.java)) else emptyList()
        content.value = PrivacyPanel(device.name, device.privacy, dispatcher.review(id),
            sensors.map { it.type }.toSet(),
            if (page == PanelSection.SENSORS) SensorInventory.read(registry.rootOf(device), device) else null, id,
            if (page == PanelSection.NETWORK) NetworkProjection.preview(app, device.privacy, registry.rootOf(device).path)
            else emptyMap())
        if (prompt.value !in content.value?.gaps.orEmpty()) prompt.value = null
    }

    fun observe() = scope.launch {
        val host = callbackFlow {
            val observer = PermissionDispatcher.observeHost(app) { trySend(Unit) }
            trySend(Unit)
            awaitClose { observer.close() }
        }.flowOn(Dispatchers.IO)
        val registry = VmRegistry.get(app)
        val sensors = if (page == PanelSection.SENSORS) SensorInventory.revision else flowOf(0L)
        combine(registry.revision, PermissionDispatcher.changes, host, sensors) { _, _, _, _ -> Unit }
            .conflate().collect { serialized { read() } }
    }

    fun resume() {
        if (content.value != null) scope.launch { serialized { read() } }
        VmService.refreshPrivacy(id)
    }

    fun observeNetwork() = if (page != PanelSection.NETWORK) null else scope.launch {
        callbackFlow {
            val manager = app.getSystemService(ConnectivityManager::class.java)
            if (manager == null) {
                close()
                return@callbackFlow
            }
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) { trySend(Unit) }
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) { trySend(Unit) }
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { trySend(Unit) }
            }
            try {
                manager.registerDefaultNetworkCallback(callback)
            } catch (unavailable: RuntimeException) {
                android.util.Log.w("VmNetwork", "Cannot observe network", unavailable)
                close()
                return@callbackFlow
            }
            awaitClose { manager.unregisterNetworkCallback(callback) }
        }.flowOn(Dispatchers.IO).conflate().collect {
            serialized {
                val current = content.value ?: return@serialized
                val values = withContext(Dispatchers.IO) {
                    val registry = VmRegistry.get(app)
                    val device = registry.find(id) ?: return@withContext emptyMap()
                    NetworkProjection.preview(app, current.profile, registry.rootOf(device).path)
                }
                content.value = current.copy(network = values)
            }
        }
    }

    fun authorize(capability: Capability) {
        prompt.value = null
        scope.launch {
            try {
                dispatcher.request(id, setOf(capability))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error.value = failure.message ?: "无法申请权限"
            } finally {
                serialized { read() }
            }
        }
    }

    fun toggle(row: PrivacyRow, enable: Boolean) = save(row.capability.takeIf { enable }) {
        if (row.sensor != null) it.sensor(row.sensor, enable) else it.toggle(checkNotNull(row.field), enable)
    }

    fun edit(field: PrivacyField, value: String) = save(
        Capability.POSITION.takeIf { field == POSITION && value == PositionMode.HOST.name },
    ) { applyValue(it, field, value) }

    fun resetId() = edit(RESET_ID, UUID.randomUUID().toString())

    fun applyValue(profile: InstancePrivacy, field: PrivacyField, value: String): InstancePrivacy {
        val next = profile.change(field, value)
        return if (field == COORDINATES && value.isNotBlank()) next.change(POSITION, PositionMode.FIXED.name) else next
    }

    private fun save(capability: Capability?, transform: (InstancePrivacy) -> InstancePrivacy) {
        scope.launch {
            serialized {
                withContext(Dispatchers.IO) {
                    VmRegistry.get(app).changePrivacy(id, transform)
                    VmService.refreshPrivacy(id)
                }
                read()
                if (capability != null) prompt.value = content.value?.gaps?.keys?.firstOrNull {
                    capability == it || (capability.clipboardOp != null && it.clipboardOp != null)
                }
            }
        }
    }
}
