// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.recovery

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import io.a10vm.nativedisplay.NativeSurfaceView
import io.a10vm.runtime.RomSpec
import io.a10vm.runtime.VmDevice
import me.kanadex.geometryos.display.DisplayGeometry
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/*
 * 会话线程独占 Skyward 和像素缓冲。窗口只借用 Surface，重新挂接时重画最后一帧。
 * 启动等待的是上游画布，显示指标只统计真正提交给当前 Surface 的帧。
 */
internal class RecoveryWindow(
    private val context: Context,
    private val device: VmDevice,
    private val rom: RomSpec,
    private val geometry: DisplayGeometry,
    private val root: File,
    private val image: RecoveryImages.Prepared,
    private val onEvent: (String, String) -> Unit,
) : NativeSurfaceView.Endpoint {
    private data class Input(val action: Int, val x: Float = 0f, val y: Float = 0f)
    private data class Target(val generation: Long, val surface: Surface)
    private val input = LinkedBlockingDeque<Input>(128)
    private val ready = CountDownLatch(1)
    private val thread = Thread({ render() }, "recovery-" + device.id)
    private val generation = AtomicLong()
    private val targetLock = Any()
    @Volatile private var target: Target? = null
    @Volatile private var stopping = false
    @Volatile private var failure = ""
    @Volatile private var presented = 0L
    @Volatile private var frames = 0L
    @Volatile private var interactive = true
    @Volatile var exit = 0
        private set
    val alive get() = thread.isAlive && !stopping && failure.isEmpty()

    private enum class Presentation { DONE, BUSY, LOST }

    fun start(checkCancellation: () -> Unit) {
        thread.start()
        val until = SystemClock.elapsedRealtime() + 30_000
        while (!ready.await(50, TimeUnit.MILLISECONDS)) {
            checkCancellation()
            check(SystemClock.elapsedRealtime() < until) { "Skyward 首帧超时" }
        }
        check(alive) { failure.ifEmpty { "Skyward 已退出" } }
    }

    private fun config(): ByteBuffer {
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        val bytes = listOf(root.absolutePath, image.assets.absolutePath, device.name, rom.name,
            rom.androidVersion, System.getProperty("os.version"), width(), height(), geometry.densityDpi,
            Runtime.getRuntime().availableProcessors(), memory.totalMem / 1024, root.totalSpace,
            root.usableSpace, image.entry).joinToString("\u0000").toByteArray()
        return ByteBuffer.allocateDirect(bytes.size).apply { put(bytes); rewind() }
    }

    private fun render() {
        var handle = 0L
        var bitmap: Bitmap? = null
        try {
            System.load(image.executable.absolutePath)
            val config = config()
            val result = Skyward.open(config)
            // ARM64 的堆指针可能带高位标签，只有缓冲区范围内的负值表示错误长度
            if (result in -config.capacity().toLong()..0L) {
                val message = ByteArray((-result).toInt()).also { config.get(it) }
                error(message.toString(Charsets.UTF_8).ifEmpty { "Skyward 初始化异常" })
            }
            handle = result
            val frame = Bitmap.createBitmap(width(), height(), Bitmap.Config.ARGB_8888)
            bitmap = frame
            val pixels = ByteBuffer.allocateDirect(frame.byteCount)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val origin = SystemClock.elapsedRealtime()
            var painted = false
            var pending = false
            var loggedGeneration = 0L
            var active = true
            var panelOn = true
            var attached = 0L
            while (!stopping) {
                val event = input.poll(if (!active && painted) 500 else 16, TimeUnit.MILLISECONDS)
                val next = target
                val desired = interactive
                val changed = active != desired || next != null && attached != next.generation
                if (painted && !desired && !changed) continue
                val action = when {
                    changed && !desired -> -3
                    changed -> -2
                    else -> event?.action ?: -1
                }
                if (changed && desired && event != null && event.action >= 0) input.offerFirst(event)
                active = desired
                attached = next?.generation ?: 0
                val result = Skyward.step(handle, pixels, action, event?.x ?: 0f,
                    event?.y ?: 0f, SystemClock.elapsedRealtime() - origin)
                if (result < 0) error("Skyward 处理事件失败")
                val status = result and 7
                if (status <= 1 && (changed || panelOn != (result and 8 == 0))) {
                    panelOn = result and 8 == 0
                    onEvent("POWER", "interactive=$desired panel_on=$panelOn generation=$attached")
                }
                when (status) {
                    0 -> Unit
                    1 -> {
                        pixels.rewind()
                        frame.copyPixelsFromBuffer(pixels)
                        painted = true
                        pending = true
                        ready.countDown()
                    }
                    2, 3, 4 -> {
                        exit = status
                        onEvent("RECOVERY", "Skyward 请求退出 code=$status")
                        return
                    }
                    else -> error("Skyward 处理事件失败")
                }
                val current = next ?: continue
                if (current !== target || !active) continue
                if (!current.surface.isValid) {
                    dropTarget(current)
                    continue
                }
                if (!painted || !pending && presented == current.generation) continue
                when (present(current, frame, paint)) {
                    Presentation.DONE -> if (target === current) {
                        frames++
                        pending = false
                        if (current.generation != loggedGeneration) {
                            loggedGeneration = current.generation
                            onEvent("FRAME", "Skyward 已提交第 $frames 帧 generation=${current.generation}")
                        }
                        presented = current.generation
                    }
                    Presentation.BUSY -> Unit
                    Presentation.LOST -> dropTarget(current)
                }
            }
        } catch (e: Throwable) {
            if (!stopping) {
                val message = e.message ?: e.javaClass.simpleName
                failure = message
                onEvent("ERROR", message)
            }
        } finally {
            ready.countDown()
            if (handle != 0L) Skyward.close(handle)
            bitmap?.recycle()
        }
    }

    /*
     * 窗口退到后台或转场时，Surface 可能在任何时刻被系统释放。
     * 未持有绘图缓冲时的丢弃属于正常换帧，不能把整个 Recovery 会话判死。
     */
    private fun present(current: Target, frame: Bitmap, paint: Paint): Presentation {
        val surface = current.surface
        if (!surface.isValid) return Presentation.LOST
        return try {
            val canvas = surface.lockCanvas(null) ?: return Presentation.BUSY
            try {
                canvas.drawBitmap(frame, null, Rect(0, 0, canvas.width, canvas.height), paint)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            Presentation.DONE
        } catch (_: IllegalArgumentException) {
            if (surface.isValid) Presentation.BUSY else Presentation.LOST
        } catch (_: IllegalStateException) {
            if (surface.isValid) Presentation.BUSY else Presentation.LOST
        } catch (_: Surface.OutOfResourcesException) {
            Presentation.BUSY
        }
    }

    private fun dropTarget(expected: Target) {
        val dropped = synchronized(targetLock) {
            if (target === expected) {
                target = null
                true
            } else false
        }
        if (dropped) onEvent("WARN", "Recovery 显示 Surface 已释放，等待重新挂接")
    }

    override fun width() = geometry.width
    override fun height() = geometry.height
    override fun attach(surface: Surface): Long {
        val next = Target(generation.incrementAndGet(), surface)
        synchronized(targetLock) {
            target = next
            interactive = true
        }
        input.offer(Input(-1))
        return next.generation
    }
    override fun detach(generation: Long) {
        synchronized(targetLock) {
            if (target?.generation == generation) {
                target = null
            }
        }
    }
    fun setInteractive(value: Boolean) {
        val changed = synchronized(targetLock) {
            if (interactive == value) false else {
                interactive = value
                true
            }
        }
        if (changed) input.offer(Input(-1))
    }
    override fun touch(event: MotionEvent, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || stopping) return
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) return cancelTouch()
        if (action !in MotionEvent.ACTION_DOWN..MotionEvent.ACTION_MOVE) return
        if (action == MotionEvent.ACTION_MOVE && input.peekLast()?.action == action) input.pollLast()
        if (!input.offer(Input(action, event.x * width() / width, event.y * height() / height))) cancelTouch()
    }
    override fun cancelTouch() {
        input.clear()
        input.offer(Input(MotionEvent.ACTION_MOVE, -1f, -1f))
        input.offer(Input(MotionEvent.ACTION_UP))
    }
    override fun metrics() = LongArray(17).apply {
        val current = target
        this[1] = frames
        this[2] = frames
        this[6] = current?.generation ?: 0
        this[9] = if (current == null) 0 else 1
        this[16] = presented
    }
    override fun error() = failure
    override fun description() = "Skyward / " + geometry.summary
    override fun requestExit(): Boolean {
        stopping = true
        input.offer(Input(-1))
        return true
    }
    override fun close() {
        requestExit()
        synchronized(targetLock) { target = null }
        // 正在修改实例时不能把同一目录交给下一次开机
        var interrupted = false
        while (thread.isAlive) {
            try { thread.join() } catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}

private object Skyward {
    external fun open(config: ByteBuffer): Long
    external fun step(handle: Long, pixels: ByteBuffer, action: Int, x: Float, y: Float, now: Long): Int
    external fun close(handle: Long)
}
