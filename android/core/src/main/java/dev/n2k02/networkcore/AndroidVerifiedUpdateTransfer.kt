package dev.n2k02.networkcore

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities as Caps
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.io.IOException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** Open only for an explicit foreground update action after user consent. Execute on an I/O worker. */
object AndroidVerifiedUpdateTransfer {
    fun open(
        context: Context,
        request: VerifiedUpdateRequest,
        foregroundAllowed: () -> Boolean,
    ): VerifiedUpdateSession {
        val cancel = UpdateCancel()
        val routes = AndroidUpdateRoutes(context.applicationContext, request, foregroundAllowed, cancel)
        val validation = object : UpdateValidation {
            override val available get() = RustCore.available
            override fun range(status: Int, range: String, length: Long, encoding: String,
                start: Long, end: Long, total: Long, tag: String, expectedTag: String): Boolean =
                StreamingPlanner.validRange(status, range, length, encoding, start, end, total, tag, expectedTag)
            override fun hash(file: java.io.File): String = digest(file)
        }
        return VerifiedUpdateTransfer(request, routes, validation, cancel)
    }
}

private class AndroidUpdateRoutes(
    private val app: Context,
    private val request: VerifiedUpdateRequest,
    private val foreground: () -> Boolean,
    private val cancel: UpdateCancel,
) : UpdateRoutes {
    private val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
    private val pm = requireNotNull(app.getSystemService(PowerManager::class.java))
    private val lock = Any()
    private val cleanup = mutableListOf<() -> Unit>()
    private val ready = CountDownLatch(1)
    private val mobileBudget = MobileBudget(app)
    private val stats = ConcurrentHashMap<HttpsURLConnection, ArneTelemetry.Attempt>()
    @Volatile private var wifi: Network? = null
    @Volatile private var mobile: Network? = null
    @Volatile private var mobileRequested = false
    @Volatile private var mobileUsed = false
    @Volatile private var closed = false
    private val adaptive = AdaptiveNetworkSelector()
    private val adaptiveLock = Any()
    private var scheduledPayload = 0L
    private var mobileReservedLocal = 0L
    private var pendingMobile = 0L
    private var warmupInFlight = false
    private var quotaExhausted = false
    private val mobileEnabled = request.dailyMobileBytes > 0 && request.monthlyMobileBytes > 0

    private fun globallyAllowed(): Boolean = try {
        if (closed || cancel.stopped() || !foreground() || pm.isPowerSaveMode ||
            cm.restrictBackgroundStatus != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED ||
            (Build.VERSION.SDK_INT >= 29 && pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE)) false
        else {
            val default = cm.activeNetwork
            val c = cm.getNetworkCapabilities(default)
            default != null && c != null && !c.hasTransport(Caps.TRANSPORT_VPN) &&
                c.hasCapability(Caps.NET_CAPABILITY_NOT_VPN) && cm.defaultProxy == null &&
                cm.allNetworks.none { cm.getNetworkCapabilities(it)?.hasTransport(Caps.TRANSPORT_VPN) == true }
        }
    } catch (_: RuntimeException) { false }

    private fun eligible(network: Network?, route: UpdateRoute): Boolean = try {
        if (network == null) false
        else {
            val c = cm.getNetworkCapabilities(network)
            c != null && c.hasCapability(Caps.NET_CAPABILITY_VALIDATED) &&
                c.hasCapability(Caps.NET_CAPABILITY_INTERNET) &&
                c.hasCapability(Caps.NET_CAPABILITY_NOT_VPN) && !c.hasTransport(Caps.TRANSPORT_VPN) &&
                cm.getLinkProperties(network)?.httpProxy == null &&
                when (route) {
                    UpdateRoute.WIFI -> c.hasTransport(Caps.TRANSPORT_WIFI) &&
                        c.hasCapability(Caps.NET_CAPABILITY_NOT_METERED) &&
                        network == cm.activeNetwork
                    UpdateRoute.MOBILE -> c.hasTransport(Caps.TRANSPORT_CELLULAR) &&
                        c.hasCapability(Caps.NET_CAPABILITY_NOT_ROAMING) && Build.VERSION.SDK_INT >= 29
                }
        }
    } catch (_: RuntimeException) { false }

    override fun permitted(route: UpdateRoute): Boolean =
        globallyAllowed() && eligible(wifi, UpdateRoute.WIFI) &&
            (route == UpdateRoute.WIFI || mobileEnabled && eligible(mobile, UpdateRoute.MOBILE))

    private fun evaluate() {
        if (!closed && (!permitted(UpdateRoute.WIFI) ||
                mobileUsed && !permitted(UpdateRoute.MOBILE))) cancel.revoke()
    }

    private val defaults = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = evaluate()
        override fun onLost(network: Network) = evaluate()
        override fun onCapabilitiesChanged(network: Network, caps: Caps) = evaluate()
        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = evaluate()
    }
    private val cellCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: Caps) {
            if (closed || cancel.stopped()) return
            if (mobileUsed && mobile != network) { cancel.revoke(); ready.countDown(); return }
            if (globallyAllowed() && eligible(network, UpdateRoute.MOBILE)) {
                mobile = network; ready.countDown()
            } else if (mobile == network && mobileUsed) cancel.revoke()
        }
        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = evaluate()
        override fun onLost(network: Network) {
            if (mobile == network) {
                if (mobileUsed) cancel.revoke()
                else mobile = null
            }
            ready.countDown()
        }
        override fun onUnavailable() { ready.countDown() }
    }
    private val policyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = evaluate()
    }
    private fun register(start: () -> Unit, stop: () -> Unit) = synchronized(lock) {
        if (closed || cancel.stopped()) throw IOException("Update route closed")
        start()
        cleanup += stop
    }

    @SuppressLint("MissingPermission")
    override fun prepare(): Boolean {
        if (!globallyAllowed()) return false
        wifi = cm.activeNetwork
        if (!eligible(wifi, UpdateRoute.WIFI)) return false
        return try {
            register({ cm.registerDefaultNetworkCallback(defaults) }, { cm.unregisterNetworkCallback(defaults) })
            if (Build.VERSION.SDK_INT >= 29) {
                val listener = PowerManager.OnThermalStatusChangedListener { evaluate() }
                register({ pm.addThermalStatusListener(listener) }, { pm.removeThermalStatusListener(listener) })
            }
            val filter = IntentFilter().apply {
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                addAction(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED)
            }
            register({
                if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(policyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                else @Suppress("DEPRECATION") app.registerReceiver(policyReceiver, filter)
            }, { app.unregisterReceiver(policyReceiver) })
            permitted(UpdateRoute.WIFI)
        } catch (_: Exception) { false }
    }

    /** Acquire CELLULAR only after the first validated range is eligible and a budget exists. */
    @SuppressLint("MissingPermission")
    private fun acquireMobile(): Network? {
        if (!mobileEnabled || Build.VERSION.SDK_INT < 29 || !permitted(UpdateRoute.WIFI)) return null
        synchronized(lock) {
            if (closed || cancel.stopped()) return null
            if (!mobileRequested) {
                mobileRequested = true
                try {
                    val req = NetworkRequest.Builder().addTransportType(Caps.TRANSPORT_CELLULAR)
                        .addCapability(Caps.NET_CAPABILITY_INTERNET)
                        .addCapability(Caps.NET_CAPABILITY_NOT_VPN).build()
                    cm.requestNetwork(req, cellCallback, 5000)
                    cleanup += { cm.unregisterNetworkCallback(cellCallback) }
                } catch (_: RuntimeException) { ready.countDown() }
            }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        while (System.nanoTime() < deadline && !cancel.stopped() && permitted(UpdateRoute.WIFI)) {
            if (eligible(mobile, UpdateRoute.MOBILE)) return mobile
            if (ready.await(100, TimeUnit.MILLISECONDS)) return mobile?.takeIf { eligible(it, UpdateRoute.MOBILE) }
        }
        return null
    }

    override fun choose(index: Int, bytes: Long): UpdateRoute {
        if (!mobileEnabled || !permitted(UpdateRoute.WIFI)) return UpdateRoute.WIFI
        val warm = synchronized(adaptiveLock) {
            if (bytes <= 0 || scheduledPayload > Long.MAX_VALUE - bytes) return UpdateRoute.WIFI
            scheduledPayload += bytes
            val remaining = if (quotaExhausted) 0 else
                (minOf(request.dailyMobileBytes, request.monthlyMobileBytes) -
                    mobileReservedLocal - pendingMobile).coerceAtLeast(0)
            val decision = adaptive.choose(AdaptivePolicy(
                mode = AdaptiveMode.AUTO, wifiValidated = true, wifiMetered = false,
                mobileValidated = eligible(mobile, UpdateRoute.MOBILE),
                mobileRoaming = mobile != null && !eligible(mobile, UpdateRoute.MOBILE),
                foreground = true, explicitRoutes = true, mobileConsent = mobileEnabled,
                dualConsent = mobileEnabled, parallelSupported = request.maxWorkers > 1,
                allowMetered = mobileEnabled, vpnOrProxy = false, dataSaver = false,
                powerSaver = false, thermalLimited = false, mobileMayReplace = false,
                secondaryMayAcquire = !mobileRequested && Build.VERSION.SDK_INT >= 29,
                remainingMobileBytes = remaining, requestedBytes = bytes,
            ), SystemClock.elapsedRealtime())
            val reason = when (decision.reason) {
                AdaptiveReason.COLD_START -> ArneTelemetry.Reason.COLD_START
                AdaptiveReason.WIFI_ADEQUATE -> ArneTelemetry.Reason.WIFI_ADEQUATE
                AdaptiveReason.MEASURED_BENEFIT -> ArneTelemetry.Reason.MEASURED_BENEFIT
                AdaptiveReason.HYSTERESIS -> ArneTelemetry.Reason.HYSTERESIS
                AdaptiveReason.STALE -> ArneTelemetry.Reason.STALE
                AdaptiveReason.TRANSPORT_FAILURES -> ArneTelemetry.Reason.TRANSPORT_FAILURES
                AdaptiveReason.QUOTA -> ArneTelemetry.Reason.QUOTA
                AdaptiveReason.POLICY, AdaptiveReason.METERED -> ArneTelemetry.Reason.NETWORK_POLICY
                else -> ArneTelemetry.Reason.UNAVAILABLE
            }
            ArneDiagnostics.log.event(if (decision.route == AdaptiveRoute.DUAL)
                ArneTelemetry.Event.ADAPTIVE_DUAL else ArneTelemetry.Event.ADAPTIVE_WIFI,
                ArneTelemetry.Purpose.UPDATE, reason, decision.mobileSharePermille.toLong())
            // Native checks the cumulative share, including reserved and in-flight
            // bytes, without overflow. The durable budget below still authorizes I/O.
            val admission = UpdateShareAdmission.choose(scheduledPayload,mobileReservedLocal,pendingMobile,
                bytes,remaining,decision.mobileSharePermille,decision.warmSecondary,warmupInFlight)
            if (admission == 0) return UpdateRoute.WIFI
            val isWarm = admission == 2
            pendingMobile += bytes
            if (isWarm) warmupInFlight = true
            isWarm
        }
        var reserved = false
        try {
            val cell = acquireMobile() ?: return UpdateRoute.WIFI
            synchronized(lock) {
                if (!permitted(UpdateRoute.WIFI) || !eligible(cell, UpdateRoute.MOBILE) || cell != mobile)
                    return UpdateRoute.WIFI
                // Durable cap remains authoritative; no refund on failure.
                reserved = runCatching {
                    mobileBudget.reserve(bytes, request.dailyMobileBytes, request.monthlyMobileBytes)
                }.getOrDefault(false)
                if (!reserved) {
                    synchronized(adaptiveLock) { quotaExhausted = true }
                    ArneDiagnostics.log.event(ArneTelemetry.Event.FALLBACK, ArneTelemetry.Purpose.UPDATE, ArneTelemetry.Reason.QUOTA)
                    return UpdateRoute.WIFI
                }
                mobileUsed = true
                ArneDiagnostics.log.event(ArneTelemetry.Event.ADAPTIVE_MOBILE,ArneTelemetry.Purpose.UPDATE,
                    if (warm) ArneTelemetry.Reason.COLD_START else ArneTelemetry.Reason.MEASURED_BENEFIT)
                return UpdateRoute.MOBILE
            }
        } finally {
            synchronized(adaptiveLock) {
                pendingMobile -= bytes
                if (reserved) mobileReservedLocal += bytes
                else if (warm) warmupInFlight = false
            }
        }
    }

    override fun observeSegment(route: UpdateRoute, bytes: Long, elapsedMs: Long, headerMs: Long, outcome: VerifiedUpdateOutcome) {
        synchronized(adaptiveLock) {
            if (route == UpdateRoute.MOBILE) warmupInFlight = false
            adaptive.observe(if (route == UpdateRoute.WIFI) AdaptiveRoute.WIFI else AdaptiveRoute.MOBILE,
                bytes, elapsedMs, headerMs, SystemClock.elapsedRealtime(), when (outcome) {
                    VerifiedUpdateOutcome.Complete -> AdaptiveOutcome.COMPLETE
                    VerifiedUpdateOutcome.RetryableTransport -> AdaptiveOutcome.TRANSPORT_FAILURE
                    else -> AdaptiveOutcome.IGNORED
                })
        }
    }

    override fun open(route: UpdateRoute, url: URL): HttpsURLConnection {
        if (!permitted(route)) { cancel.revoke(); throw IOException("Update route revoked") }
        val network = if (route == UpdateRoute.WIFI) wifi else mobile
        val c = network?.openConnection(url) as? HttpsURLConnection ?: throw IOException("HTTPS required")
        try {
            if (!permitted(route)) { cancel.revoke(); throw IOException("Update route revoked") }
            stats[c] = ArneDiagnostics.log.begin(
                if (route == UpdateRoute.WIFI) ArneTelemetry.Route.WIFI else ArneTelemetry.Route.MOBILE,
                ArneTelemetry.Purpose.UPDATE,
            )
            return c
        } catch (e: Exception) { c.disconnect(); throw e }
    }
    override fun payload(connection: HttpsURLConnection, bytes: Int) { stats[connection]?.payload(bytes) }
    override fun detach(connection: HttpsURLConnection) { stats.remove(connection)?.close() }

    override fun close() {
        val actions = synchronized(lock) {
            if (closed) return
            closed = true
            cleanup.toList().asReversed().also { cleanup.clear() }
        }
        ready.countDown()
        actions.forEach { runCatching(it).getOrNull() }
        stats.values.forEach { it.close() }; stats.clear()
        ArneDiagnostics.log.flush(true)
    }
}
