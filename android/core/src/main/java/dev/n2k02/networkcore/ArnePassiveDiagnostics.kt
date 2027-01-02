package dev.n2k02.networkcore

import android.util.Log

/** A passive aggregate estimate supplied by Android counters; not transfer payload.
 * No route handles, interface names, UID stats, identifiers or extra Android reads. */
class ArnePassiveDiagnostics internal constructor(
    private val clock: () -> Long,
    private val sink: (String) -> Unit,
) {
    constructor() : this({ System.nanoTime() / 1_000_000 }, { Log.d("NetworkCore-ARNE", it) })
    private var last: Long? = null
    @Synchronized fun record(reading: ArnePassiveMeter.Reading) {
        val now = clock()
        val previous = last
        if (previous != null && now >= previous && now - previous < 5_000) return
        last = now
        fun rate(value: Double): Long = if (value.isFinite()) value.coerceAtLeast(0.0).toLong() else -1L
        runCatching {
            sink("event=passive_meter source=android_total_counters estimate=true state=${reading.state.name}" +
                " down_bps=${rate(reading.downBps)} up_bps=${rate(reading.upBps)} window_ms=${reading.windowMs}")
        }
    }
}
