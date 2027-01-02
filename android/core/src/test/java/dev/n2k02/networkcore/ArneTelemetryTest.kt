package dev.n2k02.networkcore

import org.junit.Assert.*
import org.junit.Test

class ArneTelemetryTest {
    @Test fun overlappingRequestsUseBusyWallTimeAndExplicitRoutes() {
        var now=0L
        val lines=mutableListOf<String>()
        val t=ArneTelemetry({now},{true},lines::add)
        val a=t.begin(ArneTelemetry.Route.WIFI,ArneTelemetry.Purpose.PLAYBACK)
        val b=t.begin(ArneTelemetry.Route.WIFI,ArneTelemetry.Purpose.PLAYBACK)
        val c=t.begin(ArneTelemetry.Route.MOBILE,ArneTelemetry.Purpose.PLAYBACK)
        now=1000; a.payload(1000)
        b.payload(1000); c.payload(500)
        now=2000; a.close(); a.close(); b.close(); c.close()
        t.flush(true)
        assertTrue(lines.any{it.contains("route=WIFI") && it.contains("active_requests=0") && it.contains("payload_total=2000")})
        assertTrue(lines.any{it.contains("route=MOBILE") && it.contains("payload_total=500")})
        assertTrue(lines.any{it.contains("route=WIFI") && it.contains("active_requests=2") && it.contains("busy_ms=1000") && it.contains("payload_kbps=8")})
    }
    @Test fun noStringsFromCallersAndBoundedEventRate() {
        var now=0L
        val lines=mutableListOf<String>(); val t=ArneTelemetry({now},{true},lines::add)
        repeat(1000) { t.event(ArneTelemetry.Event.FALLBACK,ArneTelemetry.Purpose.PLAYBACK,ArneTelemetry.Reason.THERMAL) }
        assertEquals(1,lines.size)
        assertTrue(lines.single().startsWith("event=FALLBACK purpose=PLAYBACK reason=THERMAL value=0"))
        now=5000; t.event(ArneTelemetry.Event.FALLBACK,ArneTelemetry.Purpose.PLAYBACK,ArneTelemetry.Reason.THERMAL)
        assertEquals(2,lines.size)
        assertTrue(lines.last().contains("count_window=1000") && lines.last().contains("count_total=1001"))
    }
    @Test fun cacheHitsAggregateWithoutPerReadLogging() {
        var now=0L
        val lines=mutableListOf<String>(); val t=ArneTelemetry({now},{true},lines::add)
        repeat(100) {t.event(ArneTelemetry.Event.CACHE_HIT,ArneTelemetry.Purpose.PLAYBACK,value=200)}
        assertEquals(1,lines.size)
        now=5000;t.flush()
        assertEquals(2,lines.size)
        assertTrue(lines.last().contains("count_total=100")&&lines.last().contains("value_total=20000"))
    }
    @Test fun privateModeClearsStateAndDoesNotReviveOldAttempt() {
        var now=0L; var enabled=true
        val lines=mutableListOf<String>(); val t=ArneTelemetry({now},{enabled},lines::add)
        val a=t.begin(ArneTelemetry.Route.DEFAULT,ArneTelemetry.Purpose.PLAYBACK)
        enabled=false; a.payload(500); t.flush(true); assertTrue(lines.isEmpty())
        enabled=true; now=6000; a.payload(500); a.close(); t.flush(true)
        assertTrue(lines.isEmpty())
    }
    @org.junit.Test fun nativePoolGaugesAreBoundedAndCoalesced(){
        var now=0L
        val lines=mutableListOf<String>()
        val t=ArneTelemetry({now},{true},{lines.add(it)})
        t.nativePool(2,1)
        t.nativePool(3,2)
        t.nativePool(-1,0)
        org.junit.Assert.assertEquals(1,lines.size)
        org.junit.Assert.assertTrue(lines.single().contains("active_connections=2 idle_connections=1"))
        now=5000L
        t.flush()
        org.junit.Assert.assertTrue(lines.last().contains("active_connections=3 idle_connections=2"))
        t.nativePool(0,0)
        t.flush(true)
        org.junit.Assert.assertTrue(lines.last().contains("active_connections=0 idle_connections=0"))
    }
}
