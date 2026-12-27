// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.privacy

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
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
 * 每台实例持有独立子进程和管道。前台窗口只分配剪贴板的读写权，
 * 旧管道、失焦窗口和已经撤销的监听均不能向另一台实例投递数据。
 */
class PrivacyChannel(
    context: Context, private val id: String, private val directory: File, private val startup: StartupLog,
) : AutoCloseable {
    private val app = context.applicationContext
    private val clipboard = app.getSystemService(ClipboardManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "privacy-$id") }
    private val closed = AtomicBoolean()
    @Volatile private var policy = InstancePrivacy()
    private var observingDesktop = false
    private var desktopChecked = false
    @Volatile private var peer: Process? = null
    private var writer: PrintWriter? = null
    private var watching = false
    private var locationCommand: String? = null
    @Volatile private var generation = 0L
    private val position = HostPosition(
        app.getSystemService(LocationManager::class.java), main,
        allowed = { !closed.get() && peer?.isAlive == true && policy.permits(app, Capability.POSITION) },
        deliver = { token, fix, current ->
            send("H $token ${fix.provider} ${fix.latitude} ${fix.longitude} ${fix.accuracy.coerceAtLeast(1f)}") {
                token == generation && current() && policy.permits(app, Capability.POSITION)
            }
        },
    )
    private var lastText: String? = null
    private val changes = ClipboardManager.OnPrimaryClipChangedListener { sendClipboard() }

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
        worker.execute {
            if (closed.get() || policy !== next) return@execute
            try {
                val live = next.permits(app, Capability.POSITION)
                val fixed = next.position == PositionMode.FIXED
                if (!next.clipboard && !live && !fixed) {
                    if (peer != null) stopPeer()
                    return@execute
                }
                val child = peer?.takeIf { it.isAlive } ?: startPeer(session)
                if (closed.get() || policy !== next) return@execute
                val command = when {
                    fixed -> "P " + next[PrivacyField.COORDINATES].split(',').joinToString(" ") {
                        it.trim().toDouble().toString()
                    } + " 5"
                    live -> "H"
                    else -> "P"
                }
                // 其他设置变更不重建定位源。模式切换后，旧请求和排队的坐标都失效。
                if (command != locationCommand) {
                    locationCommand = command
                    val token = ++generation
                    main.post { if (child === peer && token == generation) position.stop() }
                    writer?.println(if (live) "H $token" else command)
                }
                main.post {
                    if (closed.get() || policy !== next || child !== peer) return@post
                    active[id] = this
                    syncClipboard()
                }
            } catch (failure: Exception) {
                startup.record("PRIVACY", "bridge attach failed: " + failure.javaClass.simpleName)
                stopPeer()
            }
        }
    }

    private fun startPeer(session: FrameworkSession): Process {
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
        val child = session.startPrivacyBridge(target)
        locationCommand = null
        peer = child
        writer = PrintWriter(child.outputStream, true)
        Thread({
            try {
                child.inputStream.bufferedReader().use { input ->
                    val reported = mutableSetOf<String>()
                    var lastDemand: String? = null
                    while (child === peer && !closed.get()) {
                        val line = input.readLine() ?: break
                        if (line == "VB1 READY") {
                            if (reported.add("ready")) startup.record("PRIVACY", "bridge_ready=1")
                        } else if (line.startsWith("VB1 DEMAND ")) {
                            val request = HostPosition.parse(line) ?: continue
                            if (request.token != generation) continue
                            val state = "location_demand=" + request.sources
                            if (lastDemand != state) {
                                startup.record("PRIVACY", state)
                                lastDemand = state
                            }
                            main.post {
                                if (child === peer && request.token == generation && !closed.get()) position.apply(request)
                            }
                        } else if (line == "VB1 LOCATION gps" || line == "VB1 LOCATION network") {
                            val provider = line.substringAfterLast(' ')
                            if (reported.add(provider)) startup.record("PRIVACY", "location_submitted=$provider")
                        } else if (line.startsWith("VB1 UNAVAILABLE")) {
                            val service = when (line.getOrNull(16)) {
                                'P' -> "location"
                                'C', 'T' -> "clipboard"
                                else -> "unknown"
                            }
                            val reason = line.drop(18).takeIf { it.matches(Regex("[A-Za-z_]{1,24}( [A-Za-z]{1,64})?")) }
                            val diagnostic = "unavailable=$service" + (reason?.let { " $it" } ?: "")
                            if (reported.add(diagnostic)) startup.record("PRIVACY", diagnostic)
                        } else if (line.startsWith("VB1 T ") && line.length in 7..90000 && canUse(Capability.CLIPBOARD_WRITE)) {
                            val text = String(Base64.decode(line.substring(6), Base64.NO_WRAP), Charsets.UTF_8)
                            main.post {
                                if (peer === child && canUse(Capability.CLIPBOARD_WRITE) && text != lastText) {
                                    lastText = text
                                    runCatching { clipboard?.setPrimaryClip(ClipData.newPlainText(ORIGIN + id, text)) }
                                }
                            }
                        }
                    }
                }
            } catch (_: java.io.IOException) {
                // 关闭会话会同时断开读写端
            } finally {
                if (child === peer && !closed.get()) startup.record("PRIVACY", "bridge_ready=0")
                main.post { if (child === peer && !closed.get()) detach() }
            }
        }, "privacy-output-$id").start()
        return child
    }

    @Synchronized
    private fun send(line: String, valid: () -> Boolean = { true }) {
        val child = peer ?: return
        if (closed.get()) return
        val snapshot = policy
        worker.execute {
            if (closed.get() || child !== peer || snapshot !== policy || !valid()) return@execute
            if (line.startsWith("T ") && !canUse(Capability.CLIPBOARD_READ)) return@execute
            writer?.println(line)
        }
    }

    private fun canUse(direction: Capability) =
        !closed.get() && focusId == id && peer?.isAlive == true && policy.permits(app, direction)

    private fun syncClipboard() {
        val enable = canUse(Capability.CLIPBOARD_READ)
        val write = canUse(Capability.CLIPBOARD_WRITE)
        send(when {
            enable && write -> "C BOTH"
            enable -> "C TO_GUEST"
            write -> "C TO_HOST"
            else -> "C 0"
        })
        if (enable == watching) return
        watching = enable
        if (watching) {
            try {
                clipboard?.addPrimaryClipChangedListener(changes)
            } catch (denied: SecurityException) {
                watching = false
                Log.w(TAG, "Clipboard listener denied for $id")
                return
            }
            sendClipboard()
        } else {
            runCatching { clipboard?.removePrimaryClipChangedListener(changes) }
            lastText = null
        }
    }

    private fun sendClipboard() {
        if (!canUse(Capability.CLIPBOARD_READ)) return
        val clip = runCatching { clipboard?.primaryClip }.getOrNull() ?: return
        val description = clip.description
        if (clip.itemCount != 1 || description.label?.startsWith(ORIGIN) == true ||
            description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true ||
            !description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)) return
        val value = clip.getItemAt(0).text?.toString() ?: return
        if (value.isEmpty() || value == lastText || value.toByteArray().size > 65536) return
        lastText = value
        send("T " + Base64.encodeToString(value.toByteArray(), Base64.NO_WRAP))
    }

    private fun detach() {
        active.remove(id, this)
        if (watching) runCatching { clipboard?.removePrimaryClipChangedListener(changes) }
        watching = false
        lastText = null
        position.stop()
    }

    private fun stopPeer() {
        val child = peer
        peer = null
        main.post { if (peer == null) detach() }
        writer?.close()
        writer = null
        if (child != null && !child.waitFor(1200, TimeUnit.MILLISECONDS)) child.destroyForcibly()
    }

    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        main.post { detach() }
        worker.execute { stopPeer() }
        worker.shutdown()
        if (!worker.awaitTermination(2, TimeUnit.SECONDS)) peer?.destroyForcibly()
    }

    companion object {
        private const val ORIGIN = "VerseBox/"
        private const val TAG = "VmPrivacy"
        private val active = mutableMapOf<String, PrivacyChannel>()
        @Volatile private var focusId: String? = null

        fun focus(id: String, focused: Boolean) {
            if (id.isEmpty() || (!focused && id != focusId)) return
            val old = focusId
            focusId = if (focused) id else null
            if (old != focusId) {
                active[old]?.syncClipboard()
                active[focusId]?.syncClipboard()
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
