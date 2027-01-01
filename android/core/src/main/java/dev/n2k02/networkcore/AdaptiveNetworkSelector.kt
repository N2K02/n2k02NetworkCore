package dev.n2k02.networkcore

/** Advisory shared selector: the host must revalidate route, permission, quota and
 * lifecycle before opening a connection. It never binds a process or requests a network. */
enum class AdaptiveRoute { UNAVAILABLE, DEFAULT, WIFI, MOBILE, DUAL }
enum class AdaptiveMode { SYSTEM_DEFAULT, AUTO, WIFI_ONLY, MOBILE_ONLY }
enum class AdaptiveReason {
    NO_ROUTE, USER_DEFAULT, USER_WIFI, USER_MOBILE, POLICY, QUOTA, METERED,
    COLD_START, WIFI_ADEQUATE, MEASURED_BENEFIT, HYSTERESIS, STALE, DEFAULT_PREFERRED,
    TRANSPORT_FAILURES, NATIVE_UNAVAILABLE
}
enum class AdaptiveOutcome { COMPLETE, TRANSPORT_FAILURE, IGNORED }
enum class AdaptiveBackend { RUST, CONSERVATIVE }

/** Explicit snapshot. Unknown capabilities should be supplied as false, restrictions as true.
 * DEFAULT is the ordinary OS-selected transport, not a way to bypass VPN/proxy.
 * allowMetered is separately supplied from the person's existing connection/data policy.
 * secondaryMayAcquire is only allowed for a user-authorized foreground task;
 * warmup is an advisory chance to use one already-needed payload segment, not a new probe.
 */
data class AdaptivePolicy(
    val mode: AdaptiveMode = AdaptiveMode.SYSTEM_DEFAULT,
    val defaultValidated: Boolean = false,
    val defaultMetered: Boolean = true,
    val wifiValidated: Boolean = false,
    val wifiMetered: Boolean = true,
    val mobileValidated: Boolean = false,
    val mobileRoaming: Boolean = true,
    val foreground: Boolean = false,
    val explicitRoutes: Boolean = false,
    val mobileConsent: Boolean = false,
    val dualConsent: Boolean = false,
    val parallelSupported: Boolean = false,
    val allowMetered: Boolean = false,
    val vpnOrProxy: Boolean = true,
    val dataSaver: Boolean = true,
    val powerSaver: Boolean = true,
    val thermalLimited: Boolean = true,
    val mobileMayReplace: Boolean = false,
    val secondaryMayAcquire: Boolean = false,
    val remainingMobileBytes: Long = 0,
    val requestedBytes: Long = 0,
    val targetKbps: Long = 0,
) {
    internal fun flags(): Long {
        var bits = 0L
        val values = booleanArrayOf(defaultValidated, defaultMetered, wifiValidated, wifiMetered,
            mobileValidated, mobileRoaming, foreground, explicitRoutes, mobileConsent, dualConsent,
            parallelSupported, allowMetered, vpnOrProxy, dataSaver, powerSaver, thermalLimited,
            mobileMayReplace, secondaryMayAcquire)
        values.forEachIndexed { i, value -> if (value) bits = bits or (1L shl i) }
        return bits
    }
}

data class AdaptiveDecision(
    val route: AdaptiveRoute,
    val reason: AdaptiveReason,
    val mobileSharePermille: Int,
    val warmSecondary: Boolean,
    val backend: AdaptiveBackend,
)

/** One instance per transfer/playback session. Only bounded completed payload evidence;
 * headerMillis is time to final response headers, not TCP RTT. No IDs, URLs or persistence.
 * Caller must reset at network generation changes; monotonic rollback also resets in Rust.
 */
class AdaptiveNetworkSelector {
    private val state = LongArray(27)
    private var native = RustCore.available
    @Synchronized fun reset() { state.fill(0L) }

    @Synchronized fun observe(
        route: AdaptiveRoute, bytes: Long, elapsedMs: Long, headerMs: Long, nowMs: Long,
        outcome: AdaptiveOutcome,
    ): Boolean {
        if (!native || bytes < 0 || elapsedMs < 0 || headerMs < 0 || nowMs < 0) return false
        return try { RustCore.adaptiveObserveNative(state, route.ordinal, bytes, elapsedMs, headerMs, nowMs, outcome.ordinal) }
        catch (_: LinkageError) { native = false; false }
    }

    @Synchronized fun choose(policy: AdaptivePolicy, nowMs: Long): AdaptiveDecision {
        if (!native || nowMs < 0 || policy.remainingMobileBytes < 0 || policy.requestedBytes < 0 || policy.targetKbps < 0)
            return fallback(policy)
        val packed = try {
            RustCore.adaptiveSelectNative(state, policy.mode.ordinal, policy.flags(),
                policy.remainingMobileBytes, policy.requestedBytes, policy.targetKbps, nowMs)
        } catch (_: LinkageError) { native = false; -1L }
        if (packed < 0 || packed shr 19 != 0L) return fallback(policy)
        val route = AdaptiveRoute.entries.getOrNull((packed and 15).toInt()) ?: return fallback(policy)
        val reason = AdaptiveReason.entries.getOrNull(((packed shr 4) and 15).toInt()) ?: return fallback(policy)
        val share = ((packed shr 8) and 1023).toInt()
        val warm = ((packed shr 18) and 1) != 0L
        if (share !in 0..500 || (share > 0 && route != AdaptiveRoute.DUAL) ||
            (warm && route != AdaptiveRoute.WIFI)) return fallback(policy)
        return AdaptiveDecision(route, reason, share, warm, AdaptiveBackend.RUST)
    }

    /** Missing/incompatible Rust never opens a new secondary route. Strict mode is
     * not silently replaced with a different network. */
    private fun fallback(p: AdaptivePolicy): AdaptiveDecision {
        val defaultOk = p.defaultValidated && (!p.defaultMetered || p.allowMetered)
        val explicitOk = p.foreground && p.explicitRoutes && !p.vpnOrProxy && !p.dataSaver &&
            !p.powerSaver && !p.thermalLimited
        val wifiOk = explicitOk && p.wifiValidated && (!p.wifiMetered || p.allowMetered)
        val route = when (p.mode) {
            AdaptiveMode.SYSTEM_DEFAULT -> if (defaultOk) AdaptiveRoute.DEFAULT else AdaptiveRoute.UNAVAILABLE
            AdaptiveMode.AUTO -> if (wifiOk) AdaptiveRoute.WIFI else if (defaultOk) AdaptiveRoute.DEFAULT else AdaptiveRoute.UNAVAILABLE
            AdaptiveMode.WIFI_ONLY -> if (wifiOk) AdaptiveRoute.WIFI else AdaptiveRoute.UNAVAILABLE
            AdaptiveMode.MOBILE_ONLY -> AdaptiveRoute.UNAVAILABLE
        }
        return AdaptiveDecision(route, AdaptiveReason.NATIVE_UNAVAILABLE, 0, false, AdaptiveBackend.CONSERVATIVE)
    }
}


/** Numeric-only admission on the existing native engine. On any missing or
 * incompatible native backend the host stays on Wi-Fi; no extra route opens. */
internal object UpdateShareAdmission {
    fun choose(scheduled:Long,reserved:Long,pending:Long,bytes:Long,remaining:Long,
        share:Int,warm:Boolean,inFlight:Boolean):Int {
        if(!RustCore.available || scheduled<0 || reserved<0 || pending<0 || bytes<=0 ||
            remaining<0 || share !in 0..500)return 0
        return try {
            val decision=RustCore.updateShareNative(scheduled,reserved,pending,bytes,remaining,share,warm,inFlight)
            if(decision==1 || decision==2 && warm && !inFlight)decision else 0
        } catch(_:LinkageError){0} catch(_:SecurityException){0}
    }
}
