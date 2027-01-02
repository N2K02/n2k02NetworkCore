package dev.n2k02.networkcore

import android.net.Network
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import dev.n2k02.networkcore.ArneTelemetry.*

/**
 * One explicit-network HTTPS request, opt-in by the host.
 * Call off the UI thread. Output is an unpublished, caller-owned staging file.
 * No redirects, custom trust managers, credentials, or fallback to other networks.
 */
class TransferCancellation : Closeable {
    private val lock = Any()
    private var closed = false
    private val active = mutableSetOf<HttpsURLConnection>()
    internal fun attach(c: HttpsURLConnection) = synchronized(lock) {
        if (closed) throw IOException("Transfer cancelled")
        if (active.size >= 32) throw IOException("Too many active connections")
        active.add(c)
    }
    internal fun detach(c: HttpsURLConnection) { synchronized(lock) { active.remove(c) } }
    fun check() { synchronized(lock) { if (closed) throw IOException("Transfer cancelled") } }
    override fun close() {
        val connections = synchronized(lock) {
            closed = true
            active.toList().also { active.clear() }
        }
        connections.forEach { runCatching { it.disconnect() } }
    }
}

object RangeTransfer {
    /**
     * The host must obtain and monitor a validated Network, enforce VPN/proxy,
     * data budget and metering policy, and close cancellation on policy change.
     * This method alone is not authorization to use mobile data.
     * The staging directory must be private and exclusively host-owned.
     */
    fun fetch(network: Network, url: URL, span: ByteSpan, total: Long, etag: String,
              stagingDirectory: File, cancellation: TransferCancellation,
              policyCheck: () -> Unit = {}): File =
        fetchMeasured(network,url,span,total,etag,stagingDirectory,cancellation,
            Route.EXPLICIT_UNKNOWN,policyCheck)

    /** A known network role supplied only by the session that binds that network. */
    internal fun fetchMeasured(network: Network, url: URL, span: ByteSpan, total: Long, etag: String,
              stagingDirectory: File, cancellation: TransferCancellation, route: Route,
              policyCheck: () -> Unit): File {
        require(url.protocol.equals("https", true) && url.userInfo == null)
        require(span.end <= total && etag.length in 2..1024)
        require(stagingDirectory.isDirectory)
        if(!RustCore.available) {
            ArneDiagnostics.log.event(Event.BLOCK,Purpose.UPDATE,Reason.UNAVAILABLE)
            throw IOException("Native range validation unavailable")
        }
        cancellation.check()
        policyCheck()
        val stats = ArneDiagnostics.log.begin(route,Purpose.UPDATE)
        var opened: HttpsURLConnection? = null
        var output: File? = null
        try {
            val connection = network.openConnection(url) as? HttpsURLConnection
                ?: throw IOException("HTTPS connection required")
            opened = connection
            cancellation.attach(connection)
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.useCaches = false
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Range", "bytes=${span.start}-${span.end - 1}")
            connection.setRequestProperty("If-Range", etag)
            cancellation.check()
            policyCheck()
            val status = connection.responseCode
            if (status in 300..399) ArneDiagnostics.log.event(Event.BLOCK,Purpose.UPDATE,Reason.REDIRECT)
            if (status == 429 || status == 403) ArneDiagnostics.log.event(Event.BLOCK,Purpose.UPDATE,Reason.RATE_LIMIT)
            fun header(name: String): String? {
                val values = connection.headerFields.entries
                    .filter { it.key?.equals(name, true) == true }.flatMap { it.value }
                if (values.size > 1) throw IOException("Duplicate response header")
                return values.singleOrNull()
            }
            val range = header("Content-Range") ?: ""
            val length = header("Content-Length")?.toLongOrNull() ?: -1L
            val encoding = header("Content-Encoding") ?: ""
            val actualTag = header("ETag") ?: ""
            if (!StreamingPlanner.validRange(status, range, length, encoding, span.start,
                    span.end, total, actualTag, etag)) {
                ArneDiagnostics.log.event(Event.BLOCK,Purpose.UPDATE,Reason.RANGE_REJECTED)
                throw IOException("Invalid range response")
            }
            cancellation.check()
            val file = File.createTempFile("n2-range-", ".part", stagingDirectory)
            output = file
            FileOutputStream(file).use { stream ->
                connection.inputStream.use { input ->
                    copyExact(input, stream, span.length, stats::payload) { cancellation.check(); policyCheck() }
                }
                cancellation.check()
                stream.fd.sync()
            }
            cancellation.check()
            policyCheck()
            output = null
            return file
        } catch (e: Exception) {
            ArneDiagnostics.log.event(Event.BLOCK,Purpose.UPDATE,when(e){
                is SSLException -> Reason.TLS
                else -> Reason.IO
            })
            throw e
        } finally {
            output?.delete()
            opened?.let { cancellation.detach(it); runCatching { it.disconnect() } }
            stats.close()
        }
    }
}
