// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.network

import java.io.Closeable
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/*
 * 每个进程独占一条控制管道。客户端先签名再提交公钥，只有本次握手的签名
 * 与待确认密钥匹配才向用户展示指纹。已信任的电脑重连时仍要验证新的挑战。
 */
internal enum class AdbPermission { ASK, ALWAYS, DENY }

internal data class AdbComputer(
    val fingerprint: String,
    val key: String,
    val permission: AdbPermission,
    val host: String = "",
    val alias: String = "",
    val address: String = "",
    val lastConnected: Long = 0,
) {
    val name get() = alias.ifBlank { host.ifBlank { fallback(fingerprint) } }

    companion object {
        fun fallback(fingerprint: String) = "计算机 " + fingerprint.replace(":", "").take(8).uppercase()

        fun displayName(comment: String): String = comment.substringAfterLast('@').trim()
            .filter { it.isLetterOrDigit() || it in "-_. " }.trim().take(64)
            .takeUnless { it.lowercase() in setOf("unknown", "localhost", "android") }.orEmpty()

        fun aliasError(value: String): String? = when {
            value.codePointCount(0, value.length) > 64 -> "备注最长 64 个字符"
            value.any { it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069' } ->
                "备注不能包含换行或控制字符"
            else -> null
        }
    }
}

internal data class AdbPeer(
    val id: String, val address: String, val fingerprint: String, val online: Boolean,
    val host: String = "", val connecting: Boolean = false, val automatic: Boolean = false,
    val alias: String = "",
) {
    val pending get() = !online && !connecting
    val name get() = alias.ifBlank { host.ifBlank { AdbComputer.fallback(fingerprint) } }
}

internal class AdbBindFailure(val code: Int) : IOException(when (code) {
    98 -> "端口已被其他程序占用"
    13, 1 -> "没有权限监听此端口"
    99 -> "本机地址已失效"
    else -> "监听失败（错误码 $code）"
})

internal class AdbDaemon(
    private val process: Process,
    val address: String,
    val port: Int,
    private val changed: (AdbDaemon, List<AdbPeer>, String) -> Unit,
    private val stopped: (AdbDaemon, String) -> Unit,
    private val computer: (String) -> AdbComputer? = { null },
    private val trusted: () -> Map<String, String> = { emptyMap() },
) : Closeable {
    private class Client(val address: String) {
        var nonce = ByteArray(0)
        val attempts = mutableListOf<Pair<ByteArray, ByteArray>>()
        var peer: AdbPeer? = null
        var decided = false
        var publicKey: String? = null
        var timeout: ScheduledFuture<*>? = null
    }

    private val generation = UUID.randomUUID().toString()
    private val clients = mutableMapOf<String, Client>()
    private val ready = CompletableFuture<Unit>()
    private val writer = process.outputStream.bufferedWriter(Charsets.US_ASCII)
    @Volatile private var closed = false
    val endpoint get() = "$address:$port"
    val alive get() = !closed && process.isAlive

    fun awaitReady() {
        thread(name = "adbd-$port", isDaemon = true) {
            var reason = "adbd 已退出，请查看实例日志"
            try {
                process.inputStream.bufferedReader(Charsets.US_ASCII).useLines { lines ->
                    for (line in lines) {
                        if (closed) break
                        receive(line)
                    }
                }
            } catch (e: Exception) {
                reason = e.message ?: reason
                ready.completeExceptionally(e)
            } finally {
                ready.completeExceptionally(IOException(reason))
                if (!closed) {
                    close()
                    stopped(this, reason)
                }
            }
        }
        try {
            ready.get(8, TimeUnit.SECONDS)
            check(alive) { "adbd 在启动时退出" }
        } catch (e: Exception) {
            close()
            if (e is TimeoutException) throw IOException("等待 adbd 监听超时")
            throw e.cause ?: e
        }
    }

    @Synchronized
    private fun receive(line: String) {
        val fields = line.split(' ', limit = 3)
        val id = fields.getOrNull(1)?.takeIf { it.toLongOrNull() != null } ?: return
        val value = fields.getOrNull(2).orEmpty()
        when (fields.first()) {
            "ready" -> if (id.toInt() == port) ready.complete(Unit)
            "error" -> throw AdbBindFailure(id.toInt())
            "open" -> {
                val client = Client(value)
                clients[id] = client
                client.timeout = deadlines.schedule({
                    synchronized(this) {
                        if (alive && clients[id] === client && client.peer?.online != true) {
                            client.decided = true
                            runCatching { send("kick", id) }.onFailure { close() }
                            if (client.peer != null) publish("授权超时 ${client.address}")
                        }
                    }
                }, 90, TimeUnit.SECONDS)
            }
            "close" -> clients.remove(id)?.let {
                it.timeout?.cancel(false)
                if (it.peer != null) publish("断开连接 ${it.address}")
            }
            "challenge" -> clients[id]?.let {
                it.nonce = ByteArray(32).also(random::nextBytes)
                send("token", id, MessageDigest.getInstance("SHA-1").digest(it.nonce).hex())
            }
            "signature" -> clients[id]?.let {
                val attempt = it.nonce to value.unhex()
                val known = trusted().entries.firstOrNull { (fingerprint, key) ->
                    runCatching { verifyKey(key, listOf(attempt)) }.getOrNull() == fingerprint
                }
                if (known != null) {
                    val saved = computer(known.key)
                    it.peer = AdbPeer("$generation/$id", it.address, known.key, false,
                        saved?.host.orEmpty(), connecting = true, automatic = true, alias = saved?.alias.orEmpty())
                    it.decided = true
                    send("allow", id)
                    publish("已验证受信任的计算机 ${it.address}")
                } else {
                    it.attempts += attempt
                    send("retry", id)
                }
            }
            "key" -> clients[id]?.let {
                val offered = String(value.unhex(), Charsets.UTF_8)
                val key = offered.substringBefore(' ')
                val fingerprint = runCatching {
                    verifyKey(key, it.attempts)
                }.getOrNull()
                it.attempts.clear()
                if (fingerprint == null) {
                    send("kick", id)
                    publish("拒绝无效签名 ${it.address}")
                } else if (computer(fingerprint)?.permission == AdbPermission.DENY) {
                    it.decided = true
                    send("kick", id)
                    publish("已拦截拒绝列表中的计算机 ${it.address}")
                } else if (clients.values.any { other ->
                        other !== it && other.peer?.fingerprint == fingerprint && other.peer?.pending == true
                    }) {
                    send("kick", id)
                } else {
                    val saved = computer(fingerprint)
                    val host = AdbComputer.displayName(offered.substringAfter(' ', ""))
                    it.publicKey = key
                    it.peer = AdbPeer("$generation/$id", it.address, fingerprint, false,
                        host.ifBlank { saved?.host.orEmpty() }, alias = saved?.alias.orEmpty())
                    publish("请求连接 ${it.address}")
                }
            }
            "online" -> clients[id]?.let {
                it.timeout?.cancel(false)
                it.peer = checkNotNull(it.peer).copy(online = true, connecting = false)
                publish("已连接 ${it.address}")
            }
        }
    }

    fun decide(peerId: String, allow: Boolean, remember: ((String, String) -> Unit)? = null) {
        resolve(peerId, allow) { peer, key -> if (allow) remember?.invoke(peer.fingerprint, key) }
    }

    @Synchronized
    fun resolve(peerId: String, allow: Boolean, persist: (AdbPeer, String) -> Unit) {
        val (id, client) = clients.entries.firstOrNull { it.value.peer?.id == peerId } ?: return
        if (closed || client.decided && (allow || client.peer?.online != true)) return
        val peer = checkNotNull(client.peer)
        if (peer.pending) {
            persist(peer, checkNotNull(client.publicKey))
            if (allow) client.peer = peer.copy(connecting = true)
        }
        client.decided = true
        if (!allow) client.timeout?.cancel(false)
        send(if (allow) "allow" else "kick", id)
        publish((if (allow) "允许连接 " else if (peer.pending) "拒绝连接 " else "断开请求 ") + client.address)
    }

    @Synchronized
    fun revoke(fingerprint: String) {
        clients.forEach { (id, client) ->
            if (client.peer?.fingerprint == fingerprint) {
                client.decided = true
                send("kick", id)
            }
        }
    }

    private fun send(command: String, id: String, data: String = "") {
        writer.write("$command $id $data\n")
        writer.flush()
    }

    private fun publish(event: String) = changed(this, clients.values.mapNotNull { client ->
        client.peer?.takeIf { it.online || it.connecting || !client.decided }
    }, event)

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            clients.values.forEach { it.timeout?.cancel(false) }
            clients.clear()
        }
        runCatching { writer.close() }
        if (!process.waitFor(750, TimeUnit.MILLISECONDS)) {
            process.destroy()
            if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }

    companion object {
        private val random = SecureRandom()
        private val deadlines = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "adb-auth-timeout").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private val digits = "0123456789abcdef"
        private fun ByteArray.hex() = buildString(size * 2) {
            for (b in this@hex) {
                append(digits[b.toInt().ushr(4) and 15])
                append(digits[b.toInt() and 15])
            }
        }

        private fun String.unhex() = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        internal fun verifyKey(encoded: String, attempts: List<Pair<ByteArray, ByteArray>>): String {
            val raw = Base64.getDecoder().decode(encoded)
            val key = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            require(raw.size == 524 && key.int == 64)
            key.position(8)
            val modulus = BigInteger(1, ByteArray(256).also { key.get(it) }.reversedArray())
            val exponent = key.getInt(520)
            require(modulus.bitLength() == 2048 && exponent in setOf(3, 65537))
            val publicKey = KeyFactory.getInstance("RSA").generatePublic(
                RSAPublicKeySpec(modulus, BigInteger.valueOf(exponent.toLong())),
            )
            // ADB 的 AUTH_TOKEN 已是 SHA-1 摘要，验证器从保存的原始随机数计算同一摘要
            require(attempts.any { (nonce, signed) ->
                Signature.getInstance("SHA1withRSA").run {
                    initVerify(publicKey)
                    update(nonce)
                    verify(signed)
                }
            })
            return MessageDigest.getInstance("SHA-256").digest(raw).hex().chunked(2).joinToString(":")
        }
    }
}
