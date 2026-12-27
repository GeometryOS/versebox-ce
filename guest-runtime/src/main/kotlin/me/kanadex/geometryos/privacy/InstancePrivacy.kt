// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.privacy

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.location.LocationManager
import android.os.Build
import android.os.Process
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.net.Inet6Address
import java.net.InetAddress
import java.security.SecureRandom
import java.util.UUID

/*
 * 每份配置只描述一台实例的意图。宿主能力在请求时和使用设备前重新采样，
 * 同一份位置授权可以满足两个用途，但两者的开关和忽略记录相互独立。
 */
enum class Capability(val permission: String? = null, val clipboardOp: String? = null) {
    CAMERA(Manifest.permission.CAMERA),
    MICROPHONE(Manifest.permission.RECORD_AUDIO),
    POSITION(Manifest.permission.ACCESS_FINE_LOCATION),
    WIFI(Manifest.permission.ACCESS_FINE_LOCATION),
    STEPS(Manifest.permission.ACTIVITY_RECOGNITION),
    CLIPBOARD_READ(clipboardOp = "android:read_clipboard"),
    CLIPBOARD_WRITE(clipboardOp = "android:write_clipboard");

    val location get() = permission == Manifest.permission.ACCESS_FINE_LOCATION
    val operation get() = clipboardOp ?: permission?.let(AppOpsManager::permissionToOp)
    val request get() = if (location) listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        else listOfNotNull(permission)
}

enum class GrantRoute { GRANTED, REQUEST, APP_SETTINGS, LOCATION_SETTINGS }

data class HostGrant(val route: GrantRoute, val reason: String = "", val sdk: Int = Build.VERSION.SDK_INT) {
    val allowed get() = route == GrantRoute.GRANTED
    val fingerprint get() = "$sdk/$route/$reason"

    companion object {
        fun read(context: Context, capability: Capability, fixed: Boolean = false): HostGrant {
            val permission = capability.permission
            if (capability == Capability.STEPS && Build.VERSION.SDK_INT < 29) return HostGrant(GrantRoute.GRANTED)
            if (permission != null && context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                val coarse = capability.location &&
                    context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                val reason = if (coarse) "Approximate location only" else "Permission denied"
                return HostGrant(if (fixed) GrantRoute.APP_SETTINGS else GrantRoute.REQUEST, "$reason: $permission")
            }
            val op = capability.operation
            val manager = context.getSystemService(AppOpsManager::class.java)
            if (capability.clipboardOp != null && manager == null)
                return HostGrant(GrantRoute.APP_SETTINGS, "AppOps service unavailable: $op")
            if (op != null && manager != null) {
                @Suppress("DEPRECATION")
                val mode = try {
                    when {
                        Build.VERSION.SDK_INT < 29 -> manager.checkOpNoThrow(op, Process.myUid(), context.packageName)
                        capability.clipboardOp != null -> manager.unsafeCheckOpRawNoThrow(op, Process.myUid(), context.packageName)
                        else -> manager.unsafeCheckOpNoThrow(op, Process.myUid(), context.packageName)
                    }
                } catch (failure: SecurityException) {
                    return HostGrant(GrantRoute.APP_SETTINGS, "AppOps check denied: $op")
                } catch (failure: IllegalArgumentException) {
                    return HostGrant(GrantRoute.APP_SETTINGS, "Unsupported AppOp: $op")
                }
                if (mode == AppOpsManager.MODE_ERRORED || mode == AppOpsManager.MODE_IGNORED)
                    return HostGrant(GrantRoute.APP_SETTINGS, "AppOps denied: $op (mode=$mode)")
            }
            if (capability.location && context.getSystemService(LocationManager::class.java)?.isLocationEnabled != true)
                return HostGrant(GrantRoute.LOCATION_SETTINGS, "Location services disabled")
            return HostGrant(GrantRoute.GRANTED)
        }
    }
}

enum class PrivacyField {
    CAMERA, MICROPHONE, CLIPBOARD, SHARE_WIFI, FOLLOW_WIFI, SSID, BSSID, MAC, IPV4, GATEWAY,
    PREFIX, DNS4, DNS6, POSITION, COORDINATES, MODEL, BRAND, PRODUCT, DEVICE, MANUFACTURER, SERIAL, GPU, RESET_ID;

    val canGenerate get() = this == SERIAL || this == MAC || this == BSSID || this == SSID

    fun generate(): String = when (this) {
        SERIAL -> generateSequence { token(12) }.first { it.any(Char::isDigit) && it.any(Char::isLetter) }
        SSID -> "VerseBox-" + token(6)
        MAC, BSSID -> {
            val bytes = ByteArray(6).also(random::nextBytes)
            bytes[0] = (bytes[0].toInt() and 0xfc or 0x02).toByte()
            bytes.joinToString(":") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        }
        else -> error("No generator for $name")
    }

    companion object {
        private val random by lazy { SecureRandom() }
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        private fun token(length: Int) = buildString(length) {
            repeat(length) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        }
    }
}

enum class PositionMode { OFF, HOST, FIXED }

@ConsistentCopyVisibility
@Suppress("DEPRECATION")
data class InstancePrivacy private constructor(
    private val values: Map<PrivacyField, String>,
    val blockedSensors: Set<Int>,
) {
    constructor() : this(emptyMap(), stepSensors)

    operator fun get(key: PrivacyField): String = values[key].orEmpty()
    fun enabled(key: PrivacyField) = get(key) == "1"
    val position get() = get(PrivacyField.POSITION).ifEmpty { PositionMode.OFF.name }.let(PositionMode::valueOf)
    val camera get() = enabled(PrivacyField.CAMERA)
    val microphone get() = enabled(PrivacyField.MICROPHONE)
    val clipboard get() = enabled(PrivacyField.CLIPBOARD)
    val shareWifi get() = enabled(PrivacyField.SHARE_WIFI)
    val followWifi get() = shareWifi && enabled(PrivacyField.FOLLOW_WIFI)

    fun needs(capability: Capability) = when (capability) {
        Capability.CAMERA -> camera
        Capability.MICROPHONE -> microphone
        Capability.WIFI -> shareWifi
        Capability.POSITION -> position == PositionMode.HOST
        Capability.STEPS -> stepSensors.any { it !in blockedSensors }
        Capability.CLIPBOARD_READ, Capability.CLIPBOARD_WRITE -> clipboard
    }

    fun permits(context: Context, capability: Capability) = needs(capability) && HostGrant.read(context, capability).allowed

    fun sensor(type: Int, enable: Boolean): InstancePrivacy {
        require(type in sensorTypes)
        return copy(blockedSensors = if (enable) blockedSensors - type else blockedSensors + type)
    }

    fun allowsSensor(type: Int): Boolean = type !in blockedSensors && when (type) {
        Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> Sensor.TYPE_GYROSCOPE !in blockedSensors
        Sensor.TYPE_ACCELEROMETER_UNCALIBRATED, Sensor.TYPE_LINEAR_ACCELERATION ->
            Sensor.TYPE_ACCELEROMETER !in blockedSensors
        Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> Sensor.TYPE_MAGNETIC_FIELD !in blockedSensors
        Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR,
        27 /* SENSOR_TYPE_DEVICE_ORIENTATION */ -> Sensor.TYPE_ORIENTATION !in blockedSensors
        else -> true
    }

    fun toggle(field: PrivacyField, enable: Boolean) = change(field, if (enable) "1" else "")

    fun change(field: PrivacyField, raw: String): InstancePrivacy {
        val value = raw.trim()
        require(raw.none { it.isISOControl() } && value.toByteArray().size <= 91) { "内容过长或包含控制字符" }
        if (value.isNotEmpty()) when (field) {
            PrivacyField.CAMERA, PrivacyField.MICROPHONE, PrivacyField.CLIPBOARD, PrivacyField.SHARE_WIFI,
            PrivacyField.FOLLOW_WIFI -> require(value == "1")
            PrivacyField.SSID -> require(value.toByteArray().size <= 32) { "网络名称不能超过 32 字节" }
            PrivacyField.MAC, PrivacyField.BSSID -> require(mac.matches(value) &&
                value.take(2).toInt(16) and 1 == 0 && value != "00:00:00:00:00:00") { "请填写有效的单播 MAC 地址" }
            PrivacyField.IPV4, PrivacyField.GATEWAY, PrivacyField.DNS4 ->
                require(ipv4(value)) { "请填写有效的 IPv4 地址" }
            PrivacyField.PREFIX, PrivacyField.DNS6 -> {
                val address = ipv6(value.removeSuffix(if (field == PrivacyField.PREFIX) "/64" else ""))
                require(address != null) { "请填写有效的 IPv6 地址" }
                if (field == PrivacyField.PREFIX)
                    require(address.address.drop(8).all { it.toInt() == 0 }) { "请填写 /64 网络前缀" }
            }
            PrivacyField.POSITION -> require(value in PositionMode.entries.map { it.name })
            PrivacyField.COORDINATES -> {
                val pair = value.split(',').map { it.trim().toDoubleOrNull() }
                require(pair.size == 2 && pair[0]?.let { it in -90.0..90.0 } == true &&
                    pair[1]?.let { it in -180.0..180.0 } == true) { "请输入纬度和经度，用英文逗号分隔" }
            }
            PrivacyField.SERIAL -> require(value.matches(Regex("[A-Za-z0-9._-]{1,32}"))) { "可使用字母、数字、点、横线和下划线，最多 32 位" }
            PrivacyField.RESET_ID -> require(UUID.fromString(value).toString() == value)
            PrivacyField.GPU -> require(value in gpuModels) { "不支持的 GPU 型号" }
            else -> require('=' !in value) { "不能包含等号" }
        }
        val next = values.toMutableMap()
        if (value.isEmpty()) next.remove(field) else next[field] = value
        if (field == PrivacyField.SHARE_WIFI && value.isEmpty()) next.remove(PrivacyField.FOLLOW_WIFI)
        if (field == PrivacyField.FOLLOW_WIFI && value.isNotEmpty()) require(shareWifi) { "请先开启共享真机 Wi-Fi 列表" }
        if (field == PrivacyField.POSITION && value == PositionMode.FIXED.name)
            require(get(PrivacyField.COORDINATES).isNotEmpty()) { "请先设置坐标" }
        if (field == PrivacyField.COORDINATES && value.isEmpty() && position == PositionMode.FIXED)
            next.remove(PrivacyField.POSITION)
        if (next[PrivacyField.IPV4] != null && next[PrivacyField.GATEWAY] != null)
            require(next[PrivacyField.IPV4] != next[PrivacyField.GATEWAY]) { "网关不能与网卡地址相同" }
        return copy(values = next)
    }

    fun identity(name: String, id: String): Map<String, String> = buildMap {
        put("ro.product.brand", this@InstancePrivacy[PrivacyField.BRAND].ifEmpty { "versebox" })
        put("ro.product.model", this@InstancePrivacy[PrivacyField.MODEL].ifEmpty {
            val safe = name.filterNot { it.isISOControl() }.trim()
            safe.codePoints().toArray().fold("") { text, code ->
                (text + String(Character.toChars(code))).takeIf { it.toByteArray().size <= 91 } ?: text
            }.ifBlank { "VerseBox" }
        })
        put("ro.serialno", this@InstancePrivacy[PrivacyField.SERIAL].ifEmpty { stableId(id).take(16) })
        for ((field, property) in propertyNames) this@InstancePrivacy[field].takeIf(String::isNotEmpty)?.let { put(property, it) }
    }

    fun encode(): String = JSONObject().apply {
        values.forEach { (key, value) -> put(key.name, value) }
        put("blocked", org.json.JSONArray(blockedSensors.sorted()))
    }.toString()

    fun prepareRenderer(window: File) {
        replaceFile(window, "gpu.sock.renderer", get(PrivacyField.GPU))
    }

    // SettingsProvider 为每个签名派生 SSAID，必须在它启动前一并轮换密钥和缓存
    fun prepareAndroidId(runtime: File) {
        val token = get(PrivacyField.RESET_ID)
        if (token.isEmpty()) return
        val marker = File(runtime, "last-ssaid-reset")
        check(!Files.isSymbolicLink(marker.toPath()))
        if (marker.isFile && marker.readText() == token) return
        val base = runtime.canonicalFile
        val user = File(base, "rootfs/data/system/users/0")
        check(user.canonicalFile == user) { "用户设置目录不能是路径映射" }
        val archive = File(base, "previous-ssaid")
        check(archive.canonicalFile == archive && (archive.isDirectory || archive.mkdir()))
        val paths = listOf("", ".bak", ".new", ".fallback", ".reservecopy").map {
            File(user, "settings_ssaid.xml$it").toPath()
        }.filter { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }
        check(paths.all { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) })
        for (path in paths) {
            Files.move(path, archive.toPath().resolve(path.fileName), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE)
        }
        replaceFile(base, marker.name, token)
    }

    private fun replaceFile(parent: File, name: String, value: String) {
        val target = parent.toPath().resolve(name)
        val temp = Files.createTempFile(parent.toPath(), name, ".tmp")
        try {
            Files.write(temp, value.toByteArray())
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    companion object {
        val gpuModels = listOf(
            "Mali-G52", "Mali-G57", "Mali-G68", "Mali-G610", "Mali-G615", "Mali-G72", "Mali-G76",
            "Mali-G77", "Mali-G77 MC9", "Mali-G78", "Mali-G710", "Mali-G715", "Mali-T830",
            "Adreno (TM) 610", "Adreno (TM) 613", "Adreno (TM) 616", "Adreno (TM) 618",
            "Adreno (TM) 619", "Adreno (TM) 640", "Adreno (TM) 642", "Adreno (TM) 650",
            "Adreno (TM) 660", "Adreno (TM) 730", "Adreno (TM) 740", "Adreno (TM) 750",
            "PowerVR G6200", "PowerVR GE8320", "PowerVR GE8322", "PowerVR GM9446",
            "PowerVR SGX543MP2", "PowerVR SGX543MP3", "PowerVR SGX544", "PowerVR Rogue GE8320",
            "Tegra 2 AP20", "Tegra 3", "Tegra 4 T40",
        )
        val stepSensors = setOf(Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_STEP_DETECTOR)
        val sensorTypes = listOf(Sensor.TYPE_GYROSCOPE, Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_ORIENTATION,
            Sensor.TYPE_AMBIENT_TEMPERATURE, Sensor.TYPE_PRESSURE, Sensor.TYPE_GRAVITY, Sensor.TYPE_LIGHT,
            Sensor.TYPE_PROXIMITY, Sensor.TYPE_RELATIVE_HUMIDITY, Sensor.TYPE_MAGNETIC_FIELD) + stepSensors
        private val propertyNames = mapOf(PrivacyField.PRODUCT to "ro.product.name", PrivacyField.DEVICE to "ro.product.device",
            PrivacyField.MANUFACTURER to "ro.product.manufacturer")
        private val mac = Regex("(?i)([a-f0-9]{2}:){5}[a-f0-9]{2}")
        fun stableId(id: String): String = UUID.nameUUIDFromBytes("versebox/$id".toByteArray()).toString().replace("-", "")
        private fun ipv4(value: String): Boolean {
            val bytes = value.split('.')
            return bytes.size == 4 && bytes.all { part ->
                part.toIntOrNull()?.let { it in 0..255 && it.toString() == part } == true
            } && bytes[0].toInt() in 1..223
        }

        fun ipv6(value: String): Inet6Address? {
            if (':' !in value || !value.matches(Regex("[0-9a-fA-F:]+"))) return null
            return try { InetAddress.getByName(value) as? Inet6Address } catch (_: java.net.UnknownHostException) { null }
        }

        // 新建与旧库空记录共用默认意图，尚未绑定实例的桥和 Recovery 仍从关闭状态开始
        fun defaults() = InstancePrivacy(
            mapOf(
                PrivacyField.CAMERA to "1",
                PrivacyField.MICROPHONE to "1",
                PrivacyField.CLIPBOARD to "1",
                PrivacyField.SHARE_WIFI to "1",
                PrivacyField.FOLLOW_WIFI to "1",
                PrivacyField.POSITION to PositionMode.HOST.name,
            ),
            emptySet(),
        )

        fun decode(raw: String): InstancePrivacy {
            val json = JSONObject(raw)
            // 保存过的配置总带有 blocked，缺席的开关表示该实例已关闭
            if (json.length() == 0) return defaults()
            var result = InstancePrivacy()
            val blocked = json.optJSONArray("blocked")
            if (blocked != null) result = result.copy(blockedSensors = (0 until blocked.length()).map { blocked.getInt(it) }.toSet())
            // 坐标先于固定模式解码，避免依赖 JSON 键的顺序
            for (field in PrivacyField.entries.sortedBy { it == PrivacyField.POSITION }) {
                if (json.has(field.name)) result = result.change(field, json.getString(field.name))
            }
            return result
        }
    }
}
