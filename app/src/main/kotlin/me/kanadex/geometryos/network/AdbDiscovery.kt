// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.security.MessageDigest
import java.util.UUID

/*
 * 一个局域网监听对应一条标准 ADB 发现记录。点选电脑时额外发布短期记录，
 * 由电脑端匹配目标并发起 adb connect。发现标识不具备授权能力。
 */
internal class AdbDiscovery(private val context: Context, private val vmId: String) {
    private val manager by lazy { checkNotNull(context.getSystemService(NsdManager::class.java)) }
    private var automatic: Registration? = null
    private var manual: Registration? = null

    companion object {
        private fun tag(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

        fun command(vmId: String, host: String, fingerprint: String) =
            "python tools/versebox-adb.py $host ${tag(vmId)} ${tag("$vmId/$fingerprint")}"
    }

    private inner class Registration(
        val endpoint: String, val target: String, private val report: (String?) -> Unit,
    ) : NsdManager.RegistrationListener {
        @Volatile var cancelled = false
        private val label = "adb-vb-${tag(vmId)}-$target-${UUID.randomUUID().toString().take(8)}"

        fun start() {
            val info = NsdServiceInfo().apply {
                serviceName = label
                serviceType = "_adb._tcp"
                port = endpoint.substringAfterLast(':').toInt()
                if (Build.VERSION.SDK_INT >= 33) {
                    val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
                    val active = checkNotNull(connectivity.activeNetwork)
                    check(connectivity.getLinkProperties(active)?.linkAddresses?.any {
                        it.address.hostAddress == endpoint.substringBefore(':')
                    } == true) { "监听网络已改变" }
                    network = active
                }
            }
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, this)
        }

        fun remove() {
            cancelled = true
            runCatching { manager.unregisterService(this) }
        }

        override fun onServiceRegistered(info: NsdServiceInfo) {
            if (cancelled) remove()
            else if (info.serviceName == label) report(null)
            else {
                remove()
                report("局域网发现名称冲突")
            }
        }

        override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
            if (!cancelled) report("局域网发现失败（$errorCode）")
        }

        override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
        override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
            android.util.Log.w("AdbDiscovery", "注销局域网发现失败（$errorCode）")
        }
    }

    fun announce(endpoint: String, fingerprint: String?, result: (String?) -> Unit) {
        val target = fingerprint?.let { tag("$vmId/$it") } ?: "all"
        val old = if (fingerprint == null) automatic else manual
        if (fingerprint == null && old?.endpoint == endpoint && !old.cancelled) return
        old?.remove()
        val next = Registration(endpoint, target, result)
        if (fingerprint == null) automatic = next else manual = next
        runCatching { next.start() }.onFailure {
            next.cancelled = true
            result(it.message ?: "无法发布局域网发现")
        }
    }

    fun cancelRequest() {
        manual?.remove()
        manual = null
    }

    fun close() {
        cancelRequest()
        automatic?.remove()
        automatic = null
    }
}
