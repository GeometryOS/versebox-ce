// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.privacy

import android.content.ClipboardManager
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.a10vm.guestruntime.FrameworkSession
import io.a10vm.guestruntime.StartupLog
import java.io.File
import java.io.PrintWriter
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/*
 * 每台实例独立管理定位与剪贴板进程。前台窗口只分配剪贴板的读写权，
 * 旧管道、失焦窗口和已经撤销的监听均不能向另一台实例投递数据。
 */
class PrivacyChannel(
    context: Context, private val id: String, private val directory: File, private val startup: StartupLog,
    private val onSensors: (Set<Int>) -> Unit,
) : AutoCloseable {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "privacy-$id") }
    private val closed = AtomicBoolean()
    @Volatile private var policy = InstancePrivacy()
    private var observingDesktop = false
    private var desktopChecked = false
    private var framework: FrameworkSession? = null
    private val locationPipe = Pipe(false)
    private val clipboardPipe = Pipe(true)
    private var locationCommand: String? = null
    private var inventoryRequested = false
    private var inventoryPending = false
    private val inventoryTimeout = Runnable { enqueue { finishInventory(null) } }
    @Volatile private var generation = 0L
    private val position = HostPosition(
        app.getSystemService(LocationManager::class.java), main,
        allowed = { !closed.get() && locationPipe.alive && policy.permits(app, Capability.POSITION) },
        deliver = { token, fix, current ->
            locationPipe.send("H $token ${fix.provider} ${fix.latitude} ${fix.longitude} ${fix.accuracy.coerceAtLeast(1f)}") {
                token == generation && current() && policy.permits(app, Capability.POSITION)
            }
        },
    )

    @Synchronized
    fun update(session: FrameworkSession, next: InstancePrivacy) {
        if (closed.get()) return
        policy = next
        if (desktopChecked) applyPolicy(session, next)
        else if (!observingDesktop) {
            observingDesktop = true
            session.afterDesktopCheck {
                synchronized(this) {
                    desktopChecked = true
                    if (!closed.get()) applyPolicy(session, policy)
                }
            }
        }
    }

    private fun applyPolicy(session: FrameworkSession, next: InstancePrivacy) {
        main.post {
            if (closed.get() || policy !== next) return@post
            framework = session
            active[id] = this
            syncClipboard()
        }
        enqueue {
            if (policy !== next) return@enqueue
            val live = next.permits(app, Capability.POSITION)
            val fixed = next.position == PositionMode.FIXED
            if (!live && !fixed && inventoryRequested) {
                if (!inventoryPending || locationCommand != null) locationPipe.stop()
                return@enqueue
            }
            if (!locationPipe.start(session) || policy !== next) return@enqueue
            // 复用客体系统进程查询一次类型。定位关闭时收到回执即退出，不建立定位源。
            if (!inventoryRequested) {
                inventoryRequested = true
                inventoryPending = true
                main.postDelayed(inventoryTimeout, 8000)
                locationPipe.write("S")
            }
            if (!live && !fixed) return@enqueue
            val command = when {
                fixed -> "P " + next[PrivacyField.COORDINATES].split(',').joinToString(" ") {
                    it.trim().toDouble().toString()
                } + " 5"
                else -> "H"
            }
            if (command != locationCommand) {
                locationCommand = command
                val token = ++generation
                main.post { if (token == generation) position.stop() }
                locationPipe.write(if (live) "H $token" else command)
            }
        }
    }

    private fun finishInventory(types: Set<Int>?) {
        if (!inventoryPending) return
        inventoryPending = false
        main.removeCallbacks(inventoryTimeout)
        if (types == null) startup.record("PRIVACY", "sensor_inventory=unavailable")
        else {
            startup.record("PRIVACY", "sensor_inventory=${types.size}")
            onSensors(types)
        }
        if (locationCommand == null) locationPipe.stop()
    }

    private fun prepareAdapter(): File {
        val target = File(directory, "versebox-privacy.jar")
        val temp = Files.createTempFile(directory.toPath(), "privacy", ".tmp")
        try {
            Files.newOutputStream(temp).use { output ->
                check(temp.toFile().setReadOnly())
                app.assets.open(target.name).use { it.copyTo(output) }
            }
            Files.move(temp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        return target
    }

    @Synchronized
    private fun enqueue(task: () -> Unit) {
        if (!closed.get()) worker.execute { if (!closed.get()) task() }
    }

    // 启停和写入按序执行，读端只向当前进程所对应的主线程会话投递。
    private inner class Pipe(private val sharing: Boolean) {
        @Volatile private var peer: Process? = null
        private var writer: PrintWriter? = null
        val alive get() = peer?.isAlive == true
        private val name = if (sharing) "clipboard" else "bridge"

        fun start(session: FrameworkSession): Boolean {
            if (alive) return true
            if (peer != null) stop()
            return try {
                val child = session.startPrivacyBridge(prepareAdapter(), sharing)
                peer = child
                writer = PrintWriter(child.outputStream, true)
                Thread({ read(child) }, "privacy-$name-$id").start()
                true
            } catch (failure: Exception) {
                startup.record("PRIVACY", "$name attach failed: " + failure.javaClass.simpleName)
                stop()
                false
            }
        }

        private fun read(child: Process) {
            val reported = mutableSetOf<String>()
            fun once(state: String) {
                if (reported.add(state)) startup.record("PRIVACY", state)
            }
            try {
                child.inputStream.bufferedReader().use { input ->
                    var lastDemand: String? = null
                    while (child === peer && !closed.get()) {
                        val line = input.readLine() ?: break
                        if (line == "VB1 READY") {
                            once("${name}_ready=1")
                            if (sharing) main.post {
                                if (child === peer && !closed.get()) {
                                    ready = true
                                    syncClipboard()
                                }
                            }
                        } else if (!sharing && (line == "VB1 SENSORS" || line.startsWith("VB1 SENSORS "))) {
                            val types = line.split(' ').drop(2).map { it.toIntOrNull() ?: -1 }
                            if (types.size <= 256 && types.all { it > 0 }) {
                                enqueue { if (child === peer) finishInventory(types.toSet()) }
                            }
                        } else if (!sharing && line.startsWith("VB1 UNAVAILABLE S ")) {
                            enqueue { if (child === peer) finishInventory(null) }
                        } else if (line.startsWith("VB1 UNAVAILABLE ")) {
                            val reason = line.drop(18).takeIf { it.matches(Regex("[A-Za-z_]{1,24}( [A-Za-z]{1,64})?")) }
                            val service = if (sharing) "clipboard" else "location"
                            once("unavailable=$service" + (reason?.let { " $it" } ?: ""))
                        } else if (sharing) {
                            if ((line.startsWith("VB1 T ") || line.startsWith("VB1 ACK ")) &&
                                line.length <= 90004 && directions != 0) {
                                main.post {
                                    if (child === peer && !closed.get()) clipboard?.receive(line.substring(4))
                                }
                            } else if (line.startsWith("VB1 CLIP ")) {
                                val state = line.substring(9)
                                if (state in clipboardEvents) once("clipboard_guest=$state")
                            }
                        } else if (line.startsWith("VB1 DEMAND ")) {
                            val request = HostPosition.parse(line) ?: continue
                            if (request.token != generation) continue
                            if (lastDemand != request.sources) {
                                startup.record("PRIVACY", "location_demand=" + request.sources)
                                lastDemand = request.sources
                            }
                            main.post {
                                if (child === peer && request.token == generation && !closed.get()) position.apply(request)
                            }
                        } else if (line == "VB1 LOCATION gps" || line == "VB1 LOCATION network") {
                            once("location_submitted=" + line.substringAfterLast(' '))
                        }
                    }
                }
            } catch (_: java.io.IOException) {
                // 关闭会话会同时断开读写端
            } finally {
                enqueue {
                    if (child === peer) {
                        startup.record("PRIVACY", "${name}_ready=0")
                        stop()
                    }
                }
            }
        }

        fun send(line: String, valid: () -> Boolean) {
            val child = peer ?: return
            enqueue { if (child === peer && valid()) write(line) }
        }

        fun write(line: String) {
            val output = writer ?: return
            output.println(line)
            if (output.checkError()) stop()
        }

        fun abort() {
            peer?.destroyForcibly()
        }

        fun stop() {
            val child = peer ?: return
            peer = null
            if (sharing) main.post {
                disconnectClipboard()
                if (!closed.get() && directions != 0 && !retried) {
                    retried = true
                    main.postDelayed({ if (!closed.get()) syncClipboard() }, 1000)
                }
            }
            else {
                locationCommand = null
                generation++
                main.post { position.stop() }
            }
            writer?.close()
            writer = null
            if (!child.waitFor(1200, TimeUnit.MILLISECONDS)) child.destroyForcibly()
        }
    }

    @Volatile private var directions = 0
    @Volatile private var epoch = 0L
    private var ready = false
    private var opened = false
    private var retried = false
    private val events = mutableSetOf<String>()
    private val clipboard = app.getSystemService(ClipboardManager::class.java)?.let { manager ->
        ClipboardSync(manager, true, object : ClipboardSync.Port {
            override fun allowed(read: Boolean) = canUse(if (read) Capability.CLIPBOARD_READ else Capability.CLIPBOARD_WRITE)

            override fun send(frame: String) {
                val lease = epoch
                clipboardPipe.send(frame) {
                    frame == "C 0" || (lease == epoch && directions != 0 && focusId == id && policy.clipboard &&
                        (!frame.startsWith("T ") || allowed(true)))
                }
            }

            override fun event(state: String) {
                if (events.add(state)) enqueue { startup.record("PRIVACY", "clipboard_host=$state") }
            }
        })
    }

    private fun canUse(direction: Capability) =
        !closed.get() && focusId == id && policy.permits(app, direction)

    private val releaseIdle = Runnable { enqueue { if (directions == 0) clipboardPipe.stop() } }

    private fun syncClipboard() {
        val session = framework ?: return
        val sync = clipboard ?: return
        val read = canUse(Capability.CLIPBOARD_READ)
        val write = canUse(Capability.CLIPBOARD_WRITE)
        val next = (if (read) READ else 0) or (if (write) WRITE else 0)
        if (directions != next) {
            epoch++
            directions = next
            sync.close()
            opened = false
            retried = false
            main.removeCallbacks(releaseIdle)
            if (next == 0) main.postDelayed(releaseIdle, 15000)
        }
        if (next == 0 || opened) return
        if (!ready || !clipboardPipe.alive) {
            enqueue { if (directions != 0 && policy.clipboard) clipboardPipe.start(session) }
            return
        }
        opened = true
        val lease = epoch
        sync.open(lease, read, write)
        // 少数系统的窗口焦点通知先于剪贴板服务的前台判定。
        if (read) main.postDelayed({ sync.publish(lease) }, 350)
    }

    private fun disconnectClipboard() {
        ready = false
        opened = false
        epoch++
        clipboard?.close()
    }

    override fun close() {
        synchronized(this) {
            if (!closed.compareAndSet(false, true)) return
        }
        main.post {
            active.remove(id, this)
            main.removeCallbacks(inventoryTimeout)
            main.removeCallbacks(releaseIdle)
            disconnectClipboard()
            position.stop()
        }
        worker.execute {
            clipboardPipe.stop()
            locationPipe.stop()
        }
        worker.shutdown()
        if (!worker.awaitTermination(3, TimeUnit.SECONDS)) {
            clipboardPipe.abort()
            locationPipe.abort()
        }
    }

    companion object {
        private const val READ = 1
        private const val WRITE = 2
        private val clipboardEvents = setOf("submitted", "listen_failed", "read_failed", "invalid_frame", "write_failed", "detach_failed")
        private val active = mutableMapOf<String, PrivacyChannel>()
        @Volatile private var focusId: String? = null
        private var owner: Any? = null

        fun focus(id: String, window: Any, focused: Boolean) {
            if (id.isEmpty() || (!focused && owner !== window) || (focused && owner === window && focusId == id)) return
            val old = focusId
            focusId = null
            owner = null
            active[old]?.syncClipboard()
            if (focused) {
                owner = window
                focusId = id
                active[id]?.syncClipboard()
            }
        }
    }
}

/*
 * 每个会话在主线程维护自己的订阅。客体只在有请求时续期，
 * 即使管道仍开着而客体事件循环已经停止，也不能一直占用实体机定位。
 */
internal class HostPosition(
    private val manager: LocationManager?,
    private val main: Handler,
    private val allowed: () -> Boolean,
    private val deliver: (Long, Location, () -> Boolean) -> Unit,
) {
    data class Request(val token: Long, val gps: Long, val network: Long) {
        val sources get() = when {
            gps > 0 && network > 0 -> "both"
            gps > 0 -> "gps"
            network > 0 -> "network"
            else -> "idle"
        }
    }

    private val expiry = Runnable { stop() }
    private val gps = Source(LocationManager.GPS_PROVIDER)
    private val network = Source(LocationManager.NETWORK_PROVIDER)

    fun apply(next: Request) {
        main.removeCallbacks(expiry)
        if (manager == null || (next.gps == 0L && next.network == 0L) || !allowed()) {
            stop()
            return
        }
        gps.update(next.token, next.gps)
        network.update(next.token, next.network)
        main.postDelayed(expiry, 10_000L)
    }

    fun stop() {
        main.removeCallbacks(expiry)
        gps.stop()
        network.stop()
    }

    private inner class Source(private val provider: String) {
        @Volatile private var listener: LocationListener? = null
        private var generation = 0L
        private var interval = 0L

        fun update(token: Long, period: Long) {
            if (generation == token && interval == period && listener != null) return
            stop()
            if (period == 0L || manager == null) return
            val current = object : LocationListener {
                override fun onLocationChanged(fix: Location) {
                    if (listener !== this || fix.provider != provider) return
                    if (!allowed()) {
                        this@HostPosition.stop()
                        return
                    }
                    deliver(token, fix) { listener === this }
                }
                override fun onProviderEnabled(provider: String) = Unit
                override fun onProviderDisabled(provider: String) = Unit
                @Deprecated("LocationListener compatibility")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            }
            try {
                manager.requestLocationUpdates(provider, period, 0f, current, main.looper)
                listener = current
                generation = token
                interval = period
            } catch (failure: RuntimeException) {
                Log.w("VmPrivacy", "Cannot subscribe to $provider: ${failure.javaClass.simpleName}")
            }
        }

        fun stop() {
            val old = listener ?: return
            listener = null
            try {
                manager?.removeUpdates(old)
            } catch (failure: RuntimeException) {
                Log.w("VmPrivacy", "Cannot release $provider: ${failure.javaClass.simpleName}")
            }
        }
    }

    companion object {
        fun parse(line: String): Request? {
            if (line.length > 80 || !line.startsWith("VB1 DEMAND ")) return null
            val fields = line.substring(11).split(' ')
            if (fields.size != 3) return null
            val token = fields[0].toLongOrNull()?.takeIf { it > 0 } ?: return null
            val gps = fields[1].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val network = fields[2].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            fun limit(ms: Long) = if (ms == 0L) 0L else ms.coerceAtLeast(1000L)
            return Request(token, limit(gps), limit(network))
        }
    }
}
