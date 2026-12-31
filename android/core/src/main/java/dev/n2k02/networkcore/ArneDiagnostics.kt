package dev.n2k02.networkcore

import android.util.Log

/** Fixed, bounded technical metrics for Logcat; never persist them in application files. */
internal object ArneDiagnostics {
    val log = ArneTelemetry({ System.nanoTime() / 1_000_000 }, { true }) { Log.d("NetworkCore-ARNE",it) }
}
