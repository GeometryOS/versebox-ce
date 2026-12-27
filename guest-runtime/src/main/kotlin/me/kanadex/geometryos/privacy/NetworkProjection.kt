// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.privacy

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.wifi.WifiManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress

/*
 * 仅改写交给客体框架的连接描述。实际出站路径继续使用宿主网络句柄，
 * DHCP 的 IPv4 字段按 Android 的小端整数表示，链路属性则使用文本地址。
 */
object NetworkProjection {
    @JvmStatic
    fun putLinks(snapshot: JSONObject, links: LinkProperties) {
        val routes = JSONArray()
        for (route in links.routes) {
            routes.put(JSONObject().put("destination", route.destination.toString())
                .put("gateway", route.gateway?.hostAddress.orEmpty()).put("interface", route.`interface`)
                .put("type", if (Build.VERSION.SDK_INT >= 33) route.type else 1))
        }
        snapshot.put("addresses", JSONArray(links.linkAddresses.map { it.toString() }))
            .put("dns", JSONArray(links.dnsServers.map { it.hostAddress })).put("routes", routes)
    }

    // 未启动的实例也按运行时规则计算，预览期间不扫描、不写实例目录
    @Suppress("DEPRECATION")
    fun preview(context: Context, privacy: InstancePrivacy, instance: String): Map<PrivacyField, String> {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val links = manager?.activeNetwork?.let { manager.getLinkProperties(it) }
        val snapshot = JSONObject().put("connected", links != null)
        if (links != null) putLinks(snapshot, links)
        val wifi = JSONObject()
        if (privacy.followWifi && privacy.permits(context, Capability.WIFI)) {
            try {
                context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo?.let {
                    wifi.put("ssid", it.ssid).put("bssid", it.bssid)
                        .put("locationEnabled", true).put("locationPermission", true)
                }
            } catch (_: SecurityException) {
                wifi.put("locationPermission", false)
            }
        }
        snapshot.put("wifi", wifi)
        apply(snapshot, privacy, instance)
        return values(snapshot)
    }

    fun values(snapshot: JSONObject): Map<PrivacyField, String> = buildMap {
        val wifi = snapshot.optJSONObject("wifi")
        wifi?.optString("ssid")?.takeIf { it.isNotBlank() }?.let { put(PrivacyField.SSID, it.removeSurrounding("\"")) }
        wifi?.optString("bssid")?.takeIf { it.isNotBlank() }?.let { put(PrivacyField.BSSID, it) }
        wifi?.optString("mac")?.takeIf { it.isNotBlank() }?.let { put(PrivacyField.MAC, it) }
        val addresses = snapshot.optJSONArray("addresses") ?: return@buildMap
        for (i in 0 until addresses.length()) {
            val ip = addresses.getString(i).substringBefore('/').substringBefore('%')
            if (':' !in ip) putIfAbsent(PrivacyField.IPV4, ip)
            else {
                val address = InstancePrivacy.ipv6(ip) ?: continue
                if (address.isLinkLocalAddress || address.isLoopbackAddress) continue
                val prefix = address.address
                val groups = (0 until 8 step 2).map {
                    ((prefix[it].toInt() and 255) shl 8) or (prefix[it + 1].toInt() and 255)
                }
                putIfAbsent(PrivacyField.PREFIX, groups.dropLastWhile { it == 0 }
                    .joinToString(":", postfix = "::/64") { it.toString(16) })
            }
        }
        val routes = snapshot.getJSONArray("routes")
        for (i in 0 until routes.length()) {
            val route = routes.getJSONObject(i)
            if (route.optString("destination") == "0.0.0.0/0" && route.optString("gateway").isNotBlank())
                putIfAbsent(PrivacyField.GATEWAY, route.getString("gateway"))
        }
        val dns = snapshot.getJSONArray("dns")
        for (i in 0 until dns.length()) {
            val address = dns.getString(i)
            putIfAbsent(if (':' in address) PrivacyField.DNS6 else PrivacyField.DNS4, address)
        }
    }

    @JvmStatic
    fun apply(snapshot: JSONObject, privacy: InstancePrivacy, instance: String) {
        val wifi = snapshot.optJSONObject("wifi")
        val ip = privacy[PrivacyField.IPV4]
        val gateway = privacy[PrivacyField.GATEWAY]
        val dns4 = privacy[PrivacyField.DNS4]
        val dns6 = privacy[PrivacyField.DNS6]
        val prefix = InstancePrivacy.ipv6(privacy[PrivacyField.PREFIX].removeSuffix("/64"))
        if (wifi != null) {
            val shared = privacy.shareWifi && wifi.optBoolean("locationPermission") && wifi.optBoolean("locationEnabled")
            if (!shared) {
                wifi.put("locationPermission", false).put("scans", JSONArray())
                snapshot.remove("scanUpdated")
            }
            if (!shared || !privacy.followWifi || wifi.optString("ssid") in listOf("", "<unknown ssid>")) {
                val ssid = privacy[PrivacyField.SSID].ifBlank { "VerseBox" }
                wifi.put("ssid", "\"" + ssid + "\"")
                wifi.put("bssid", privacy[PrivacyField.BSSID].ifEmpty { mac("ap/$instance") })
            }
            if (wifi.optString("bssid") in listOf("", "02:00:00:00:00:00"))
                wifi.put("bssid", mac("ap/$instance"))
            wifi.put("mac", privacy[PrivacyField.MAC].ifEmpty { mac("nic/$instance") })
            val dhcp = wifi.optJSONObject("dhcp") ?: JSONObject()
            if (ip.isNotEmpty()) {
                wifi.put("ip", packed(ip))
                dhcp.put("ipAddress", packed(ip))
            }
            if (gateway.isNotEmpty()) dhcp.put("gateway", packed(gateway)).put("serverAddress", packed(gateway))
            if (dns4.isNotEmpty()) dhcp.put("dns1", packed(dns4)).put("dns2", 0)
            if (dhcp.length() != 0) wifi.put("dhcp", dhcp)
        }
        if (!snapshot.optBoolean("connected")) return
        val addresses = snapshot.getJSONArray("addresses")
        val next = JSONArray()
        var hasIp = false
        for (i in 0 until addresses.length()) {
            val cidr = addresses.getString(i)
            val address = cidr.substringBefore('/')
            val v6 = InstancePrivacy.ipv6(address.substringBefore('%'))
            when {
                ':' !in address && ip.isNotEmpty() -> {
                    if (!hasIp) next.put(ip + "/" + cidr.substringAfter('/', "24"))
                    hasIp = true
                }
                prefix != null && v6 != null && !v6.isLinkLocalAddress -> {
                    val bytes = v6.address
                    prefix.address.copyInto(bytes, endIndex = 8)
                    next.put(requireNotNull(InetAddress.getByAddress(bytes).hostAddress) + "/64")
                }
                else -> next.put(cidr)
            }
        }
        if (!hasIp && ip.isNotEmpty()) next.put("$ip/24")
        snapshot.put("addresses", next)
        val routes = snapshot.getJSONArray("routes")
        var defaultRoute = false
        for (i in 0 until routes.length()) {
            val route = routes.getJSONObject(i)
            val destination = route.getString("destination")
            val size = destination.substringAfter('/').toIntOrNull() ?: continue
            when {
                destination == "0.0.0.0/0" && gateway.isNotEmpty() -> {
                    route.put("gateway", gateway)
                    defaultRoute = true
                }
                ':' !in destination && ip.isNotEmpty() && size in 1..32 && route.optString("gateway") in listOf("", "0.0.0.0") -> {
                    val original = Integer.reverseBytes(packed(ip))
                    val masked = original and (-1 shl (32 - size))
                    val network = (3 downTo 0).joinToString(".") { ((masked ushr (8 * it)) and 255).toString() }
                    route.put("destination", "$network/$size")
                }
                prefix != null && size == 64 && ':' in destination && !destination.startsWith("fe80:", true) ->
                    route.put("destination", requireNotNull(prefix.hostAddress) + "/64")
            }
        }
        if (!defaultRoute && gateway.isNotEmpty()) routes.put(JSONObject()
            .put("destination", "0.0.0.0/0").put("gateway", gateway).put("type", 1)
            .put("interface", snapshot.optString("interface")))
        if (dns4.isNotEmpty() || dns6.isNotEmpty()) {
            val original = snapshot.getJSONArray("dns")
            val servers = JSONArray()
            if (dns4.isNotEmpty()) servers.put(dns4)
            for (i in 0 until original.length()) {
                val address = original.getString(i)
                if (if (':' in address) dns6.isEmpty() else dns4.isEmpty()) servers.put(address)
            }
            if (dns6.isNotEmpty()) servers.put(dns6)
            snapshot.put("dns", servers)
        }
    }

    private fun packed(value: String) = value.split('.').foldIndexed(0) { i, n, part -> n or (part.toInt() shl (8 * i)) }
    private fun mac(seed: String) = "02:" + InstancePrivacy.stableId(seed).take(10).chunked(2).joinToString(":")
}
