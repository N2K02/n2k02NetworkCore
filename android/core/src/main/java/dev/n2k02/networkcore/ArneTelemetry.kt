package dev.n2k02.networkcore

import java.io.Closeable

/** Low-rate payload diagnostics, not TCP/air-interface byte or socket measurements.
 * One fixed bucket per route and purpose; overlapping attempts share busy wall time.
 * No caller-controlled strings, hostnames, URLs, IDs, credentials or exception messages. */
internal class ArneTelemetry(
    private val clock: () -> Long,
    private val enabled: () -> Boolean = { true },
    private val sink: (String) -> Unit,
) {
    enum class Route { DEFAULT, WIFI, MOBILE, EXPLICIT_UNKNOWN }
    enum class Purpose { PLAYBACK, PREFETCH, OFFLINE, PROBE, UPDATE, NATIVE, HTTP }
    enum class Event { FALLBACK, BLOCK, CACHE_HIT, CACHE_MISS, CACHE_STORE, PREFETCH_START, PREFETCH_END, PREFETCH_CANCEL, OPEN, CLOSE, WORKERS, HTTP_REDIRECT, ADAPTIVE_WIFI, ADAPTIVE_MOBILE, ADAPTIVE_DUAL }
    enum class Reason { NONE, DISABLED, PRIVATE, MODE, UNAVAILABLE, QUOTA, BUSY, UNSUPPORTED, RANGE_REJECTED, IO, POLICY_CHANGED, POWER_SAVE, THERMAL, NETWORK_POLICY, REDIRECT, RATE_LIMIT, TRUST, TLS, CANCELLED, INELIGIBLE, NOT_READY, BUDGET, CACHE_ERROR, RETRY, HTTP_STATUS, INVALID_RESPONSE, TOO_LARGE, TIMEOUT, DEADLINE, INVALID_REQUEST, COLD_START, WIFI_ADEQUATE, MEASURED_BENEFIT, HYSTERESIS, STALE, TRANSPORT_FAILURES }
    private class Bucket {
        var active = 0
        var bytes = 0L
        var windowBytes = 0L
        var busyMs = 0L
        var since = 0L
        var last = Long.MIN_VALUE
        var dirty = false
    }
    private val buckets = Array(Route.entries.size * Purpose.entries.size) { Bucket() }
    private class EventBucket(val purpose:Purpose,val event:Event,val reason:Reason) {
        var last=Long.MIN_VALUE
        var pendingCount=0L
        var pendingValue=0L
        var totalCount=0L
        var totalValue=0L
        var latest=0L
    }
    private val eventBuckets = arrayOfNulls<EventBucket>(Purpose.entries.size * Event.entries.size * Reason.entries.size)
    private var lastPool = Long.MIN_VALUE
    private var pendingPool: Pair<Int,Int>? = null
    private var epoch = 0L
    private var privateState = false
    private fun allowed(): Boolean {
        if (enabled()) { privateState = false; return true }
        if (!privateState) {
            privateState = true; epoch++
            buckets.indices.forEach { buckets[it] = Bucket() }
            eventBuckets.fill(null); pendingPool=null; lastPool=Long.MIN_VALUE
        }
        return false
    }
    private fun key(route: Route, purpose: Purpose) = route.ordinal * Purpose.entries.size + purpose.ordinal
    private fun settle(b: Bucket, now: Long) {
        if (b.active > 0) b.busyMs = (b.busyMs + (now - b.since).coerceAtLeast(0)).coerceAtMost(Long.MAX_VALUE / 8)
        b.since = now
    }
    private fun emit(line: String) { runCatching { sink(line) } }
    private fun due(last: Long, now: Long) = last == Long.MIN_VALUE || now - last >= INTERVAL_MS
    private fun report(route: Route, purpose: Purpose, b: Bucket, now: Long, force: Boolean = false) {
        if (!b.dirty || (!force && !due(b.last, now))) return
        settle(b, now)
        val kbps = if (b.busyMs > 0) b.windowBytes.coerceAtMost(Long.MAX_VALUE / 8) * 8 / b.busyMs else 0L
        emit("event=sample route=${route.name} purpose=${purpose.name} active_requests=${b.active} payload_total=${b.bytes} payload_window=${b.windowBytes} busy_ms=${b.busyMs} payload_kbps=$kbps")
        b.windowBytes = 0; b.busyMs = 0; b.last = now; b.dirty = false
    }
    @Synchronized fun begin(route: Route, purpose: Purpose): Attempt {
        val accepted = allowed()
        if (accepted) {
            val now = clock(); val b = buckets[key(route,purpose)]
            settle(b,now); b.active++; b.dirty = true
        }
        return Attempt(this,route,purpose,epoch,accepted)
    }
    @Synchronized private fun consumed(a: Attempt, n: Int) {
        if (!allowed() || !a.tracked || a.generation != epoch || a.closed || n <= 0) return
        val b = buckets[key(a.route,a.purpose)]; val now=clock()
        settle(b,now)
        b.bytes = (b.bytes.coerceAtMost(Long.MAX_VALUE-n) + n)
        b.windowBytes = (b.windowBytes.coerceAtMost(Long.MAX_VALUE-n) + n); b.dirty=true
        // Do not emit a zero-duration/infinite first rate; the first sample follows actual time.
        if (b.busyMs >= 1000) report(a.route,a.purpose,b,now)
    }
    @Synchronized private fun ended(a: Attempt) {
        if (a.closed) return
        a.closed = true
        if (!allowed() || !a.tracked || a.generation != epoch) return
        val b=buckets[key(a.route,a.purpose)]; val now=clock()
        settle(b,now); b.active=(b.active-1).coerceAtLeast(0); b.dirty=true
        report(a.route,a.purpose,b,now)
    }
    /** Controlled enum/numeric fields only. Coalesce repeated events by fixed key. */
    @Synchronized fun event(event: Event, purpose: Purpose, reason: Reason = Reason.NONE, value: Long = 0) {
        if (!allowed()) return
        val index=(purpose.ordinal * Event.entries.size + event.ordinal) * Reason.entries.size + reason.ordinal
        val now=clock()
        val b=eventBuckets[index] ?: EventBucket(purpose,event,reason).also{eventBuckets[index]=it}
        val count=value.coerceAtLeast(0)
        b.latest=count
        b.pendingCount=add(b.pendingCount,1);b.totalCount=add(b.totalCount,1)
        b.pendingValue=add(b.pendingValue,count);b.totalValue=add(b.totalValue,count)
        reportEvent(b,now)
    }
    private fun add(a:Long,b:Long)=a.coerceAtMost(Long.MAX_VALUE-b)+b
    private fun reportEvent(b:EventBucket,now:Long,force:Boolean=false) {
        if(b.pendingCount==0L||(!force&&!due(b.last,now)))return
        emit("event=${b.event.name} purpose=${b.purpose.name} reason=${b.reason.name} value=${b.latest} count_window=${b.pendingCount} value_window=${b.pendingValue} count_total=${b.totalCount} value_total=${b.totalValue}")
        b.last=now;b.pendingCount=0;b.pendingValue=0
    }
    /** Actual managed native TLS socket gauges, not platform connection guesses. */
    @Synchronized fun nativePool(active:Int,idle:Int){
        if(!allowed() || active !in 0..512 || idle !in 0..64 || active+idle>512)return
        pendingPool=active to idle
        reportPool(clock())
    }
    private fun reportPool(now:Long,force:Boolean=false){
        val (active,idle)=pendingPool?:return
        if(!force&&!due(lastPool,now))return
        emit("event=native_pool active_connections=$active idle_connections=$idle scope=managed_tls_lab")
        pendingPool=null;lastPool=now
    }
    @Synchronized fun flush(force: Boolean = false) {
        if (!allowed()) return
        val now=clock()
        for (route in Route.entries) for (purpose in Purpose.entries)
            report(route,purpose,buckets[key(route,purpose)],now,force)
        eventBuckets.forEach{it?.let{reportEvent(it,now,force)}}
        reportPool(now,force)
    }
    class Attempt internal constructor(
        private val owner: ArneTelemetry, internal val route: Route, internal val purpose: Purpose,
        internal val generation: Long, internal val tracked: Boolean,
    ) : Closeable {
        internal var closed=false
        fun payload(n: Int) = owner.consumed(this,n)
        override fun close() = owner.ended(this)
    }
    private companion object { const val INTERVAL_MS = 5_000L }
}
