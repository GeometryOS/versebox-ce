// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.prompts

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.a10vm.core.ApplicationSingleton
import io.a10vm.runtime.VmService
import io.a10vm.ui.FullscreenActivity
import io.a10vm.ui.MainActivity
import io.a10vm.ui.boot.RomGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kanadex.geometryos.network.AdbPeer
import me.kanadex.geometryos.network.NetworkAdb
import me.kanadex.versebox.R

/*
 * 进程只维护窗口令牌和待办数据，不持有 Activity。窗口切换只改变投递位置，
 * 请求在对应传输消失或用户决定后移出队列。启动提示始终归原虚拟机窗口所有。
 */
internal data class DebugRequest(val vmId: String, val name: String, val peer: AdbPeer) {
    val title get() = "允许网络 ADB 调试？"
    val body get() = "$name\n${peer.name}（${peer.address}）\n\n计算机密钥指纹（SHA-256）\n${peer.fingerprint}"
}

internal data class Delivery(
    val owner: String? = null,
    val request: DebugRequest? = null,
    val waiting: Int = 0,
)

internal class PromptQueue {
    private val windows = linkedSetOf<String>()
    private val blocked = mutableSetOf<String>()
    private val pending = linkedMapOf<String, DebugRequest>()
    private val answering = mutableSetOf<String>()
    private val deferred = mutableSetOf<String>()
    private var focused: String? = null

    fun resume(token: String) { windows.add(token) }

    fun focus(token: String) {
        if (token !in windows) return
        windows.remove(token)
        windows.add(token)
        focused = token
    }

    fun pause(token: String) {
        windows.remove(token)
        if (focused == token) focused = null
    }

    fun block(token: String, active: Boolean) {
        if (active) blocked.add(token) else blocked.remove(token)
    }

    fun active(token: String) = token in windows

    fun update(vmId: String, name: String, peers: List<AdbPeer>) {
        val requests = peers.filter { it.pending }.associateBy { it.id }
        pending.entries.removeAll { (key, request) ->
            request.vmId == vmId && key !in requests
        }
        answering.retainAll(pending.keys)
        deferred.retainAll(pending.keys)
        requests.forEach { (key, peer) -> pending[key] = DebugRequest(vmId, name, peer) }
    }

    fun delivery(): Delivery {
        val owner = focused ?: windows.lastOrNull()
        val first = pending.values.firstOrNull { it.peer.id !in answering && it.peer.id !in deferred }
        return Delivery(owner, first.takeUnless { owner in blocked }, pending.size - answering.size)
    }

    fun claim(id: String, owner: String?): DebugRequest? {
        val delivery = delivery()
        if (delivery.owner != owner || delivery.request?.peer?.id != id || !answering.add(id)) return null
        return delivery.request
    }

    fun release(id: String) { answering.remove(id) }

    fun defer(id: String, owner: String) {
        val current = delivery()
        if (current.owner == owner && current.request?.peer?.id == id) deferred.add(id)
    }

    fun reopen(id: String) { deferred.remove(id) }
    fun background() { deferred.clear() }
}

internal class VmPrompts private constructor(private val context: Context) {
    companion object {
        private val singleton = ApplicationSingleton { VmPrompts(it) }
        fun get(context: Context) = singleton.of(context)
        private const val CHANNEL = "vm-decisions"
        const val DEBUG_CHANNEL = "vm-adb-approval"
        const val AUDIT_CHANNEL = "vm-audit-events"

        fun channelSettings(context: Context, channel: String) =
            Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, channel)
        private const val GATE_TOKEN = "bootGateToken"
        private const val RESPONSE = "promptResponse"
        private const val NOTIFICATION = 51
    }

    private data class Gate(val vmId: String, val name: String, val prompt: RomGate)
    private val gates = mutableMapOf<String, Gate>()
    private val queue = PromptQueue()
    private val handler = Handler(Looper.getMainLooper())
    private val mutable = MutableStateFlow(Delivery())
    val delivery = mutable.asStateFlow()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val posted = mutableMapOf<String, String>()
    private var nextRequestCode = 5000
    private val switching = mutableSetOf<String>()

    init {
        runCatching {
            manager?.createNotificationChannel(NotificationChannel(
                CHANNEL, "虚拟机确认请求", NotificationManager.IMPORTANCE_HIGH,
            ).apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
            manager?.createNotificationChannel(NotificationChannel(
                DEBUG_CHANNEL, "网络 ADB 授权请求", NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                enableVibration(true)
            })
            manager?.createNotificationChannel(NotificationChannel(
                AUDIT_CHANNEL, "虚拟机审计提醒", NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
            // 应用进程重建后，旧通知所引用的传输和启动协程均已失效。
            manager?.activeNotifications?.filter { it.notification.channelId in setOf(CHANNEL, DEBUG_CHANNEL) }
                ?.forEach { manager.cancel(it.tag, it.id) }
        }.onFailure { Log.w("VmPrompts", "通知渠道不可用", it) }
    }

    fun peers(vmId: String, name: String, clients: List<AdbPeer>) {
        handler.post {
            queue.update(vmId, name, clients)
            publish()
        }
    }

    fun audit(vmId: String, name: String, kind: String, title: String, detail: String, recordId: Long?) {
        handler.post {
            if (!canNotify()) return@post
            val open = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                if (recordId != null && recordId > 0) {
                    putExtra(MainActivity.EXTRA_FOCUS_RECORD, recordId)
                    putExtra(MainActivity.EXTRA_FOCUS_RECORD_VM, vmId)
                }
            }
            runCatching {
                val notice = notification("$name  $title", detail, activity(open), AUDIT_CHANNEL)
                    .setAutoCancel(true).build()
                manager?.notify("audit/$vmId/$kind", NOTIFICATION, notice)
            }.onFailure { Log.w("VmPrompts", "无法发送审计通知", it) }
        }
    }

    fun resumed(token: String) {
        switching.remove(token)
        queue.resume(token)
        publish()
    }

    fun focused(token: String) {
        queue.focus(token)
        publish()
    }

    fun paused(token: String) {
        if (queue.active(token) && switching.add(token)) {
            // 两个 Activity 交接期间可能短暂地都没有恢复，避免同一请求先响铃再撤回。
            handler.postDelayed({
                if (switching.remove(token)) {
                    if (switching.isEmpty() && queue.delivery().owner == null) queue.background()
                    publish()
                }
            }, 300)
        }
        queue.pause(token)
        publish()
    }

    fun removed(token: String) {
        gates.remove(token)
        queue.block(token, false)
        paused(token)
    }

    fun boot(token: String, vmId: String, name: String, gate: RomGate?, blocking: Boolean) {
        queue.block(token, blocking)
        if (gate == null) gates.remove(token) else gates[token] = Gate(vmId, name, gate)
        publish()
    }

    fun gateDecision(intent: Intent, vmId: String): Pair<RomGate, Boolean>? {
        val key = intent.getStringExtra(GATE_TOKEN) ?: return null
        val window = gates.entries.firstOrNull { it.value.vmId == vmId && it.value.prompt.token == key }
            ?: return null
        if (!intent.hasExtra(RESPONSE) || window.value.prompt.permissions.isNotEmpty()) return null
        val gate = gates.remove(window.key) ?: return null
        publish()
        return gate.prompt to intent.getBooleanExtra(RESPONSE, false)
    }

    fun decide(id: String, owner: String?, allow: Boolean, remember: Boolean = false) {
        val request = queue.claim(id, owner) ?: return
        publish()
        NetworkAdb.get(context).slot(request.vmId).decide(request.peer, allow, remember) {
            handler.post {
                queue.release(id)
                publish()
            }
        }
    }

    fun defer(id: String, owner: String) {
        queue.defer(id, owner)
        publish()
    }

    fun reopen(id: String) {
        queue.reopen(id)
        publish()
    }

    fun notificationAction(intent: Intent) {
        val uri = intent.data ?: return
        if (uri.scheme != "versebox" || uri.authority != "adb-decision" || uri.pathSegments.size != 2) return
        val (id, operation) = uri.pathSegments
        if (operation != "allow" && operation != "deny") return
        if (operation == "allow" && context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) return
        decide(id, null, operation == "allow")
    }

    private fun publish() {
        val current = queue.delivery()
        mutable.value = current
        val desired = mutableSetOf<String>()
        if (current.owner == null && switching.isEmpty()) current.request?.let { request ->
            val tag = "adb-approval/${request.peer.id}"
            desired.add(tag)
            show(tag, request.peer.id + "/" + current.waiting) {
                val open = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                val title = if (current.waiting == 1) request.title else "${request.title}（${current.waiting}）"
                notification(title, request.body, activity(open), DEBUG_CHANNEL)
                    .setTimeoutAfter(90_000L)
                    .addAction(button("拒绝", decision(request, "deny")))
                    .addAction(button("允许一次", decision(request, "allow")))
                    .build()
            }
        }
        for ((token, gate) in gates) {
            if (queue.active(token) || token in switching) continue
            val tag = "rom-gate-${gate.vmId}"
            desired.add(tag)
            val prompt = gate.prompt
            show(tag, prompt.token) {
                val open = Intent(context, FullscreenActivity::class.java).apply {
                    data = Uri.Builder().scheme("versebox").authority("vm").appendPath(gate.vmId).build()
                    putExtra(VmService.EXTRA_INSTANCE, gate.vmId)
                    flags = Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                fun response(confirmed: Boolean) = activity(Intent(open).putExtra(GATE_TOKEN, prompt.token)
                    .putExtra(RESPONSE, confirmed))
                val builder = notification(gate.name, prompt.title + "\n" + prompt.message, activity(open))
                if (prompt.permissions.isEmpty()) {
                    prompt.dismissText?.let { builder.addAction(button(it, response(false))) }
                    builder.addAction(button(prompt.confirmText, response(true)))
                }
                builder.build()
            }
        }
        for (tag in posted.keys.toList()) {
            if (tag in desired) continue
            runCatching { manager?.cancel(tag, NOTIFICATION) }
            posted.remove(tag)
        }
    }

    private fun canNotify() = (Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        manager?.areNotificationsEnabled() == true

    private fun show(tag: String, identity: String, build: () -> Notification) {
        if (posted[tag] == identity || manager == null) return
        runCatching {
            if (!canNotify()) return
            manager.notify(tag, NOTIFICATION, build())
            posted[tag] = identity
        }.onFailure { Log.w("VmPrompts", "无法发送确认通知", it) }
    }

    private fun activity(intent: Intent): PendingIntent = PendingIntent.getActivity(
        context, nextRequestCode++, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun decision(request: DebugRequest, operation: String): PendingIntent {
        val intent = Intent(context, PromptReceiver::class.java).apply {
            data = Uri.Builder().scheme("versebox").authority("adb-decision")
                .appendPath(request.peer.id).appendPath(operation).build()
        }
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun button(label: String, intent: PendingIntent): Notification.Action =
        Notification.Action.Builder(null, label, intent).apply {
            if (Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true)
        }.build()

    private fun notification(title: String, text: String, open: PendingIntent, channel: String = CHANNEL): Notification.Builder =
        Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_launcher_foreground_monochrome)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setContentTitle(title)
            .setContentText(text.lineSequence().first())
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
}

class PromptReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        VmPrompts.get(context).notificationAction(intent)
    }
}
