// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import io.a10vm.core.ApplicationSingleton
import me.kanadex.geometryos.prompts.VmPrompts
import io.a10vm.records.RecordCollector
import io.a10vm.records.RecordKind
import io.a10vm.records.RecordStatus
import io.a10vm.runtime.RomSpec
import io.a10vm.runtime.VmDevice
import io.a10vm.runtime.VmRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kanadex.geometryos.audit.android.AuditBootstrap
import java.net.BindException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap

/*
 * 注册表保存实例意图，进程回报实际监听地址。每台实例的命令串行执行，
 * 会话关闭同步撤销监听，旧进程的延迟回调不能修改接替它的会话。
 */
internal data class AdbConfig(
    val enabled: Boolean = false,
    val automatic: Boolean = true,
    val lan: Boolean = false,
    val port: Int? = null,
    val lastPort: Int? = null,
)

internal data class AdbState(
    val loaded: Boolean = false,
    val config: AdbConfig = AdbConfig(),
    val ip: String? = null,
    val endpoint: String? = null,
    val failed: String? = null,
    val notice: String? = null,
    val busy: Boolean = false,
    val peers: List<AdbPeer> = emptyList(),
    val trusted: List<String> = emptyList(),
    val computers: List<AdbComputer> = emptyList(),
    val waitingFor: String? = null,
    val discoveryError: String? = null,
    val computerError: String? = null,
    val running: Boolean = false,
    val recovery: Boolean = false,
) {
    val summary get() = endpoint ?: when {
        !loaded -> ""
        failed != null && config.enabled -> "启动失败"
        !config.enabled -> "未开启"
        recovery -> "等待正常启动"
        else -> "等待启动"
    }
    val status get() = when {
        busy -> "正在应用设置"
        endpoint != null -> "已开启"
        recovery && config.enabled -> "Recovery 退出后生效"
        failed != null -> "未启动"
        !config.enabled -> "未开启"
        !running -> "开机后启动"
        else -> "等待启动"
    }
}

internal object AdbPorts {
    const val FIRST = 1024
    const val LAST = 65535
    const val DUPLICATE = "端口已分配给其他虚拟机"
    const val OCCUPIED = "端口已被其他程序占用"
    fun parse(value: String): Int? = value.takeIf { it.length in 1..5 && it.all { c -> c in '0'..'9' } }
        ?.toIntOrNull()?.takeIf { it in FIRST..LAST }

    fun problem(value: String): String? = when {
        parse(value) != null -> null
        (value.toIntOrNull() ?: 0) in 1 until FIRST -> "没有权限使用低于 1024 的端口"
        else -> "请输入 1024 至 65535 的整数"
    }

    fun probe(port: Int) {
        require(port in FIRST..LAST)
        try {
            ServerSocket().use {
                it.reuseAddress = true
                it.bind(InetSocketAddress(port))
            }
        } catch (e: BindException) {
            val cause = e.cause as? android.system.ErrnoException
            if (cause?.errno == 13 || cause?.errno == 1) throw AdbBindFailure(cause.errno)
            throw AdbBindFailure(98)
        }
    }

    fun available(reserved: Set<Int>, probePort: (Int) -> Unit = ::probe): Int {
        for (port in 16000..LAST) {
            if (port in reserved) continue
            try {
                probePort(port)
                return port
            } catch (e: AdbBindFailure) {
                if (e.code != 98) throw e
            }
        }
        error("没有可用端口")
    }
}

internal class AdbSession(
    val owner: Any,
    val device: VmDevice,
    val rom: RomSpec?,
    val isRecovery: Boolean,
    private val connected: () -> Boolean,
    val startNetworkAdbd: (String, Int) -> Process,
) {
    val alive get() = connected()
}

internal class NetworkAdb private constructor(private val context: Context) {
    companion object {
        private val shared = ApplicationSingleton { NetworkAdb(it) }
        fun get(context: Context) = shared.of(context)
    }

    private val registry by lazy { VmRegistry.get(context) }
    private val claims = mutableSetOf<Int>()
    private val slots = ConcurrentHashMap<String, Slot>()
    private val connectivity by lazy { checkNotNull(context.getSystemService(ConnectivityManager::class.java)) }
    private val monitor by lazy {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = refresh()
            override fun onLost(network: Network) = refresh()
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refresh()
            private fun refresh() = slots.values.forEach { it.networkChanged() }
        }
        connectivity.registerDefaultNetworkCallback(callback)
        callback
    }

    private fun address(): String? {
        val network = connectivity.activeNetwork ?: return null
        val caps = connectivity.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return null
        return connectivity.getLinkProperties(network)?.linkAddresses?.asSequence()
            ?.map { it.address }?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { it.isSiteLocalAddress }?.hostAddress
    }

    fun slot(id: String) = slots.computeIfAbsent(id) { Slot(it) }
    fun detach(id: String, owner: Any) = slots[id]?.detach(owner) ?: Unit
    fun forget(id: String) { slots.remove(id)?.retire() }

    inner class Slot(private val id: String) {
        private val worker = Dispatchers.IO.limitedParallelism(1)
        private val scope = CoroutineScope(SupervisorJob() + worker)
        private val mutable = MutableStateFlow(AdbState())
        val state = mutable.asStateFlow()
        private var session: AdbSession? = null
        private var daemon: AdbDaemon? = null
        private var device: VmDevice? = null
        private var retired = false
        private var initialized = false
        @Volatile private var computers = emptyMap<String, AdbComputer>()
        private val discovery = AdbDiscovery(context, id)
        private var request: Job? = null
        private var discoveryVersion = 0L
        private var announced: String? = null
        private var rejected: AdbConfig? = null

        private fun submit(block: () -> Unit) {
            scope.launch {
                synchronized(this@Slot) {
                    if (retired) return@synchronized
                    try {
                        if (!initialized) load()
                        block()
                    } catch (e: Exception) {
                        val reason = e.message ?: "网络 ADB 操作失败"
                        mutable.value = state.value.copy(loaded = true, failed = reason, busy = false)
                        event("failed", reason, true)
                    }
                }
            }
        }

        private fun load() {
            device = checkNotNull(registry.find(id)) { "虚拟机已删除" }
            val config = registry.adbConfig(id)
            computers = registry.adbComputers(id).associateBy { it.fingerprint }
            runCatching { monitor }.onFailure { android.util.Log.w("NetworkAdb", "网络状态订阅失败", it) }
            mutable.value = state.value.copy(loaded = true, config = config, ip = address(), failed = null)
                .withComputers()
            initialized = true
        }

        fun refresh() = networkChanged()

        fun attach(owner: AdbSession) = submit {
            if (!owner.alive || session?.owner === owner.owner) return@submit
            stop()
            session = owner
            device = owner.device
            mutable.value = state.value.copy(running = !owner.isRecovery, recovery = owner.isRecovery,
                failed = null, ip = address())
            if (state.value.config.enabled && !owner.isRecovery) apply(state.value.config, "boot")
        }

        @Synchronized
        fun detach(owner: Any) {
            if (session?.owner !== owner) return
            stop()
            session = null
            rejected = null
            mutable.value = state.value.copy(running = false, recovery = false, failed = null)
        }

        @Synchronized
        fun retire() {
            retired = true
            stop()
            session = null
        }

        fun networkChanged() = submit {
            val ip = address()
            if (state.value.ip == ip) return@submit
            mutable.value = state.value.copy(ip = ip)
            val config = state.value.config
            if (config.enabled && config.lan && state.value.running) {
                stop()
                apply(config, "network")
            }
        }

        fun change(transform: (AdbConfig) -> AdbConfig) = submit {
            apply(transform(state.value.config), "setting")
        }

        fun suggest(exclude: Int?): Int = synchronized(claims) {
            AdbPorts.available(registry.reservedAdbPorts(id) + claims + listOfNotNull(exclude, state.value.config.port))
        }

        fun portTaken(port: Int): Boolean = synchronized(claims) {
            port != state.value.config.port && (port in claims || port in registry.reservedAdbPorts(id))
        }

        fun decide(peer: AdbPeer, allow: Boolean, remember: Boolean = false, onError: () -> Unit = {}) = submit {
            try {
                daemon?.resolve(peer.id, allow) { verified, key ->
                    val permission = when {
                        !allow -> AdbPermission.DENY
                        remember -> AdbPermission.ALWAYS
                        else -> AdbPermission.ASK
                    }
                    val previous = computers[verified.fingerprint]
                    val computer = AdbComputer(verified.fingerprint, key, permission,
                        verified.host,
                        previous?.alias.orEmpty(), verified.address, previous?.lastConnected ?: 0)
                    save(verified.fingerprint, computer)
                }
                if (!allow && computers[peer.fingerprint]?.permission == AdbPermission.DENY) {
                    daemon?.revoke(peer.fingerprint)
                }
            } catch (error: Exception) {
                onError()
                throw error
            }
        }

        private fun AdbState.withComputers() = copy(
            computers = this@Slot.computers.values.map { it.copy(key = "") },
            trusted = this@Slot.computers.filterValues { it.permission == AdbPermission.ALWAYS }.keys.toList(),
        )

        private fun save(fingerprint: String, value: AdbComputer?) {
            registry.saveAdbComputer(id, fingerprint, value)
            computers = if (value == null) computers - fingerprint else computers + (fingerprint to value)
        }

        suspend fun rename(fingerprint: String, alias: String): String? = withContext(worker) {
            val clean = alias.trim()
            AdbComputer.aliasError(clean)?.let { return@withContext it }
            synchronized(this@Slot) {
                if (retired) return@synchronized "虚拟机已删除"
                val old = computers[fingerprint] ?: return@synchronized "设备已移除"
                if (old.alias == clean) return@synchronized null
                try {
                    save(fingerprint, old.copy(alias = clean))
                } catch (e: Exception) {
                    android.util.Log.w("NetworkAdb", "保存计算机备注失败", e)
                    event("rename", "保存计算机备注失败", true)
                    return@synchronized "无法保存备注，请重试"
                }
                mutable.value = state.value.withComputers()
                event("rename", if (clean.isEmpty()) "已清除计算机备注" else "已更新计算机备注")
                null
            }
        }

        fun revoke(fingerprint: String) = permission(fingerprint, AdbPermission.ASK)

        fun permission(fingerprint: String, value: AdbPermission?) = submit {
            val old = computers[fingerprint] ?: return@submit
            if (old.permission == value) return@submit
            if (value == AdbPermission.ALWAYS) {
                require(old.permission == AdbPermission.ASK && old.lastConnected > 0) { "请先允许一次连接" }
            }
            save(fingerprint, value?.let { old.copy(permission = it) })
            if (state.value.waitingFor == fingerprint) clearRequest()
            if (value != AdbPermission.ALWAYS) daemon?.revoke(fingerprint)
            mutable.value = state.value.withComputers()
            updateDiscovery()
            val operation = when (value) {
                null -> "已忘记计算机"
                AdbPermission.ALWAYS -> "已始终允许"
                AdbPermission.DENY -> "已拒绝"
                AdbPermission.ASK -> "已改为每次询问"
            }
            event("permission", "$operation ${old.name}")
        }

        private fun cancelRequest() {
            request?.cancel()
            request = null
            discovery.cancelRequest()
        }

        private fun clearRequest(message: String? = null) {
            cancelRequest()
            mutable.value = state.value.copy(waitingFor = null, computerError = message)
        }

        private fun updateDiscovery() {
            val endpoint = daemon?.endpoint?.takeIf {
                state.value.config.lan && computers.values.any { pc ->
                    pc.permission == AdbPermission.ALWAYS ||
                        pc.permission == AdbPermission.ASK && pc.lastConnected > 0
                }
            }
            if (endpoint == announced) return
            announced = endpoint
            val version = ++discoveryVersion
            discovery.close()
            mutable.value = state.value.copy(discoveryError = null)
            if (endpoint == null) return
            discovery.announce(endpoint, null) { error ->
                submit {
                    if (version != discoveryVersion) return@submit
                    mutable.value = state.value.copy(discoveryError = error)
                    if (error != null) {
                        announced = null
                        event("discovery", error, true)
                    }
                }
            }
        }

        fun requestConnection(fingerprint: String) = submit {
            val computer = computers[fingerprint] ?: return@submit
            if (computer.permission == AdbPermission.DENY || state.value.peers.any {
                    it.fingerprint == fingerprint
                }) return@submit
            val current = daemon
            clearRequest()
            if (current == null || !state.value.config.lan) {
                clearRequest(if (current == null) "请先启动网络 ADB" else "仅本机监听，请在本机执行连接命令")
                return@submit
            }
            mutable.value = state.value.copy(waitingFor = fingerprint)
            val timeout = scope.launch {
                delay(20_000)
                val timer = coroutineContext[Job]
                submit {
                    if (request === timer) {
                        clearRequest("电脑未响应，请运行重连工具或在电脑执行连接命令")
                        event("request", "等待 ${computer.name} 超时", true)
                    }
                }
            }
            request = timeout
            discovery.announce(current.endpoint, fingerprint) { reason ->
                submit {
                    if (request === timeout) {
                        if (reason != null) clearRequest(reason)
                        event("request", reason ?: "已发布连接请求 ${computer.name}", reason != null)
                    }
                }
            }
        }

        fun retry() = submit { apply(rejected ?: state.value.config, "retry") }

        fun finishEdit(draft: AdbDraft, enable: Boolean = false) = submit {
            val config = state.value.config
            val next = draft.resolve(config)
            if (next == null || next.port != null && portTaken(next.port) && !next.automatic) {
                if (daemon != null || enable) return@submit
                val last = config.lastPort?.takeUnless { it in registry.reservedAdbPorts(id) }
                if (config.enabled || last != null && last != config.port) {
                    apply(config.copy(port = last ?: config.port, enabled = last != null && config.enabled), "restore")
                }
                return@submit
            }
            val target = if (enable) next.copy(enabled = true) else next
            if (target != config || enable && daemon == null) apply(target, "setting")
        }

        private fun apply(request: AdbConfig, source: String) {
            rejected = request
            val held = mutableSetOf<Int>()
            try {
                configure(request, source, held)
                rejected = null
            } finally {
                synchronized(claims) { claims.removeAll(held) }
            }
        }

        private fun configure(request: AdbConfig, source: String, held: MutableSet<Int>) {
            val old = state.value.config
            val owner = session?.takeIf { !it.isRecovery && it.alive }
            fun claim(preferred: Int?): Int = synchronized(claims) {
                val reserved = registry.reservedAdbPorts(id) + claims
                if (preferred != null && preferred in reserved && !request.automatic) error(AdbPorts.DUPLICATE)
                val chosen = preferred?.takeUnless { it in reserved } ?: AdbPorts.available(reserved)
                claims += chosen
                held += chosen
                chosen
            }
            mutable.value = state.value.copy(busy = true, failed = null, notice = null)
            val target = if (request.lan) state.value.ip else "127.0.0.1"
            var port = claim(request.port)
            val starting = request.enabled && owner != null
            val current = daemon?.takeIf { it.alive }
            if (!starting) {
                if (source != "restore" && (port != old.port || request.enabled)) {
                    try {
                        AdbPorts.probe(port)
                    } catch (failure: AdbBindFailure) {
                        if (!request.automatic || failure.code != 98) throw failure
                        port = claim(null)
                    }
                }
                val next = request.copy(port = port)
                registry.saveAdbConfig(id, next)
                stop()
                publishConfig(next, source)
                return
            }
            checkNotNull(target) { "没有可用的局域网 IPv4 地址" }
            if (current?.port == port && current.address == target) {
                val next = request.copy(port = port, lastPort = port)
                registry.saveAdbConfig(id, next)
                publishConfig(next, source)
                return
            }
            val vm = checkNotNull(device)
            val task = RecordCollector.beginHostOperation(context, id, vm.name, vm.romId,
                RecordKind.NETWORK_ADB, owner.rom)
            try {
                var chosen = port
                var candidate: AdbDaemon
                while (true) {
                    try {
                        if (chosen != current?.port) AdbPorts.probe(chosen)
                        candidate = AdbDaemon(owner.startNetworkAdbd(target, chosen),
                            target, chosen, ::clientsChanged, ::exited, { computers[it] }) {
                            computers.filterValues { it.permission == AdbPermission.ALWAYS }.mapValues { it.value.key }
                        }
                        candidate.awaitReady()
                        break
                    } catch (e: AdbBindFailure) {
                        if (!request.automatic || e.code != 98) throw e
                        chosen = claim(null)
                    }
                }
                val next = request.copy(port = chosen, lastPort = chosen)
                try {
                    check(candidate.alive && owner.alive) { "客体会话已结束" }
                    registry.saveAdbConfig(id, next)
                } catch (e: Exception) {
                    candidate.close()
                    throw e
                }
                stop()
                daemon = candidate
                publishConfig(next, source)
                val detail = if (request.port != null && chosen != request.port)
                    "端口 ${request.port} 被占用，已改用 ${candidate.endpoint}" else "正在监听 ${candidate.endpoint}"
                RecordCollector.finishHostOperation(context, task, RecordStatus.SUCCESS, detail)
            } catch (e: Exception) {
                RecordCollector.finishHostOperation(context, task, RecordStatus.FAILED, e.message ?: "启动失败", e)
                throw e
            }
        }

        private fun publishConfig(next: AdbConfig, source: String) {
            val preferred = rejected?.port
            val notice = if (preferred != null && preferred != next.port) "端口 $preferred 已占用，改用 ${next.port}" else null
            mutable.value = state.value.copy(config = next, endpoint = daemon?.endpoint, busy = false,
                failed = null, notice = notice)
            updateDiscovery()
            event(source, "端口 ${next.port}，" + (if (next.automatic) "自动" else "手动") +
                (if (next.lan) "，局域网" else "，仅本机") + (if (next.enabled) "，开启" else "，关闭"))
        }

        private fun stop() {
            val old = daemon ?: return
            daemon = null
            clearRequest()
            updateDiscovery()
            VmPrompts.get(context).peers(id, "", emptyList())
            old.close()
            mutable.value = state.value.copy(endpoint = null, peers = emptyList()).withComputers()
            event("stop", "已停止监听 ${old.endpoint}")
        }

        private fun clientsChanged(sender: AdbDaemon, peers: List<AdbPeer>, detail: String) = submit {
            if (daemon !== sender) return@submit
            val live = peers.filter { computers[it.fingerprint]?.permission != AdbPermission.DENY }
            val previous = state.value.peers
            val arrivals = live.filter { peer -> peer.online && previous.none { it.id == peer.id && it.online } }
            for (peer in arrivals) {
                val old = computers[peer.fingerprint] ?: continue
                runCatching {
                    save(peer.fingerprint, old.copy(address = peer.address, lastConnected = System.currentTimeMillis()))
                }.onFailure { event("history", "无法更新计算机连接记录", true) }
                if (peer.automatic) event("auto_connect", "已自动授权 ${old.name}（${peer.address}）")
            }
            val matching = live.any { it.fingerprint == state.value.waitingFor }
            if (matching) cancelRequest()
            mutable.value = state.value.copy(peers = live,
                waitingFor = state.value.waitingFor.takeUnless { matching },
                computerError = state.value.computerError.takeIf { live.isEmpty() }).withComputers()
            updateDiscovery()
            VmPrompts.get(context).peers(id, device?.name.orEmpty(), live)
            event("client", detail)
        }

        private fun exited(sender: AdbDaemon, reason: String) = submit {
            if (daemon !== sender) return@submit
            daemon = null
            clearRequest()
            updateDiscovery()
            mutable.value = state.value.copy(endpoint = null, peers = emptyList(), failed = reason)
            VmPrompts.get(context).peers(id, "", emptyList())
            event("exit", reason, true)
        }

        private fun event(source: String, detail: String, failed: Boolean = false) {
            val vm = device ?: return
            var recordId = -1L
            RecordCollector.recordMeta(context, id, vm.name, vm.romId, session?.rom?.name,
                session?.rom?.apiLevel ?: 0, RecordKind.NETWORK_ADB,
                if (failed) RecordStatus.FAILED else RecordStatus.SUCCESS, detail,
                operationEvents = listOf("network_adb_$source $detail"), onRecorded = { recordId = it })
            AuditBootstrap.emit(context, "network_adb_$source", mapOf("vmId" to id, "detail" to detail,
                "success" to !failed, "vmName" to vm.name, "recordId" to recordId))
        }
    }
}
