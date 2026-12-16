// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.shared.vmsettings

import io.a10vm.runtime.VmRegistry
import io.a10vm.ui.boot.BootRestartBus
import io.a10vm.ui.verse.VmRuntime
import io.a10vm.ui.vm.VmActions
import me.kanadex.geometryos.display.android.RecoveryPanel
import me.kanadex.geometryos.recovery.RecoveryImages
import io.a10vm.ui.settings.AppPreferences
import io.a10vm.ui.settings.SettingsBackup
import me.kanadex.geometryos.display.HostDisplay
import me.kanadex.geometryos.display.VmDisplayMode
import me.kanadex.geometryos.display.android.DisplaySettings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/*
 * 夹具通过应用的 SQLite 和设置备份入口验证注册项，并以可控窗口状态驱动客体电源策略。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GuestSettingsTest {
    private fun alternative(setting: GuestSetting): String =
        if (setting == GuestSettings.recovery) "ab".repeat(32)
        else setting.options(host, emptyMap(), false).first { it.token != setting.defaultToken }.token

    private val context = RuntimeEnvironment.getApplication()
    private val registry = VmRegistry.get(context)
    private val preferences = AppPreferences.get(context)
    private val host = HostDisplay.of(1080, 2400, 420)

    @Test fun registeredDefaultsApplyToNewAndFollowingInstancesAndSurviveSettingsRestore() {
        val alternatives = GuestSettings.global.associateWith { setting ->
            alternative(setting)
        }
        for ((setting, token) in alternatives) assertTrue(preferences.setGuestDefault(setting.key, token))
        val following = registry.create("android10")
        val fixed = registry.create("android10")
        for (setting in alternatives.keys) assertTrue(registry.setGuestSetting(fixed.id, setting, setting.defaultToken))
        val backup = SettingsBackup.parse(SettingsBackup.exportPayload(context, "fixture", 1L))
        for ((setting, token) in alternatives) {
            assertEquals(GuestSettings.FOLLOW, GuestSettings.selection(checkNotNull(registry.find(following.id)), setting))
            assertEquals(token, setting.resolve(GuestSettings.selection(following, setting), preferences.guestDefaults.value))
            assertTrue(preferences.setGuestDefault(setting.key, setting.defaultToken))
            assertEquals(setting.defaultToken, setting.resolve(GuestSettings.selection(following, setting), preferences.guestDefaults.value))
        }
        SettingsBackup.apply(context, backup)
        val persistedFixed = checkNotNull(registry.find(fixed.id))
        for ((setting, token) in alternatives) {
            val createdAfterRestore = checkNotNull(registry.find(following.id))
            assertEquals(token, setting.resolve(GuestSettings.selection(createdAfterRestore, setting), preferences.guestDefaults.value))
            assertEquals(setting.defaultToken, setting.resolve(GuestSettings.selection(persistedFixed, setting), preferences.guestDefaults.value))
        }
        val afterRestore = registry.create("android10")
        for ((setting, token) in alternatives) {
            assertEquals(token, setting.resolve(GuestSettings.selection(afterRestore, setting), preferences.guestDefaults.value))
        }
    }

    @Test fun categoriesGroupRegisteredSettingsInOrder() {
        val groups = GuestSettings.globalByCategory
        assertEquals(listOf(GuestSettingCategories.DISPLAY, GuestSettingCategories.RUN), groups.map { it.first })
        val display = groups.first().second
        assertEquals(listOf(GuestSettings.resolution, GuestSettings.backgroundScreenOff), display)
        assertEquals(listOf(GuestSettings.recovery), groups.last().second)
        assertTrue(groups.all { (category, settings) -> settings.all { it.category == category } })
        assertEquals("显示", GuestSettingCategories.DISPLAY.title)
        assertNull(GuestSettingCategories.find("missing"))
    }

    @Test fun recoverySelectionAndBootRequestsStayWithTheirOwnInstances() {
        val setting = GuestSettings.recovery
        val token = alternative(setting)
        val instances = listOf("android9", "android10", "android15", "android15").map { registry.create(it) }
        fun effective(index: Int) = setting.resolve(GuestSettings.selection(
            checkNotNull(registry.find(instances[index].id)), setting), preferences.guestDefaults.value)
        assertEquals(RecoveryImages.FIRST, effective(0))
        assertTrue(registry.setGuestSetting(instances.last().id, setting, RecoveryImages.FIRST))
        assertTrue(preferences.setGuestDefault(setting.key, token))
        assertEquals(listOf(token, token, token, RecoveryImages.FIRST), instances.indices.map(::effective))
        assertFalse(preferences.setGuestDefault(setting.key, GuestSettings.FOLLOW))
        assertFalse(registry.setGuestSetting(instances.first().id, setting, "../other"))
        val options = setting.options(host, preferences.guestDefaults.value, true)
        val rows = listOf(RecoveryImages.Image(RecoveryImages.FIRST, 0, true), RecoveryImages.Image(token, 50, false))
        val panel = RecoveryPanel.create(rows, token, options)
        assertEquals(listOf(GuestSettings.FOLLOW, RecoveryImages.FIRST, token),
            panel.groups.flatMap { group -> group.items.map { it.token } })
        assertFalse(panel.missing)
        assertTrue(RecoveryPanel.create(rows.take(1), token, options).missing)
        assertTrue(RecoveryPanel.create(rows.take(1), effective(2), options).missing)
        assertFalse(RecoveryPanel.create(rows.take(1), effective(3), options).missing)
        assertEquals(2, RecoveryPanel.create(rows, token, setting.options(host, emptyMap(), false)).groups.size)
        val a = instances[2].id
        val b = instances[3].id
        BootRestartBus.request(a, true)
        BootRestartBus.request(b)
        assertEquals(false, BootRestartBus.consume(b))
        assertEquals(true, BootRestartBus.consume(a))
        assertNull(BootRestartBus.consume(a))
        BootRestartBus.rememberRepair(a, true)
        BootRestartBus.retry(a)
        assertEquals(true, BootRestartBus.consume(a))
        val running = VmRuntime(state = "RUNNING", recovery = true)
        assertTrue(VmActions.canEnter(running))
        assertTrue(VmActions.canStop(running))
        assertFalse(VmActions.canStart(running))
        assertFalse(VmActions.canImport(running))
        assertEquals(1, VmActions.runningCount(mapOf(a to running)))
    }

    @Test fun patchingOneDeviceKeepsOtherInstancesAndOrderUntouched() {
        val first = registry.create("android9")
        val second = registry.create("android10")
        val devices = listOf(first, second)
        val untouched = GuestSettings.patchDevice(devices, first)
        assertSame(devices, untouched)

        val updated = second.copy(guestSettings = second.guestSettings + ("backgroundScreenOff" to "disabled"))
        val patched = GuestSettings.patchDevice(devices, updated)
        assertEquals(2, patched.size)
        assertSame(first, patched[0])
        assertEquals(updated, patched[1])
        assertSame(devices, GuestSettings.patchDevice(devices, first.copy(id = "missing")))
    }

    @Test fun optionsAreStableAcrossRepeatedDerivation() {
        val device = registry.create("android15")
        val defaults = preferences.guestDefaults.value
        val first = GuestSettings.backgroundScreenOff.options(host, defaults, true)
        val second = GuestSettings.backgroundScreenOff.options(host, defaults, true)
        assertEquals(first, second)
        assertEquals(defaults, preferences.guestDefaults.value)
    }

    @Test fun customValueUsesTheSameValidationAndFollowResolver() {
        val setting = GuestSetting(
            key = "fixtureNumber", title = "Fixture",
            category = GuestSettingCategories.DISPLAY, defaultToken = "1",
            customInput = GuestSettingInput("Value") { it.trim().toIntOrNull()?.toString() },
            accepts = { it.toIntOrNull() in 1..100 },
            choices = { listOf(GuestSettingOption("1", "One")) },
            describe = { token, _ -> token },
        )
        assertNull(setting.customToken("101"))
        assertEquals("42", setting.customToken(" 042 "))
        val defaults = mapOf(setting.key to "42")
        assertEquals("42", setting.resolve(GuestSettings.FOLLOW, defaults))
        assertEquals("42", setting.options(host, defaults, true).last().summary)
        assertFalse(setting.isConcrete(GuestSettings.FOLLOW))
    }

    @Test fun versionFourRowsKeepTheirOriginalSettingsAfterUpgrade() {
        val file = context.filesDir.resolve("registry/versebox.db")
        check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("""
                CREATE TABLE vm_instance (
                    id TEXT PRIMARY KEY, name TEXT, name_key TEXT, rom_id TEXT, root TEXT,
                    runtime_dir TEXT, window_dir TEXT, legacy INTEGER DEFAULT 0,
                    display_mode TEXT DEFAULT '', rom_payload TEXT DEFAULT '', rom_source TEXT DEFAULT '',
                    created_at INTEGER DEFAULT 0, updated_at INTEGER DEFAULT 0, boot_at INTEGER DEFAULT 0,
                    session_started_at INTEGER DEFAULT 0, session_ended_at INTEGER DEFAULT 0
                )
            """.trimIndent())
            db.execSQL("CREATE TABLE schema_meta (key TEXT PRIMARY KEY, value TEXT)")
            db.execSQL("INSERT INTO schema_meta VALUES ('migrated_from_prefs', '1')")
            val insert = "INSERT INTO vm_instance (id, name, name_key, rom_id, root, runtime_dir, window_dir, display_mode) " +
                "VALUES (?, ?, ?, 'android10', '', 'vm', 'window', ?)"
            db.execSQL(insert, arrayOf("implicit", "Implicit", "implicit", ""))
            db.execSQL(insert, arrayOf("fixed", "Fixed", "fixed", VmDisplayMode.NativeLandscape.token))
            db.version = 4
        }
        val defaults = GuestSettings.global.associate { setting ->
            setting.key to alternative(setting)
        }
        val implicit = checkNotNull(registry.find("implicit"))
        val fixed = checkNotNull(registry.find("fixed"))
        assertTrue(implicit.guestSettings.isEmpty())
        assertEquals(alternative(GuestSettings.recovery),
            GuestSettings.recovery.resolve(GuestSettings.selection(implicit, GuestSettings.recovery), defaults))
        assertEquals(VmDisplayMode.NativePortrait, DisplaySettings.effectiveMode(implicit, defaults))
        assertEquals(VmDisplayMode.NativeLandscape, DisplaySettings.effectiveMode(fixed, defaults))
        assertTrue(GuestSettings.shouldScreenOff(GuestSettings.selection(implicit, GuestSettings.backgroundScreenOff), defaults))
        assertTrue(GuestSettings.shouldScreenOff(GuestSettings.selection(fixed, GuestSettings.backgroundScreenOff), defaults))
    }

    @Test fun nativeGeometryIsResolvedAgainThroughBothPaths() {
        val device = registry.create("android9")
        val native = VmDisplayMode.NativeLandscape
        assertTrue(preferences.setGuestDefault(GuestSettings.resolution.key, native.token))
        val secondHost = HostDisplay.of(720, 1600, 320)
        val effective = DisplaySettings.effectiveMode(device, preferences.guestDefaults.value)
        assertEquals(host.landscape, effective.resolve(host))
        assertEquals(secondHost.landscape, effective.resolve(secondHost))
        assertTrue(registry.setGuestSetting(device.id, GuestSettings.resolution, native.token))
        val direct = DisplaySettings.effectiveMode(checkNotNull(registry.find(device.id)), emptyMap())
        assertEquals(secondHost.landscape, direct.resolve(secondHost))
        assertEquals(host.landscape, direct.resolve(host))
    }

    @Test fun backgroundPowerReconcilesLatestSettingWithoutRestartAndRetriesFailure() {
        val vm = registry.create("android15")
        val setting = GuestSettings.backgroundScreenOff
        val disabled = setting.options(host, emptyMap(), false).first { it.token != setting.defaultToken }.token
        val policy = GuestDisplayPowerPolicy()
        val sent = mutableListOf<Boolean>()
        fun tick(visible: Boolean) {
            val current = checkNotNull(registry.find(vm.id))
            val enabled = GuestSettings.shouldScreenOff(GuestSettings.selection(current, setting), preferences.guestDefaults.value)
            policy.update(visible, enabled) { sent.add(it) }
        }
        tick(true)
        tick(false)
        assertTrue(preferences.setGuestDefault(setting.key, disabled))
        tick(false)
        tick(false)
        assertTrue(registry.setGuestSetting(vm.id, setting, setting.defaultToken))
        tick(false)
        tick(true)
        assertEquals(listOf(true, false, true, false, true), sent)
        assertThrows(IllegalStateException::class.java) { policy.update(false, true) { error("fixture") } }
        policy.update(false, true) { sent.add(it) }
        assertFalse(sent.last())
        assertEquals(6, sent.size)
    }
}
