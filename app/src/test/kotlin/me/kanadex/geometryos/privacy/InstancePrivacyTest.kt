// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.privacy

import android.app.AppOpsManager
import android.content.Intent
import android.hardware.Sensor
import android.location.LocationManager
import android.os.Looper
import android.os.Process
import androidx.activity.ComponentActivity
import io.a10vm.runtime.VmRegistry
import io.a10vm.runtime.VmDevice
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.kanadex.geometryos.privacy.PrivacyField.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/*
 * 同一 ROM 的两个实例是最小的隔离反例。每次检查同时断言配置、真实能力与提醒，
 * 防止以设置项回显代替运行时约束。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InstancePrivacyTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val registry get() = VmRegistry.get(context)
    private val denied = HostGrant(GrantRoute.REQUEST, "Permission denied")
    private val granted = HostGrant(GrantRoute.GRANTED)
    private val camera = Capability.CAMERA
    private val microphone = Capability.MICROPHONE
    private fun vm(api: Int, label: String) = registry.create("android$api@1.0.0", "", "Builtin", label)

    @Test fun freshAndUpgradedInstancesRequestAllCapabilitiesButPersistExplicitOptOut() {
        val defaults = InstancePrivacy.defaults()
        assertEquals(defaults, InstancePrivacy.decode("{}"))
        assertTrue(defaults.followWifi)
        assertTrue(defaults.clipboard)
        assertTrue(InstancePrivacy.sensorTypes.all(defaults::allowsSensor))
        val gaps = Capability.entries.associateWith { denied }
        for (api in listOf(9, 10, 15)) {
            val device = vm(api, "Default$api")
            assertEquals(defaults, device.privacy)
            assertEquals(gaps, registry.reviewPermissions(device.id, gaps))
            registry.changePrivacy(device.id) {
                it.toggle(CAMERA, false).toggle(MICROPHONE, false).toggle(SHARE_WIFI, false).toggle(CLIPBOARD, false)
                    .change(POSITION, "OFF").sensor(Sensor.TYPE_STEP_COUNTER, false)
                    .sensor(Sensor.TYPE_STEP_DETECTOR, false)
            }
            val saved = registry.find(device.id)!!.privacy
            assertFalse(saved.followWifi)
            assertTrue(Capability.entries.none(saved::needs))
            assertEquals(saved, InstancePrivacy.decode(saved.encode()))
            assertTrue(registry.reviewPermissions(device.id, gaps).isEmpty())
        }
        assertTrue(Capability.entries.none(InstancePrivacy()::needs))
    }

    @Test fun clipboardDirectionsHaveIndependentGrantsAndShareOneSettingsVisit() {
        val read = Capability.CLIPBOARD_READ
        val write = Capability.CLIPBOARD_WRITE
        val profile = InstancePrivacy.defaults()
        val ops = shadowOf(context.getSystemService(AppOpsManager::class.java))
        fun mode(key: Capability, mode: Int) {
            ops.setMode(requireNotNull(key.clipboardOp), Process.myUid(), context.packageName, mode)
        }
        mode(read, AppOpsManager.MODE_IGNORED)
        mode(write, AppOpsManager.MODE_ALLOWED)
        assertFalse(profile.permits(context, read))
        assertTrue(profile.permits(context, write))
        mode(write, AppOpsManager.MODE_ERRORED)
        val gaps = setOf(read, write).associateWith { HostGrant.read(context, it) }
        assertTrue(gaps.all { it.value.route == GrantRoute.APP_SETTINGS && it.key.request.isEmpty() })
        val step = PermissionDispatcher.nextStep(gaps.keys, gaps, emptySet())!!
        assertNull(PermissionDispatcher.nextStep(gaps.keys, gaps, setOf(step.key)))
        mode(read, AppOpsManager.MODE_ALLOWED)
        assertTrue(profile.permits(context, read))
        assertFalse(profile.permits(context, write))
        val panel = PrivacyPanel("A", profile, gaps - read, emptySet(), null, "vm")
        val row = panel.groups(PanelSection.OVERVIEW).getValue("共享").single()
        assertTrue(panel.warning(row))
        assertEquals(write, row.capability)
        assertFalse(profile.toggle(CLIPBOARD, false).permits(context, read))
    }

    @Test fun hostPermissionCannotEnableAnotherInstanceAndRevokeDoesNotRewriteIntent() {
        val requested = InstancePrivacy.defaults()
        val isolated = requested.toggle(CAMERA, false)
        val host = shadowOf(context)
        host.grantPermissions(requireNotNull(camera.permission), requireNotNull(microphone.permission))
        assertTrue(requested.permits(context, camera))
        assertFalse(isolated.permits(context, camera))
        assertTrue(requested.permits(context, microphone))
        host.denyPermissions(requireNotNull(camera.permission))
        assertTrue(requested.camera)
        assertFalse(requested.permits(context, camera))
        assertTrue(requested.permits(context, microphone))
        assertEquals(GrantRoute.APP_SETTINGS, HostGrant.read(context, camera, fixed = true).route)
    }

    @Test fun twoConsumersCanShareOneGrantWithoutSharingIgnoreOrConfiguration() {
        val id = vm(10, "Location").id
        val position = Capability.POSITION
        val wifi = Capability.WIFI
        val facts = mapOf(position to denied, wifi to denied)
        registry.changePrivacy(id) { it.toggle(SHARE_WIFI, true).change(POSITION, "HOST") }
        assertEquals(setOf(wifi), registry.reviewPermissions(id, facts, mapOf(position to denied)).keys)
        registry.changePrivacy(id) { it.toggle(SHARE_WIFI, false) }
        assertTrue(registry.reviewPermissions(id, facts).isEmpty())
        assertEquals(setOf(position), registry.reviewPermissions(id, facts, forBoot = false).keys)
        registry.changePrivacy(id) { it.change(POSITION, "OFF").toggle(SHARE_WIFI, true) }
        assertEquals(setOf(wifi), registry.reviewPermissions(id, facts).keys)
    }

    @Test fun isolationAcrossClonesAndVersions() {
        for (api in listOf(9, 10, 15)) {
            val first = vm(api, "A$api")
            val second = vm(api, "B$api")
            val profile = registry.changePrivacy(first.id) {
                it.toggle(CAMERA, true).toggle(CLIPBOARD, true).change(MODEL, "A$api")
                    .change(SSID, "net$api").sensor(Sensor.TYPE_GYROSCOPE, false)
                    .change(COORDINATES, "12.5, 23.25").change(POSITION, "FIXED").change(GPU, "Mali-G78")
            }
            assertEquals(profile, registry.find(first.id)!!.privacy)
            assertEquals(InstancePrivacy.defaults(), registry.find(second.id)!!.privacy)
            assertFalse(profile.allowsSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED))
            assertTrue(second.privacy.allowsSensor(Sensor.TYPE_GYROSCOPE))
            assertFalse(profile.needs(Capability.POSITION))
            assertFalse(second.privacy.permits(context, camera))
            assertNotEquals(profile.identity("A", first.id)["ro.serialno"], second.privacy.identity("B", second.id)["ro.serialno"])
            assertEquals("versebox", profile.identity("renamed", first.id)["ro.product.brand"])
            assertEquals("A$api", profile.identity("renamed", first.id)["ro.product.model"])
            assertEquals("renamed", second.privacy.identity("renamed", second.id)["ro.product.model"])
        }
    }

    @Test fun ignoreIsPerInstancePerPurposeAndExpiresOnObservedGrant() {
        val a = vm(15, "A").id
        val b = vm(15, "B").id
        val gaps = mapOf(camera to denied, microphone to denied)
        for (id in listOf(a, b)) registry.changePrivacy(id) { it.toggle(CAMERA, true).toggle(MICROPHONE, true) }
        assertEquals(setOf(microphone), registry.reviewPermissions(a, gaps, mapOf(camera to denied)).keys)
        assertEquals(gaps, registry.reviewPermissions(b, gaps))
        assertEquals(gaps, registry.reviewPermissions(a, gaps, forBoot = false))
        assertEquals(setOf(microphone), registry.reviewPermissions(a, gaps).keys)
        registry.reviewPermissions(b, mapOf(camera to granted))
        assertEquals(gaps, registry.reviewPermissions(a, gaps))
        assertTrue(registry.find(a)!!.privacy.camera)
        assertTrue(registry.reviewPermissions(a, gaps, gaps).isEmpty())
        registry.changePrivacy(a) { it.toggle(CAMERA, false) }
        registry.changePrivacy(a) { it.toggle(CAMERA, true) }
        assertEquals(setOf(camera), registry.reviewPermissions(a, gaps).keys)
    }

    @Test fun staleConfirmationCannotHideChangedGrantOrNewRequirement() {
        val id = vm(9, "C").id
        val original = mapOf(camera to denied)
        registry.changePrivacy(id) { it.toggle(CAMERA, true).toggle(MICROPHONE, true) }
        val actual = mapOf(camera to denied.copy(route = GrantRoute.APP_SETTINGS), microphone to denied)
        assertEquals(actual, registry.reviewPermissions(id, actual, original))
        registry.reviewPermissions(id, actual, actual)
        val changed = mapOf(camera to actual.getValue(camera).copy(sdk = 36))
        assertEquals(changed, registry.reviewPermissions(id, changed))
    }

    @Test fun schedulerMergesLocationRequestsAndDoesNotLoopAfterDenial() {
        val gaps = linkedMapOf(Capability.WIFI to denied, Capability.POSITION to denied,
            camera to HostGrant(GrantRoute.APP_SETTINGS), microphone to HostGrant(GrantRoute.APP_SETTINGS))
        val first = PermissionDispatcher.nextStep(gaps.keys, gaps, emptySet())!!
        assertEquals(Capability.WIFI, first.capability)
        assertEquals(2, first.capability.request.size)
        val second = PermissionDispatcher.nextStep(gaps.keys, gaps, setOf(first.key))!!
        assertEquals(GrantRoute.APP_SETTINGS, second.route)
        assertNull(PermissionDispatcher.nextStep(gaps.keys, gaps, setOf(first.key, second.key)))
        assertNull(PermissionDispatcher.nextStep(setOf(camera), mapOf(camera to granted), emptySet()))
        val locationOff = HostGrant(GrantRoute.LOCATION_SETTINGS)
        val afterGrant = mapOf(Capability.POSITION to locationOff, Capability.WIFI to locationOff)
        val settings = PermissionDispatcher.nextStep(afterGrant.keys, afterGrant, setOf(first.key))!!
        assertEquals(GrantRoute.LOCATION_SETTINGS, settings.route)
        assertNull(PermissionDispatcher.nextStep(afterGrant.keys, afterGrant, setOf(first.key, settings.key)))
        val declined = mapOf(Capability.WIFI to HostGrant(GrantRoute.APP_SETTINGS))
        assertNull(PermissionDispatcher.nextStep(declined.keys, declined, setOf(first.key)))
        assertEquals(GrantRoute.LOCATION_SETTINGS, PermissionDispatcher.nextStep(setOf(Capability.WIFI),
            mapOf(Capability.WIFI to HostGrant(GrantRoute.LOCATION_SETTINGS)), emptySet())!!.route)
    }

    @Test fun visiblePanelsObserveOtherPagesAndHostChangesWithoutNavigation() = runBlocking {
        val a = vm(10, "A")
        val b = vm(10, "B")
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        val owner = controller.get()
        val dispatcher = PermissionDispatcher(owner)
        val permission = requireNotNull(camera.permission)
        shadowOf(context).denyPermissions(permission)
        val overview = PrivacyViewModel(owner, a.id, dispatcher, this, PanelSection.OVERVIEW)
        val network = PrivacyViewModel(owner, a.id, dispatcher, this, PanelSection.NETWORK)
        val observers = listOf(overview.observe(), network.observe())
        try {
            withTimeout(10_000) {
                overview.panel.first { it != null && camera in it.gaps }
                network.panel.first { it?.profile?.shareWifi == true }
                registry.changePrivacy(b.id) { it.toggle(CAMERA, false) }
                registry.changePrivacy(a.id) { it.toggle(SHARE_WIFI, false) }
                val updated = overview.panel.first { it?.profile?.shareWifi == false }!!
                assertTrue(updated.profile.camera)
                assertFalse(Capability.WIFI in updated.gaps)
                val rows = network.panel.first { it?.profile?.shareWifi == false }!!.groups(PanelSection.NETWORK)
                assertFalse(rows.values.first().single { it.field == FOLLOW_WIFI }.visible)
                shadowOf(context).grantPermissions(permission)
                context.sendBroadcast(Intent(LocationManager.MODE_CHANGED_ACTION))
                shadowOf(Looper.getMainLooper()).idle()
                overview.panel.first { it != null && camera !in it.gaps }
                assertFalse(registry.privacy(b.id).camera)
            }
        } finally {
            observers.forEach { it.cancelAndJoin() }
            controller.destroy()
        }
    }

    @Test fun sensorsFollowActualGuestInventoryAndRomBinding() {
        val gyro = Sensor.TYPE_GYROSCOPE
        val accel = Sensor.TYPE_ACCELEROMETER
        val device = VmDevice("left", "A", "android15@1.1.1", "a", "b", "c", romPayload = "A")
        val root = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val offered = setOf(gyro, accel)
        val evidence = SensorInventory(true, offered, setOf(gyro))
        SensorInventory.record(root, device, evidence)
        assertEquals(evidence, SensorInventory.read(root, device))
        assertNull(SensorInventory.read(root, device.copy(id = "right")))
        assertNull(SensorInventory.read(root, device.copy(romPayload = "B")))
        assertNull(SensorInventory.read(root, device.copy(romSource = "LOCAL")))
        val panel = PrivacyPanel("A", device.privacy, emptyMap(), offered, evidence, device.id)
        fun PrivacyPanel.state(type: Int) = groups(PanelSection.SENSORS).values.single()
            .single { it.sensor == type }.description
        assertEquals("已开启", panel.state(gyro))
        assertEquals("当前系统未提供此传感器", panel.state(accel))
        assertEquals("实体机不支持", panel.state(Sensor.TYPE_PRESSURE))
        assertEquals("已关闭", panel.copy(profile = device.privacy.sensor(gyro, false)).state(gyro))
        assertEquals("待启动检测", panel.copy(inventory = null).state(gyro))
        assertEquals("重启虚拟机后生效", panel.copy(inventory = evidence.copy(offered = setOf(accel))).state(gyro))
        val old = device.copy(romId = "android10")
        SensorInventory.record(root, old, SensorInventory(false, offered, emptySet()))
        assertEquals("当前系统尚未接入", panel.copy(inventory = SensorInventory.read(root, old)).state(gyro))
        SensorInventory.clear(root)
        assertNull(SensorInventory.read(root, old))
    }

    @Test fun bothThemesShareRowsWarningsAndConditionalEditors() {
        val p = InstancePrivacy().toggle(CAMERA, true).toggle(SHARE_WIFI, true).toggle(FOLLOW_WIFI, true)
        val panel = PrivacyPanel("Example", p, mapOf(camera to denied, Capability.WIFI to denied),
            InstancePrivacy.sensorTypes.toSet(), null, "vm")
        val rows = panel.groups(PanelSection.OVERVIEW).values.first()
        assertEquals(listOf("网络", "相机", "麦克风", "传感器", "地理位置", "硬件信息"), rows.map { it.title })
        assertEquals(listOf("网络", "相机"), rows.filter(panel::warning).map { it.title })
        assertEquals(true, rows[1].checked)
        assertEquals(false, rows[2].checked)
        assertEquals(12, panel.groups(PanelSection.SENSORS).values.single().size)
        assertEquals(8, panel.groups(PanelSection.HARDWARE).values.flatten().size)
        assertFalse(panel.groups(PanelSection.LOCATION).values.single().last().enabled)
        assertFalse(panel.groups(PanelSection.NETWORK).values.first().last().enabled)
        assertFalse(p.toggle(SHARE_WIFI, false).enabled(FOLLOW_WIFI))
        val hidden = panel.copy(profile = p.toggle(SHARE_WIFI, false))
        assertFalse(hidden.groups(PanelSection.NETWORK).values.first().single { it.field == FOLLOW_WIFI }.visible)
        assertTrue(panel.groups(PanelSection.NETWORK).values.first().single { it.field == FOLLOW_WIFI }.visible)
        assertFalse(panel.copy(gaps = emptyMap()).warning(rows[1]))
    }

    private fun snapshot() = JSONObject().put("connected", true).put("hostNetId", 23)
        .put("wifi", JSONObject().put("scans", JSONArray().put("private")).put("ssid", "host")
            .put("bssid", "host-radio").put("locationEnabled", true).put("locationPermission", true))
        .put("addresses", JSONArray().put("192.168.1.4/24").put("2001:db8::8/64"))
        .put("dns", JSONArray().put("1.1.1.1")).put("routes", JSONArray()
            .put(JSONObject().put("destination", "0.0.0.0/0").put("gateway", "192.168.1.1")))

    @Test fun addressPreviewTracksOverridesAndRestoresTheCurrentLink() {
        val baseline = InstancePrivacy.defaults()
        fun values(profile: InstancePrivacy): Map<PrivacyField, String> {
            val data = snapshot()
            NetworkProjection.apply(data, profile, "current")
            return NetworkProjection.values(data)
        }
        val original = values(baseline)
        assertEquals("host", original[SSID])
        assertEquals("192.168.1.4", original[IPV4])
        assertEquals("192.168.1.1", original[GATEWAY])
        assertEquals("1.1.1.1", original[DNS4])
        assertEquals("2001:db8::/64", original[PREFIX])
        assertTrue(original.getValue(MAC).startsWith("02:"))
        val rotated = baseline.change(MAC, "06:09:11:fe:32:25").change(IPV4, "192.168.1.210")
        assertEquals("06:09:11:fe:32:25", values(rotated)[MAC])
        assertEquals("192.168.1.210", values(rotated)[IPV4])
        assertEquals(original, values(rotated.change(MAC, "").change(IPV4, "")))
    }

    @Test fun generatedDraftsAndAllGpuProfilesPassTheSameValidationAsManualInput() {
        val original = InstancePrivacy.defaults()
        val fields = PrivacyField.entries.filter { it.canGenerate }
        assertEquals(setOf(MAC, BSSID, SSID, SERIAL), fields.toSet())
        repeat(32) {
            for (key in fields) {
                val draft = key.generate()
                assertTrue(original[key].isEmpty())
                assertEquals(draft, original.change(key, draft)[key])
                if (key == MAC || key == BSSID) assertEquals(2, draft.take(2).toInt(16) and 3)
                if (key == SERIAL) assertTrue(draft.matches(Regex("[A-Z0-9]{12}")) &&
                    draft.any(Char::isDigit) && draft.any(Char::isLetter))
            }
        }
        assertEquals(36, InstancePrivacy.gpuModels.toSet().size)
        for (model in InstancePrivacy.gpuModels) {
            val saved = original.change(GPU, model)
            assertEquals(model, InstancePrivacy.decode(saved.encode())[GPU])
        }
    }

    @Test fun networkProjectionIsPrivateAndPreservesHostTransport() {
        val local = InstancePrivacy().change(SSID, "local").change(IPV4, "10.0.0.8")
            .change(GATEWAY, "10.0.0.1").change(DNS4, "8.8.8.8").change(PREFIX, "fd00::/64")
        val first = snapshot()
        NetworkProjection.apply(first, local, "a")
        val wifi = first.getJSONObject("wifi")
        assertEquals("\"local\"", wifi.getString("ssid"))
        assertEquals(0, wifi.getJSONArray("scans").length())
        assertEquals(0x0800000a, wifi.getJSONObject("dhcp").getInt("ipAddress"))
        assertEquals("10.0.0.1", first.getJSONArray("routes").getJSONObject(0).getString("gateway"))
        assertEquals("8.8.8.8", first.getJSONArray("dns").getString(0))
        assertTrue(first.getJSONArray("addresses").getString(1).startsWith("fd00:"))
        assertEquals(23, first.getInt("hostNetId"))
        val second = snapshot()
        val shared = local.toggle(SHARE_WIFI, true).toggle(FOLLOW_WIFI, true)
        NetworkProjection.apply(second, shared, "b")
        assertEquals("host", second.getJSONObject("wifi").getString("ssid"))
        assertNotEquals(wifi.getString("mac"), second.getJSONObject("wifi").getString("mac"))
        second.getJSONObject("wifi").put("locationPermission", false)
        NetworkProjection.apply(second, shared, "b")
        assertEquals(0, second.getJSONObject("wifi").getJSONArray("scans").length())
        assertEquals("\"local\"", second.getJSONObject("wifi").getString("ssid"))
    }

    @Test fun resetRunsOnceAndDoesNotReplaceSecureSettings() {
        val dir = File(context.cacheDir, "runtime").apply { mkdirs() }
        val user = File(dir, "rootfs/data/system/users/0").apply { mkdirs() }
        val cache = File(user, "settings_ssaid.xml").apply { writeText("old") }
        val secure = File(user, "settings_secure.xml").apply { writeText("keep") }
        val p = InstancePrivacy().change(RESET_ID, UUID.randomUUID().toString()).change(GPU, "Mali-G78")
        p.prepareAndroidId(dir)
        assertFalse(cache.exists())
        assertEquals("old", File(dir, "previous-ssaid/settings_ssaid.xml").readText())
        cache.writeText("new")
        p.prepareAndroidId(dir)
        assertEquals("new", cache.readText())
        assertEquals("keep", secure.readText())
        p.prepareRenderer(dir)
        assertEquals("Mali-G78", File(dir, "gpu.sock.renderer").readText())
        InstancePrivacy().prepareRenderer(dir)
        assertEquals("", File(dir, "gpu.sock.renderer").readText())
    }

    @Test fun invalidInputsDoNotCommitAndLegacyProfilesKeepDefaults() {
        val id = vm(10, "Validation").id
        for ((key, value) in listOf(MODEL to "x\nro.secure=0", SERIAL to "foo bar", COORDINATES to "NaN,0",
            COORDINATES to "90,181", POSITION to "FIXED", MAC to "ff:00:00:00:00:00", SSID to "长".repeat(11),
            IPV4 to "host.example", PREFIX to "fd00::1/64", DNS6 to "192.0.2.1")) {
            assertThrows(IllegalArgumentException::class.java) { registry.changePrivacy(id) { it.change(key, value) } }
        }
        assertEquals(InstancePrivacy.decode("{}"), registry.find(id)!!.privacy)
        assertThrows(IllegalArgumentException::class.java) {
            registry.changePrivacy(id) { it.toggle(SHARE_WIFI, false).toggle(FOLLOW_WIFI, true) }
        }
    }
}
