package dev.n2k02.networkcore

/**
 * One scope for each controlled HTTP request. Metrics are actual complete
 * response-body payload only, not device traffic or even all bytes on the wire.
 * The default route is labelled DEFAULT, never guessed Wi-Fi/mobile.
 */
object ArneHttpDiagnostics {
    @JvmStatic fun sink(): ArneHttp.Diagnostics = sink(ArneDiagnostics.log)

    internal fun sink(telemetry: ArneTelemetry): ArneHttp.Diagnostics = object : ArneHttp.Diagnostics {
        private var attempt: ArneTelemetry.Attempt? = null
        override fun event(event: ArneHttp.Event) {
            val purpose = ArneTelemetry.Purpose.HTTP
            when (event.stage) {
                ArneHttp.Stage.START -> {
                    attempt?.close()
                    attempt = telemetry.begin(ArneTelemetry.Route.DEFAULT, purpose)
                    // Fixed, documented enum ordinal, never a caller-supplied string.
                    telemetry.event(ArneTelemetry.Event.OPEN, purpose,
                        ArneTelemetry.Reason.NONE, event.operation.ordinal.toLong())
                }
                ArneHttp.Stage.REDIRECT -> telemetry.event(ArneTelemetry.Event.HTTP_REDIRECT,
                    purpose, ArneTelemetry.Reason.NONE, event.status.toLong())
                ArneHttp.Stage.FINISH -> {
                    val a = attempt
                    attempt = null
                    if (event.receivedBytes > 0) a?.payload(event.receivedBytes)
                    a?.close()
                    telemetry.event(ArneTelemetry.Event.CLOSE, purpose,
                        reason(event.outcome, event.status), event.status.toLong())
                }
            }
        }
    }

    private fun reason(failure: ArneHttp.Failure, status: Int): ArneTelemetry.Reason = when(failure) {
        ArneHttp.Failure.NONE -> ArneTelemetry.Reason.NONE
        ArneHttp.Failure.INVALID_REQUEST -> ArneTelemetry.Reason.INVALID_REQUEST
        ArneHttp.Failure.POLICY -> ArneTelemetry.Reason.NETWORK_POLICY
        ArneHttp.Failure.CANCELLED -> ArneTelemetry.Reason.CANCELLED
        ArneHttp.Failure.DEADLINE -> ArneTelemetry.Reason.DEADLINE
        ArneHttp.Failure.TLS -> ArneTelemetry.Reason.TRUST
        ArneHttp.Failure.TIMEOUT -> ArneTelemetry.Reason.TIMEOUT
        ArneHttp.Failure.TRANSPORT -> ArneTelemetry.Reason.IO
        ArneHttp.Failure.INVALID_RESPONSE -> ArneTelemetry.Reason.INVALID_RESPONSE
        ArneHttp.Failure.TOO_LARGE -> ArneTelemetry.Reason.TOO_LARGE
        ArneHttp.Failure.REDIRECT_REJECTED -> ArneTelemetry.Reason.REDIRECT
        ArneHttp.Failure.HTTP_STATUS -> if (status == 429) ArneTelemetry.Reason.RATE_LIMIT
            else ArneTelemetry.Reason.HTTP_STATUS
    }
}
