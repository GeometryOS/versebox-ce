// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.network

import android.app.NotificationManager
import android.os.Looper
import io.a10vm.ui.boot.RomGate
import io.a10vm.ui.navigation.Route
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.kanadex.geometryos.boot.BootEvent
import me.kanadex.geometryos.prompts.PromptQueue
import me.kanadex.geometryos.prompts.VmPrompts
import org.robolectric.Shadows.shadowOf
import io.a10vm.records.RecordCollector
import io.a10vm.records.RecordKind
import io.a10vm.records.RecordStatus
import io.a10vm.records.RecordStore
import io.a10vm.runtime.VmRegistry
import io.a10vm.ui.verse.VmRuntime
import me.kanadex.geometryos.shared.vmsettings.GuestSettings
import me.kanadex.geometryos.shared.vmsettings.SettingEffect
import me.kanadex.geometryos.shared.vmsettings.VmSettingDispatcher
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private fun eventually(message: () -> String, condition: () -> Boolean) {
    repeat(300) {
        if (condition()) return
        Thread.sleep(50)
    }
    fail(message())
}

private fun daemonProcess(host: String, port: Int): Process {
    require(host == "127.0.0.1")
    val wsl = System.getenv("VERSEBOX_TEST_WSL")
    val prefix = if (wsl == null) emptyList() else listOf("wsl.exe", "-d", wsl, "--")
    val binary = requireNotNull(System.getenv("VERSEBOX_TEST_ADBD"))
    return ProcessBuilder(prefix + listOf(binary, host, port.toString()))
        .redirectError(ProcessBuilder.Redirect.INHERIT).start()
}

private fun awaitProxyRelease(port: Int) {
    // Windows 的 WSL 回环代理在 Linux 进程退出后异步撤销。
    if (System.getenv("VERSEBOX_TEST_WSL") != null) {
        eventually({ "WSL 未释放 $port" }) { runCatching { AdbPorts.probe(port) }.isSuccess }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NetworkAdbTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val registry get() = VmRegistry.get(context)
    private fun device(name: String) = registry.create("android15@1.1.1", "", "Builtin", name)

    @Test fun savedNavigationStackRestoresTheNetworkPanelForTheRightInstance() {
        val codec = ListSerializer(Route.serializer())
        val before = listOf(Route.Main, Route.VmManage("vm-a"), Route.NetworkAdb("vm-a"),
            Route.AdbComputer("vm-a", "a:b"),
            Route.VmManage("vm-b"), Route.NetworkAdb("vm-b"))
        val saved = Json.encodeToString(codec, before)
        assertEquals(before, Json.decodeFromString(codec, saved))
    }

    @Test fun draftRetainsArbitraryInputWithoutChangingListener() {
        val live = AdbState(loaded = true, config = AdbConfig(true, false, false, 17555, 17555),
            endpoint = "127.0.0.1:17555")
        for (bad in listOf("666来了", "65536", "6466464", "000000", "-1", "0", "22", "", " 1024")) {
            val panel = AdbPanel(live, bad)
            assertEquals(bad, panel.port)
            assertNotNull(panel.problem)
            assertFalse(panel.canIncrease || panel.canDecrease)
            assertEquals("adb connect 127.0.0.1:17555", panel.command)
        }
        val duplicate = AdbPanel(live, "17556", taken = true)
        assertTrue(duplicate.invalid)
        assertFalse(duplicate.canIncrease || duplicate.canDecrease)
        assertNull(duplicate.failure)
        assertFalse(AdbPanel(live, "1024").canDecrease)
        assertFalse(AdbPanel(live, "65535").canIncrease)
        assertEquals("未开启", AdbState(loaded = true).summary)
        assertTrue(AdbPorts.problem("80")!!.contains("权限"))
    }

    @Test fun automaticSearchSkipsBusyButNeverRetriesPermissionErrors() {
        assertEquals(16002, AdbPorts.available(setOf(16000)) { if (it == 16001) throw AdbBindFailure(98) })
        for (errno in listOf(1, 13, 99)) {
            var count = 0
            val result = runCatching { AdbPorts.available(emptySet()) { count++; throw AdbBindFailure(errno) } }
            assertEquals(errno, (result.exceptionOrNull() as AdbBindFailure).code)
            assertEquals(1, count)
        }
        assertTrue(runCatching { AdbPorts.available((16000..65535).toSet()) }.isFailure)
    }

    @Test fun duplicateReservationRollsBackAndDeletionReleasesOnlyItsOwner() {
        val first = device("First")
        val second = device("Second")
        val config = AdbConfig(true, false, false, 16555, 16555)
        registry.saveAdbConfig(first.id, config)
        assertTrue(runCatching { registry.saveAdbConfig(second.id, config) }.isFailure)
        assertEquals(AdbConfig(), registry.adbConfig(second.id))
        assertEquals(config, registry.adbConfig(first.id))
        assertTrue(16555 in registry.reservedAdbPorts(second.id))
        registry.delete(first.id)
        registry.saveAdbConfig(second.id, config)
        assertEquals(config, registry.adbConfig(second.id))
    }

    @Test fun onlyFocusedWindowMayClaimTheCurrentRequestAndGateHasPriority() {
        val queue = PromptQueue()
        val a = AdbPeer("first/1", "127.0.0.1:1234", "A", false)
        val b = a.copy(id = "next/1")
        queue.update("vm1", "Alpha", listOf(a))
        queue.update("vm2", "Beta", listOf(b))
        assertEquals(2, queue.delivery().waiting)
        assertNull(queue.delivery().owner)
        queue.resume("home")
        queue.focus("home")
        queue.resume("vm")
        assertEquals("home", queue.delivery().owner)
        assertNull(queue.claim(a.id, null))
        queue.focus("vm")
        queue.block("vm", true)
        assertNull(queue.delivery().request)
        queue.block("vm", false)
        assertNull(queue.claim(a.id, "home"))
        assertEquals("vm1", queue.claim(a.id, "vm")?.vmId)
        assertNull(queue.claim(a.id, "vm"))
        queue.update("vm1", "Alpha", listOf(a.copy(online = true)))
        queue.pause("vm")
        assertEquals("home", queue.delivery().owner)
        queue.pause("home")
        assertNull(queue.claim(a.id, null))
        assertEquals("vm2", queue.claim(b.id, null)?.vmId)
        queue.update("vm2", "Beta", emptyList())
        assertEquals(0, queue.delivery().waiting)
    }

    @Test fun dismissingIsNotADenialAndDoesNotHideLaterRequests() {
        val queue = PromptQueue()
        val one = AdbPeer("first/1", "127.0.0.1:3456", "A", false)
        val two = one.copy(id = "second/1", fingerprint = "B")
        queue.resume("home")
        queue.update("A", "One", listOf(one))
        queue.update("B", "Two", listOf(two))
        queue.defer(one.id, "other")
        assertEquals(one, queue.delivery().request?.peer)
        queue.defer(one.id, "home")
        assertEquals(two, queue.delivery().request?.peer)
        queue.reopen(one.id)
        assertEquals(one, queue.delivery().request?.peer)
        queue.defer(one.id, "home")
        queue.pause("home")
        queue.background()
        assertEquals(one, queue.delivery().request?.peer)
        queue.update("A", "One", listOf(one.copy(connecting = true)))
        assertEquals(two, queue.delivery().request?.peer)
    }

    @Test fun backgroundNotificationsAreWithdrawnAndGateRepliesAreBoundToTheirWindow() {
        shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val center = VmPrompts.get(context)
        val notifications = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val peer = AdbPeer("test/1", "127.0.0.1:2000", "test", false)
        center.peers("vm", "Alpha", listOf(peer))
        shadowOf(Looper.getMainLooper()).idle()
        val first = notifications.activeNotifications.single().notification
        assertEquals(VmPrompts.DEBUG_CHANNEL, first.channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, notifications.getNotificationChannel(first.channelId).importance)
        for (channel in listOf(VmPrompts.DEBUG_CHANNEL, VmPrompts.AUDIT_CHANNEL)) {
            val settings = VmPrompts.channelSettings(context, channel)
            assertEquals(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, settings.action)
            assertEquals(context.packageName, settings.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE))
            assertEquals(channel, settings.getStringExtra(android.provider.Settings.EXTRA_CHANNEL_ID))
        }
        assertEquals(2, first.actions.size)
        assertNotNull(first.contentIntent)
        center.resumed("home")
        assertEquals(0, notifications.activeNotifications.size)
        val gate = RomGate(BootEvent.ShowUpdate, "更新", "新版本", "查看", "稍后")
        center.boot("window", "vm", "Alpha", gate, true)
        val actions = notifications.activeNotifications.single().notification.actions
        val intent = shadowOf(actions.last().actionIntent).savedIntent
        assertNull(center.gateDecision(android.content.Intent(intent), "other"))
        assertEquals(gate to true, center.gateDecision(android.content.Intent(intent), "vm"))
        assertNull(center.gateDecision(intent, "vm"))
        center.resumed("window")
        center.focused("window")
        assertEquals(0, notifications.activeNotifications.size)
        assertNull(center.delivery.value.request)
        center.boot("window", "vm", "Alpha", null, false)
        assertEquals(peer, center.delivery.value.request?.peer)
        center.paused("window")
        center.paused("home")
        assertEquals(0, notifications.activeNotifications.size)
        center.resumed("vm2")
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
        assertEquals(0, notifications.activeNotifications.size)
        center.paused("vm2")
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
        assertEquals(1, notifications.activeNotifications.size)
        center.peers("vm", "Alpha", emptyList())
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(center.delivery.value.request)
    }

    @Test fun rememberedComputersBelongToOneInstanceAndCanBeRevoked() {
        val first = device("Personal")
        val second = device("Other")
        registry.setAdbKey(first.id, "fingerprint", "public")
        assertTrue(registry.adbKeys(second.id).isEmpty())
        registry.setAdbKey(second.id, "fingerprint", "public")
        registry.setAdbKey(first.id, "fingerprint", null)
        assertTrue(registry.adbKeys(first.id).isEmpty())
        assertEquals("public", registry.adbKeys(second.id)["fingerprint"])
        registry.delete(second.id)
        assertTrue(registry.adbKeys(second.id).isEmpty())
    }

    @Test fun computerGroupsUseTheFingerprintOnceAcrossAddressAndTransportChanges() {
        val a = AdbComputer("a", "", AdbPermission.ASK, "desktop")
        val b = AdbComputer("b", "", AdbPermission.ALWAYS, alias = "家里")
        val c = AdbComputer("c", "", AdbPermission.DENY)
        val d = AdbComputer("d", "", AdbPermission.ASK)
        val state = AdbState(loaded = true, computers = listOf(a, b, c, d))
        val waiting = ComputerList(state.copy(waitingFor = "a"))
        assertTrue(waiting.rows.getValue("a").busy)
        val pending = AdbPeer("session/1", "192.168.1.2:40100", "a", false)
        val request = ComputerList(state.copy(peers = listOf(pending)))
        assertEquals(ComputerGroup.AVAILABLE, request.rows.getValue("a").group)
        val online = pending.copy(online = true, id = "other/2", address = "192.168.1.3:40110")
        val list = ComputerList(state.copy(peers = listOf(online, online.copy(id = "other/3"))))
        assertEquals(listOf("a", "b", "d", "c"), list.sections.flatMap { it.second }.map { it.fingerprint })
        assertEquals(ComputerGroup.ACTIVE, list.rows.getValue("a").group)
        assertEquals("家里", list.rows.getValue("b").name)
        assertEquals(ComputerGroup.TRUSTED, list.rows.getValue("b").group)
        assertEquals(ComputerGroup.BLOCKED, list.rows.getValue("c").group)
        assertEquals("desktop", list.rows.getValue("a").name)
        assertEquals("PC-01", AdbComputer.displayName("user@PC-01\n\u202e"))
        assertEquals("", AdbComputer.displayName("unknown@unknown"))
        assertNotEquals(AdbDiscovery.command("vm-a", "192.168.1.1", "a"),
            AdbDiscovery.command("vm-b", "192.168.1.1", "a"))
    }

    @Test fun savedComputerPolicyIsIndependentOfConnectionHistoryAndOtherInstances() {
        val first = device("Work")
        val second = device("Study")
        val pc = AdbComputer("fingerprint", "key", AdbPermission.DENY, "host")
        registry.saveAdbComputer(first.id, pc.fingerprint, pc)
        registry.saveAdbComputer(second.id, pc.fingerprint, pc.copy(permission = AdbPermission.ALWAYS))
        assertTrue(registry.adbKeys(first.id).isEmpty())
        assertEquals(AdbPermission.DENY, registry.adbComputers(first.id).single().permission)
        val ask = pc.copy(alias = "办公室", permission = AdbPermission.ASK)
        registry.saveAdbComputer(first.id, pc.fingerprint, ask)
        assertEquals(ask, registry.adbComputers(first.id).single())
        assertTrue(registry.adbKeys(first.id).isEmpty())
        registry.delete(first.id)
        assertTrue(registry.adbComputers(first.id).isEmpty())
        assertEquals("key", registry.adbKeys(second.id)[pc.fingerprint])
    }

    @Test fun editingComputerAliasPreservesHostPolicyAndOtherInstances() = runBlocking {
        val first = device("Alias A")
        val second = device("Alias B")
        val pc = AdbComputer("fingerprint", "key", AdbPermission.ALWAYS, "workstation",
            address = "192.168.1.2:40961", lastConnected = 1234)
        for (vm in listOf(first, second)) registry.saveAdbComputer(vm.id, pc.fingerprint, pc)
        val service = NetworkAdb.get(context)
        val slot = service.slot(first.id)
        try {
            slot.refresh()
            eventually({ slot.state.value.toString() }) { slot.state.value.loaded }
            val alias = "工作机@家 🐾"
            assertNull(slot.rename(pc.fingerprint, "  $alias  "))
            val saved = pc.copy(alias = alias)
            assertEquals(saved, registry.adbComputers(first.id).single())
            assertEquals(alias, ComputerList(slot.state.value).rows.getValue(pc.fingerprint).name)
            assertEquals(pc, registry.adbComputers(second.id).single())
            for (bad in listOf("a\nb", "a\u202eb", "猫".repeat(65))) {
                assertNotNull(slot.rename(pc.fingerprint, bad))
                assertEquals(saved, registry.adbComputers(first.id).single())
                assertNull(slot.state.value.failed)
            }
            assertNull(slot.rename(pc.fingerprint, "🐾".repeat(64)))
            assertEquals("🐾".repeat(64), registry.adbComputers(first.id).single().alias)
            assertNull(slot.rename(pc.fingerprint, "   "))
            assertEquals(pc, registry.adbComputers(first.id).single())
            assertEquals(pc.host, slot.state.value.computers.single().name)
            assertNotNull(slot.rename("missing", "新备注"))
            assertEquals(listOf(pc), registry.adbComputers(first.id))
        } finally {
            service.forget(first.id)
        }
    }

    @Test fun portSuggestionsAndTypingRemainDraftsUntilLeaving() {
        val vm = device("Panel")
        val scope = CoroutineScope(Dispatchers.Default)
        val initial = AdbConfig(true, false, false, 17650, 17650)
        registry.saveAdbConfig(vm.id, initial)
        val model = NetworkAdbViewModel(context, vm.id, scope)
        try {
            eventually({ model.connection.value.toString() }) { model.connection.value.loaded }
            model.allocate()
            eventually({ "no suggestion" }) { model.snapshot.text != null }
            val suggestion = model.snapshot.text
            model.allocate()
            eventually({ "unchanged suggestion" }) { model.snapshot.text != suggestion }
            assertEquals(initial, registry.adbConfig(vm.id))
            model.edit("24000")
            model.step(1)
            model.scope(true)
            Thread.sleep(700)
            assertEquals(initial, registry.adbConfig(vm.id))
            model.leave()
            eventually({ model.connection.value.toString() }) { registry.adbConfig(vm.id).port == 24001 }
            assertTrue(registry.adbConfig(vm.id).lan)
            model.edit("666来了")
            model.leave()
            eventually({ model.connection.value.toString() }) { registry.adbConfig(vm.id).port == 17650 }
        } finally {
            scope.cancel()
            NetworkAdb.get(context).forget(vm.id)
        }
    }

    @Test fun settingsAndBadgeAreInstanceScoped() {
        val live = VmRuntime(state = "RUNNING")
        assertTrue(VmSettingDispatcher.transfer.available(live))
        assertFalse(VmSettingDispatcher.transfer.available(live.copy(recovery = true)))
        assertFalse(VmSettingDispatcher.backup.available(live))
        assertTrue(VmSettingDispatcher.backup.available(VmRuntime()))
        assertTrue(VmSettingDispatcher.networkAdb.available(live.copy(stopping = true)))
        assertEquals(SettingEffect.Restart, GuestSettings.resolution.policy.effect)
        assertEquals(SettingEffect.NextBoot, GuestSettings.recovery.policy.effect)
        val vm = device("Task")
        val store = RecordStore.get(context)
        val task = checkNotNull(RecordCollector.beginHostOperation(context, vm.id, vm.name, vm.romId,
            RecordKind.NETWORK_ADB, force = true))
        assertEquals(1, store.runningCount(vm.id))
        assertEquals(0, store.runningCount(device("Other").id))
        RecordCollector.finishHostOperation(context, task, RecordStatus.SUCCESS, "监听成功")
        assertEquals(0, store.runningCount(vm.id))
    }

    @Test fun simultaneousAllocationAndInvalidDraftCannotStealPorts() {
        val first = device("Alpha")
        val second = device("Beta")
        val network = NetworkAdb.get(context)
        val a = network.slot(first.id)
        val b = network.slot(second.id)
        try {
            a.change { it.copy(enabled = true) }
            b.change { it.copy(enabled = true) }
            eventually({ "${a.state.value} ${b.state.value}" }) {
                a.state.value.config.enabled && b.state.value.config.enabled
            }
            val firstPort = checkNotNull(a.state.value.config.port)
            val secondPort = checkNotNull(b.state.value.config.port)
            assertNotEquals(firstPort, secondPort)
            b.change { it.copy(automatic = false, port = firstPort) }
            eventually({ b.state.value.toString() }) { b.state.value.failed == AdbPorts.DUPLICATE }
            b.finishEdit(AdbDraft(firstPort.toString(), automatic = false))
            eventually({ b.state.value.toString() }) { !b.state.value.config.enabled }
            assertEquals(secondPort, registry.adbConfig(second.id).port)
            assertEquals(firstPort, registry.adbConfig(first.id).port)
            assertTrue(registry.adbConfig(first.id).enabled)
        } finally {
            network.forget(first.id)
            network.forget(second.id)
        }
    }

    @Test fun notificationAndForegroundResolveOnlyTheirOwnLiveTransport() {
        assumeTrue(System.getenv("VERSEBOX_TEST_ADBD") != null)
        val adb = requireNotNull(System.getenv("VERSEBOX_TEST_ADB"))
        val vm = device("Approval")
        val port = ServerSocket(0).use { it.localPort }
        val serial = "127.0.0.1:$port"
        registry.saveAdbConfig(vm.id, AdbConfig(true, false, false, port))
        shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val notifications = checkNotNull(context.getSystemService(NotificationManager::class.java))
        val main = shadowOf(Looper.getMainLooper())
        val service = NetworkAdb.get(context)
        val slot = service.slot(vm.id)
        val center = VmPrompts.get(context)
        val scope = CoroutineScope(Dispatchers.Default)
        fun await(condition: (AdbState) -> Boolean) = eventually({ slot.state.value.toString() }) {
            main.idle()
            condition(slot.state.value)
        }
        fun sdk(operation: String) {
            val process = ProcessBuilder(adb, operation, serial).redirectErrorStream(true).start()
            if (!process.waitFor(12, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("SDK $operation timed out")
            }
            if (operation == "disconnect") eventually({ "SDK still lists $serial" }) {
                val devices = ProcessBuilder(adb, "devices").start()
                devices.waitFor(5, TimeUnit.SECONDS) && devices.exitValue() == 0 &&
                    devices.inputStream.bufferedReader().readLines().none { it.substringBefore('\t') == serial }
            }
        }
        try {
            slot.attach(AdbSession(Any(), vm, null, false, { true }, ::daemonProcess))
            await { it.endpoint == serial }
            if (System.getenv("VERSEBOX_TEST_WSL") != null) Thread.sleep(600)
            sdk("connect")
            await { notifications.activeNotifications.isNotEmpty() }
            val notification = notifications.activeNotifications.single().notification
            val allow = notification.actions.last().actionIntent
            allow.send()
            await { it.peers.singleOrNull()?.online == true && notifications.activeNotifications.isEmpty() }
            assertTrue(registry.adbKeys(vm.id).isEmpty())
            val live = slot.state.value.peers.single()
            val saved = registry.adbComputers(vm.id).single()
            assertEquals(AdbPermission.ASK, saved.permission)
            assertTrue(saved.lastConnected > 0)
            assertEquals(live.address, saved.address)
            val panel = NetworkAdbViewModel(context, vm.id, scope)
            panel.allocate()
            await { panel.snapshot.text != null }
            panel.edit("666来了")
            panel.leave()
            assertEquals(live, slot.state.value.peers.single())
            sdk("disconnect")
            await { it.peers.isEmpty() }
            sdk("connect")
            await { notifications.activeNotifications.isNotEmpty() }
            allow.send()
            main.idle()
            center.resumed("home")
            val request = checkNotNull(center.delivery.value.request)
            assertNotEquals(live.id, request.peer.id)
            assertEquals(0, notifications.activeNotifications.size)
            center.decide(request.peer.id, "home", true, remember = true)
            await { it.peers.singleOrNull()?.online == true && it.trusted.size == 1 }
            sdk("disconnect")
            await { it.peers.isEmpty() }
            sdk("connect")
            await { state -> state.peers.singleOrNull()?.let { it.online && it.automatic } == true &&
                notifications.activeNotifications.any { it.notification.channelId == VmPrompts.AUDIT_CHANNEL } }
            assertNull(center.delivery.value.request)
            notifications.cancelAll()
            slot.revoke(request.peer.fingerprint)
            await { it.trusted.isEmpty() && it.peers.isEmpty() }
            sdk("disconnect")
            sdk("connect")
            await { center.delivery.value.request != null }
            center.decide(checkNotNull(center.delivery.value.request).peer.id, "home", false)
            await { it.peers.isEmpty() && it.computers.singleOrNull()?.permission == AdbPermission.DENY }
            sdk("disconnect")
            service.forget(vm.id)
            awaitProxyRelease(port)
            val again = service.slot(vm.id)
            again.attach(AdbSession(Any(), vm, null, false, { true }, ::daemonProcess))
            eventually({ again.state.value.toString() }) { again.state.value.endpoint == serial }
            if (System.getenv("VERSEBOX_TEST_WSL") != null) Thread.sleep(600)
            sdk("connect")
            await {
                me.kanadex.geometryos.audit.android.AuditBootstrap.auditLogTail(context, 8192)
                    .contains("已拦截拒绝列表")
            }
            assertTrue(again.state.value.peers.isEmpty())
            assertNull(center.delivery.value.request)
            assertTrue(notifications.activeNotifications.isEmpty())
            sdk("disconnect")
            again.permission(saved.fingerprint, AdbPermission.ASK)
            await { again.state.value.computers.singleOrNull()?.permission == AdbPermission.ASK }
            sdk("connect")
            await { center.delivery.value.request?.peer?.fingerprint == saved.fingerprint }
            again.permission(saved.fingerprint, null)
            await { again.state.value.computers.isEmpty() && center.delivery.value.request == null }
        } finally {
            scope.cancel()
            center.removed("home")
            service.forget(vm.id)
            sdk("disconnect")
        }
    }

    @Test fun bootAndLiveChangesRetainThePreviousSuccessfulListener() {
        assumeTrue(System.getenv("VERSEBOX_TEST_ADBD") != null)
        val vm = device("Boot")
        val service = NetworkAdb.get(context)
        ServerSocket(0).use { occupied ->
            val config = AdbConfig(true, false, false, occupied.localPort)
            registry.saveAdbConfig(vm.id, config)
            val slot = service.slot(vm.id)
            val session = AdbSession(Any(), vm, null, false, { true }, ::daemonProcess)
            fun awaitState(condition: (AdbState) -> Boolean) =
                eventually({ slot.state.value.toString() }) { condition(slot.state.value) }
            try {
                slot.attach(AdbSession(Any(), vm, null, true, { true }) { _, _ -> error("Recovery") })
                awaitState { it.recovery }
                assertNull(slot.state.value.endpoint)
                slot.attach(session)
                awaitState { it.failed == AdbPorts.OCCUPIED }
                assertNull(slot.state.value.endpoint)
                assertEquals(config, registry.adbConfig(vm.id))
                slot.change { it.copy(automatic = true) }
                awaitState { it.endpoint != null }
                val stable = slot.state.value
                assertNotNull(stable.notice)
                assertNotEquals(occupied.localPort, stable.config.port)
                assertEquals(stable.config.port, stable.config.lastPort)
                slot.change { config }
                awaitState { it.failed == AdbPorts.OCCUPIED }
                assertEquals(stable.endpoint, slot.state.value.endpoint)
                assertEquals(stable.config, registry.adbConfig(vm.id))
                slot.detach(session.owner)
                assertNull(slot.state.value.endpoint)
                awaitProxyRelease(checkNotNull(stable.config.port))
                slot.attach(session)
                awaitState { it.endpoint == stable.endpoint }
                slot.change { it.copy(enabled = false) }
                awaitState { !it.config.enabled && it.endpoint == null }
            } finally {
                service.forget(vm.id)
            }
        }
    }
}

/*
 * 只连接夹具的回环地址。公钥指纹必须与发起连接的 SDK 客户端一致。
 * 在确认前禁止命令，确认后由 AOSP 的 shell 和 sync 服务完成往返。
 */
class NetworkAdbProtocolTest {
    private fun checkForwarding(command: (List<String>) -> String) {
        val socket = "localabstract:versebox-test-${UUID.randomUUID()}"
        val local = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, local).use { listener ->
            listener.soTimeout = 5000
            command(listOf("reverse", "--no-rebind", socket, "tcp:${listener.localPort}"))
            try {
                assertTrue(command(listOf("reverse", "--list")).contains(socket))
                val port = command(listOf("forward", "tcp:0", socket)).toInt()
                try {
                    // SDK forward → guest abstract socket → SDK reverse → loopback.
                    Socket(local, port).use { sender ->
                        sender.soTimeout = 5000
                        val payload = ByteArray(8193) { (it * 31).toByte() }
                        sender.getOutputStream().write(payload)
                        listener.accept().use { receiver ->
                            receiver.soTimeout = 5000
                            assertArrayEquals(payload, receiver.getInputStream().readNBytes(payload.size))
                            receiver.getOutputStream().write(payload)
                            assertArrayEquals(payload, sender.getInputStream().readNBytes(payload.size))
                        }
                    }
                } finally {
                    command(listOf("forward", "--remove", "tcp:$port"))
                }
            } finally {
                command(listOf("reverse", "--remove", socket))
            }
            assertFalse(command(listOf("reverse", "--list")).contains(socket))
        }
    }

    @Test fun sdkClientAuthorizesTransfersAndDisconnects() {
        assumeTrue(System.getenv("VERSEBOX_TEST_ADBD") != null)
        val adb = requireNotNull(System.getenv("VERSEBOX_TEST_ADB"))
        val port = ServerSocket(0).use { it.localPort }
        val peers = AtomicReference<List<AdbPeer>>(emptyList())
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val trusted = java.util.concurrent.ConcurrentHashMap<String, String>()
        val server = AdbDaemon(daemonProcess("127.0.0.1", port), "127.0.0.1", port,
            { _, clients, event -> peers.set(clients); events.add(event) }, { _, error -> events.add(error) }) { trusted.toMap() }
        val serial = server.endpoint
        fun start(vararg args: String) = ProcessBuilder(listOf(adb) + args).redirectErrorStream(true).start()
        fun output(process: Process): String {
            if (!process.waitFor(12, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("adb timed out $events")
            }
            return process.inputStream.bufferedReader().readText().trim()
        }
        fun command(vararg args: String): String = output(start("-s", serial, *args))
        fun reconnect(expectOnline: Boolean) {
            val disconnect = output(start("disconnect", serial))
            // 服务端关闭套接字与 SDK 移除旧 transport 是两个异步事件。
            eventually({ "disconnect=$disconnect, transport still present, $events" }) {
                val devices = start("devices")
                val listing = output(devices)
                assertEquals(listing, 0, devices.exitValue())
                peers.get().isEmpty() && listing.lineSequence().none { it.substringBefore('\t') == serial }
            }
            val result = output(start("connect", serial))
            eventually({ "connect=$result, $events" }) {
                peers.get().singleOrNull()?.online == expectOnline
            }
        }
        server.use {
            server.awaitReady()
            Thread.sleep(600)
            val connect = start("connect", serial)
            val host = File.createTempFile("versebox-adb", ".bin")
            val folder = "/tmp/versebox-${UUID.randomUUID()}"
            val remote = "$folder/.studio/agent.jar"
            try {
                eventually({ output(connect) + events }) { peers.get().isNotEmpty() }
                val client = peers.get().single()
                assertFalse(client.online)
                val key = File(System.getProperty("user.home"), ".android/adbkey.pub").readText().substringBefore(' ')
                val digest = MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(key))
                    .joinToString(":") { "%02x".format(it) }
                assertEquals(digest, client.fingerprint)
                assertNotEquals("ready", command("shell", "echo ready"))
                server.decide(client.id, true) { fingerprint, value -> trusted[fingerprint] = value }
                eventually({ events.toString() }) { peers.get().singleOrNull()?.online == true }
                output(connect)
                assertEquals("ready", command("shell", "echo ready"))
                val shell = start("-s", serial, "shell", "echo out; echo err >&2; exit 37")
                assertEquals(setOf("out", "err"), output(shell).lines().toSet())
                assertEquals(37, shell.exitValue())
                assertEquals("PNG", command("exec-out", "printf diagnostic >&2; printf PNG"))
                try {
                    val bytes = ByteArray(131073) { it.toByte() }
                    host.writeBytes(bytes)
                    command("push", host.absolutePath, remote)
                    host.writeBytes(ByteArray(0))
                    command("pull", remote, host.absolutePath)
                    assertArrayEquals(bytes, host.readBytes())
                    host.writeText("replacement")
                    command("push", host.absolutePath, remote)
                    assertEquals("replacement", command("exec-out", "cat $remote"))
                    val failed = start("-s", serial, "push", host.absolutePath, "$remote/child")
                    assertNotEquals(output(failed), 0, failed.exitValue())
                } finally {
                    command("shell", "rm -f $remote && rmdir $folder/.studio $folder")
                }
                checkForwarding { command(*it.toTypedArray()) }
                assertEquals(key, trusted[digest])
                reconnect(expectOnline = true)
                assertEquals("trusted", command("shell", "echo trusted"))
                val next = peers.get().single()
                assertNotEquals(client.id, next.id)
                server.decide(client.id, false)
                assertTrue(peers.get().single().online)
                trusted.clear()
                server.revoke(digest)
                eventually({ events.toString() }) { peers.get().none { it.id == next.id } }
                reconnect(expectOnline = false)
                assertNotEquals("trusted", command("shell", "echo trusted"))
                server.decide(peers.get().single().id, false)
                eventually({ events.toString() }) { peers.get().isEmpty() }
            } finally {
                host.delete()
                if (connect.isAlive) connect.destroyForcibly()
                output(start("disconnect", serial))
            }
        }
    }
}
