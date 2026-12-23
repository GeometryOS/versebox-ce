// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.network

import android.content.Context
import io.a10vm.records.RecordStore
import me.kanadex.geometryos.prompts.VmPrompts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/*
 * 编辑缓冲区只跟随当前页面。实例服务串行校验并提交，切换地址和开关时
 * 不能把输入框里尚未完成的端口误当作已经监听的地址。
 */
internal data class AdbDraft(
    val text: String? = null,
    val automatic: Boolean? = null,
    val lan: Boolean? = null,
) : java.io.Serializable {
    fun resolve(config: AdbConfig): AdbConfig? {
        val port = if (text == null) config.port else AdbPorts.parse(text) ?: return null
        return config.copy(port = port, automatic = automatic ?: config.automatic, lan = lan ?: config.lan)
    }
}

internal enum class ComputerGroup(val title: String) {
    ACTIVE("已连接"), TRUSTED("已保存（始终允许）"), SAVED("已保存（每次询问）"),
    AVAILABLE("可用设备"), BLOCKED("已拒绝"),
}

internal data class ComputerRow(
    val fingerprint: String,
    val saved: AdbComputer?,
    val connections: List<AdbPeer>,
    val requested: Boolean,
) {
    val live = connections.firstOrNull { it.online }
    val pending = connections.firstOrNull { it.pending }
    val busy = live == null && (requested || connections.any { it.connecting })
    val name = saved?.name ?: connections.first().name
    val permission = saved?.permission
    val address = (live ?: connections.firstOrNull())?.address ?: saved?.address.orEmpty()
    val group = when {
        live != null || busy && pending == null -> ComputerGroup.ACTIVE
        pending != null -> ComputerGroup.AVAILABLE
        permission == AdbPermission.DENY -> ComputerGroup.BLOCKED
        permission == AdbPermission.ALWAYS -> ComputerGroup.TRUSTED
        else -> ComputerGroup.SAVED
    }
    val status = when {
        live != null && connections.count { it.online } > 1 -> "已连接（${connections.count { it.online }} 个会话）"
        live != null && permission == AdbPermission.ALWAYS -> "已连接，始终允许"
        live != null -> "已连接，本次允许"
        pending != null -> "等待授权"
        requested -> "等待电脑发起连接"
        busy -> "正在连接…"
        permission == AdbPermission.DENY -> "已阻止此计算机"
        permission == AdbPermission.ALWAYS -> "始终允许"
        else -> "每次询问"
    }
    val lastConnection get() = saved?.lastConnected?.takeIf { it > 0 }?.let {
        java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
            .format(java.util.Date(it))
    }
}

internal class ComputerList(state: AdbState) {
    private val saved = state.computers.associateBy { it.fingerprint }
    private val sessions = state.peers.groupBy { it.fingerprint }
    val rows = (saved.keys + sessions.keys).associateWith { fingerprint ->
        ComputerRow(fingerprint, saved[fingerprint], sessions[fingerprint].orEmpty(), fingerprint == state.waitingFor)
    }
    private val grouped = rows.values.groupBy { it.group }
    val sections = ComputerGroup.entries.mapNotNull { group ->
        val members = grouped[group].orEmpty()
        if (members.isEmpty() && group != ComputerGroup.AVAILABLE) null else group to members
    }
    val listening = state.endpoint != null
    val waiting = state.waitingFor != null
    val error = state.computerError ?: state.discoveryError
    val empty = if (listening) "暂无连接请求" else "未在监听"
}

internal data class AdbPanel(
    val connection: AdbState,
    val draft: String? = null,
    private val automatic: Boolean? = null,
    private val lan: Boolean? = null,
    private val taken: Boolean = false,
    val allocationFailure: String? = null,
) {
    val port = draft ?: connection.config.port?.toString().orEmpty()
    private val number = AdbPorts.parse(port)
    val problem = if (taken) AdbPorts.DUPLICATE else draft?.let(AdbPorts::problem)
    val invalid = problem != null
    val failure = allocationFailure ?: connection.failed
    val canDecrease = !invalid && number != null && number > AdbPorts.FIRST
    val canIncrease = !invalid && number != null && number < AdbPorts.LAST
    val canToggle = !connection.busy && (connection.config.enabled || !invalid)
    val command = connection.endpoint?.let { "adb connect $it" }
    val mode = if (automatic ?: connection.config.automatic) 0 else 1
    val scopeIndex = if (lan ?: connection.config.lan) 1 else 0
    val address = connection.ip ?: "无可用局域网地址"
    val computers = ComputerList(connection)

    companion object {
        val modes = listOf("自动", "手动")
        val scopes = listOf("仅本机", "局域网")
        const val LAN_WARNING = "局域网内的设备可申请调试本实例。传统 ADB 连接不加密，请只在可信网络使用，并核对密钥指纹。"
    }
}

internal class NetworkAdbViewModel(
    context: Context, private val id: String, private val scope: CoroutineScope, initial: AdbDraft = AdbDraft(),
) {
    private val slot = NetworkAdb.get(context).slot(id)
    private val prompts = VmPrompts.get(context)
    private val records = RecordStore.get(context)
    private val draft = MutableStateFlow(initial)
    val snapshot get() = draft.value
    private val conflict = MutableStateFlow<Int?>(null)
    private data class PortFailure(val message: String, val checking: Boolean = false)
    private val allocationError = MutableStateFlow<PortFailure?>(null)
    private var query: Job? = null
    val connection = slot.state
    val runningTasks = records.changes.map { records.runningCount(id) }.flowOn(Dispatchers.IO)
        .stateIn(scope, SharingStarted.WhileSubscribed(), 0)
    val panel = combine(connection, draft, conflict, allocationError) { state, form, duplicate, error ->
        AdbPanel(state, form.text, form.automatic, form.lan,
            duplicate != null && duplicate == form.text?.let(AdbPorts::parse), error?.message)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(scope, SharingStarted.WhileSubscribed(), AdbPanel(connection.value))

    init {
        slot.refresh()
        initial.text?.let(::checkPort)
    }

    private fun checkPort(text: String) {
        query?.cancel()
        allocationError.value = null
        conflict.value = null
        val port = AdbPorts.parse(text) ?: return
        query = scope.launch {
            withContext(Dispatchers.IO) { runCatching { slot.portTaken(port) } }
                .onSuccess { used -> conflict.value = port.takeIf { used } }
                .onFailure { allocationError.value = PortFailure("无法检查端口占用", checking = true) }
        }
    }

    fun edit(text: String) {
        draft.value = snapshot.copy(text = text, automatic = false)
        checkPort(text)
    }

    fun step(delta: Int) {
        val value = snapshot.text?.let(AdbPorts::parse) ?: if (snapshot.text == null) connection.value.config.port else null
        if (value != null && value + delta in AdbPorts.FIRST..AdbPorts.LAST) edit((value + delta).toString())
    }

    fun toggle(enabled: Boolean) {
        query?.cancel()
        if (!enabled) {
            slot.change { it.copy(enabled = false) }
        } else if (!panel.value.invalid) {
            slot.finishEdit(snapshot, enable = true)
            draft.value = AdbDraft()
        }
    }

    fun mode(index: Int) {
        if (index == 0) {
            query?.cancel()
            allocationError.value = null
            draft.value = snapshot.copy(text = null, automatic = true)
        } else {
            draft.value = snapshot.copy(automatic = false)
        }
    }

    fun scope(lan: Boolean) { draft.value = snapshot.copy(lan = lan) }

    fun allocate() {
        query?.cancel()
        val previous = snapshot.text?.let(AdbPorts::parse)
        query = scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { slot.suggest(previous) } }
            result.onSuccess { port ->
                conflict.value = null
                allocationError.value = null
                draft.value = snapshot.copy(text = port.toString())
            }.onFailure { allocationError.value = PortFailure(it.message ?: "没有可用端口") }
        }
    }

    fun retry() {
        when (allocationError.value?.checking) {
            null -> slot.retry()
            true -> snapshot.text?.let(::checkPort)
            else -> allocate()
        }
    }

    fun leave() {
        if (snapshot != AdbDraft()) slot.finishEdit(snapshot)
    }

    fun permission(fingerprint: String, permission: AdbPermission?) = slot.permission(fingerprint, permission)
    suspend fun rename(fingerprint: String, alias: String) = slot.rename(fingerprint, alias)
    fun request(fingerprint: String) = slot.requestConnection(fingerprint)
    fun reopen(peer: AdbPeer) = prompts.reopen(peer.id)
    fun watcher(fingerprint: String): String? {
        val state = connection.value
        val host = state.ip ?: return null
        if (state.endpoint == null || !state.config.lan) return null
        return AdbDiscovery.command(id, host, fingerprint)
    }

    fun disconnect(peer: AdbPeer) = slot.decide(peer, false)
}
