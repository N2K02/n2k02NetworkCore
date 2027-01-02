package dev.n2k02.networkcore

import org.junit.Assert.*
import org.junit.Test

class ArneControlledDiagnosticsTest {
    @Test fun policyRejectionUsesTypedDefaultRouteAndNoSecrets() {
        val lines = mutableListOf<String>()
        var time = 100L
        val telemetry = ArneTelemetry({ time++ }, { true }, lines::add)
        val request = ArneHttp.Request.post("https://fixture.invalid/secret?key=data",
            ArneHttp.Hosts.exact("fixture.invalid"), ArneHttp.Operation.RELAY_REGISTER,
            mapOf("Authorization" to "Bearer synthetic-private"),
            byteArrayOf(1,2,3), ArneHttp.Limits(2048,2048,160,100,100,1000,0))
        val result = ArneHttp().execute(request, ArneHttp.Cancellation(), { false },
            ArneHttpDiagnostics.sink(telemetry))
        assertEquals(ArneHttp.Failure.POLICY, result.failure)
        val joined=lines.joinToString("\n")
        assertTrue(joined.contains("event=OPEN purpose=HTTP"))
        assertTrue(joined.contains("route=DEFAULT purpose=HTTP"))
        assertTrue(joined.contains("event=CLOSE purpose=HTTP reason=NETWORK_POLICY"))
        assertFalse(joined.contains("fixture.invalid"))
        assertFalse(joined.contains("synthetic-private"))
        assertFalse(joined.contains("secret?"))
        assertTrue(joined.contains("payload_total=0"))
    }

    @Test fun passiveLogsRateLimitedAndLabelAndroidCounterEstimate() {
        var now=0L
        val lines=mutableListOf<String>()
        val diag=ArnePassiveDiagnostics({now},lines::add)
        val window=ArnePassiveMeter.Window()
        val route=ArnePassiveMeter.Route(987654321L,true,false)
        assertNull(window.sample(route,0,0,now))
        now=1000L
        diag.record(window.sample(route,1000,500,now))
        now=2000L
        diag.record(window.sample(route,2000,1000,now))
        assertEquals(1,lines.size)
        now=6000L
        diag.record(window.sample(route,-1,1000,now))
        assertEquals(2,lines.size)
        assertTrue(lines[0].contains("source=android_total_counters estimate=true"))
        assertTrue(lines[0].contains("down_bps=8000 up_bps=4000"))
        assertTrue(lines[1].contains("state=UNSUPPORTED down_bps=-1 up_bps=-1"))
        assertFalse(lines.joinToString().contains("987654321"))
    }
}
