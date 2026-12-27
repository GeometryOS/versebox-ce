// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.bridge

import android.app.AppOpsManager
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import me.kanadex.geometryos.privacy.HostPosition
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocationDemandTest {
    private val app = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(LocationManager::class.java)!!
    private val main = Handler(Looper.getMainLooper())
    private val gps = LocationManager.GPS_PROVIDER
    private val network = LocationManager.NETWORK_PROVIDER
    private val clock = shadowOf(main.looper)
    private var allowed = true
    private val pending = mutableListOf<() -> Boolean>()
    private fun session() = HostPosition(manager, main, { allowed }) { _, _, valid -> pending.add(valid) }
    private fun listeners(source: String) = shadowOf(manager).getLocationUpdateListeners(source)
    private fun demand(gpsMs: Long, networkMs: Long) =
        requireNotNull(HostPosition.parse("VB1 DEMAND 1 $gpsMs $networkMs"))

    @Test fun idleAndPassiveDoNotSampleAndEitherProviderCanStopIndependently() {
        val pipe = ByteArrayOutputStream()
        val bridge = ProviderDemand(manager, app.getSystemService(AppOpsManager::class.java), main, 1,
            listOf(gps, network), { it.run() }, PrintStream(pipe))
        val host = session()
        fun read() {
            val request = requireNotNull(HostPosition.parse(pipe.toString().trim()))
            pipe.reset()
            host.apply(request)
        }
        fun change(source: String, millis: Long) {
            val type = Class.forName("android.location.provider.ProviderRequest\$Builder")
            val builder = type.getConstructor().newInstance()
            type.getMethod("setIntervalMillis", Long::class.javaPrimitiveType).invoke(builder, millis)
            bridge.changed(source, type.getMethod("build").invoke(builder))
        }
        bridge.start()
        clock.idle()
        read()
        change("passive", 1000)
        assertEquals(0, pipe.size())
        assertTrue(listeners(gps).isEmpty() && listeners(network).isEmpty())
        change(network, 5000)
        read()
        assertTrue(listeners(gps).isEmpty())
        assertEquals(1, listeners(network).size)
        assertFalse(bridge.accepts(2, network))
        assertTrue(bridge.accepts(1, network))
        assertFalse(bridge.accepts(1, gps))
        change(gps, 0)
        read()
        assertEquals(1, listeners(gps).size)
        assertEquals(1, listeners(network).size)
        val gpsListener = listeners(gps).single()
        change(network, Long.MAX_VALUE)
        read()
        assertTrue(listeners(network).isEmpty())
        assertSame(gpsListener, listeners(gps).single())
        change(gps, Long.MAX_VALUE)
        read()
        assertTrue(listeners(gps).isEmpty())
        bridge.close()
        change(gps, 1000)
        clock.idleFor(Duration.ofSeconds(12))
        assertEquals(0, pipe.size())
    }

    @Test fun android10FollowsTheShortestRemainingRequestThenStops() {
        val type = Class.forName("android.location.LocationRequest")
        val interval = type.getMethod("getInterval")
        val requests = mutableListOf<Any>()
        fun request(ms: Long) {
            val value = type.getMethod("create").invoke(null)!!
            type.getMethod("setInterval", Long::class.javaPrimitiveType).invoke(value, ms)
            requests.add(value)
        }
        request(90_000)
        request(250)
        assertEquals(1000L, ProviderDemand.shortestPeriod(requests, interval))
        requests.removeAt(1)
        assertEquals(90_000L, ProviderDemand.shortestPeriod(requests, interval))
        requests.clear()
        assertEquals(0L, ProviderDemand.shortestPeriod(requests, interval))
    }

    @Test fun renewalKeepsTheSameListenerAndAStalledBridgeExpires() {
        val host = session()
        host.apply(demand(1, 0))
        val original = listeners(gps).single()
        clock.idleFor(Duration.ofSeconds(7))
        host.apply(demand(1000, 0))
        clock.idleFor(Duration.ofSeconds(7))
        assertSame(original, listeners(gps).single())
        clock.idleFor(Duration.ofSeconds(4))
        assertTrue(listeners(gps).isEmpty())
    }

    @Test fun queuedSamplesCannotCrossAStopOrAnInstanceBoundary() {
        val a = session()
        val b = session()
        a.apply(demand(1000, 0))
        val first = listeners(gps).single()
        b.apply(demand(1000, 0))
        assertEquals(2, listeners(gps).size)
        first.onLocationChanged(Location(network))
        assertTrue(pending.isEmpty())
        first.onLocationChanged(Location(gps))
        assertTrue(pending.single()())
        a.stop()
        assertFalse(pending.single()())
        first.onLocationChanged(Location(gps))
        assertEquals(1, pending.size)
        assertEquals(1, listeners(gps).size)
        b.stop()
        assertTrue(listeners(gps).isEmpty())
    }

    @Test fun revocationBlocksRequestsAndDropsLateSamples() {
        val host = session()
        host.apply(demand(2000, 5000))
        allowed = false
        listeners(network).single().onLocationChanged(Location(network))
        host.apply(demand(1000, 1000))
        assertTrue(pending.isEmpty())
        assertTrue(listeners(gps).isEmpty() && listeners(network).isEmpty())
    }

    @Test fun legacyRecordsExcludePassiveAndHistoricalRequests() {
        fun records(entries: String) = ProviderDemand.activeRecords(
            ("  Location Listeners:\n      UpdateRecord[gps old]\n  Active Records by Provider:\n" +
                entries + "  Active GnssMeasurement Listeners:\n      UpdateRecord[network old]\n").reader().buffered())
        assertEquals(0, records("    passive:\n      UpdateRecord[passive sample]\n"))
        assertEquals(2, records("    network:\n      UpdateRecord[network sample]\n"))
        assertEquals(3, records("      UpdateRecord[network sample]\n      UpdateRecord[gps sample]\n"))
        assertThrows(java.io.IOException::class.java) {
            ProviderDemand.activeRecords("  Active Records by Provider:\n      UpdateRecord[gps ".reader().buffered())
        }
    }

    @Test fun onlyExplicitPositiveGenerationAndNonNegativePeriodsAreAccepted() {
        for (line in listOf("VB1 READY", "VB1 DEMAND 0 1000 0", "VB1 DEMAND 1 -1 0", "VB1 DEMAND 1 0",
            "VB1 DEMAND 1 0 nan", "VB1 DEMAND 1 1000 1000 extra")) assertNull(HostPosition.parse(line))
        assertEquals(0L, ProviderDemand.period(Long.MAX_VALUE))
        assertEquals(1000L, ProviderDemand.period(0))
        assertEquals(90_000L, ProviderDemand.period(90_000L))
        assertEquals(HostPosition.Request(1, 1000, 5000), demand(20, 5000))
    }
}
