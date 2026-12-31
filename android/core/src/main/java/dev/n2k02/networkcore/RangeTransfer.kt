package dev.n2k02.networkcore

import android.net.Network
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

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
              policyCheck: () -> Unit = {}): File {
        require(url.protocol.equals("https", true) && url.userInfo == null)
        require(span.end <= total && etag.length in 2..1024)
        require(stagingDirectory.isDirectory)
        cancellation.check()
        policyCheck()
        val connection = network.openConnection(url) as? HttpsURLConnection
            ?: throw IOException("HTTPS connection required")
        var output: File? = null
        try {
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
            if (!RustCore.validate(status, range, length, encoding, span.start,
                    span.end, total, actualTag, etag)) throw IOException("Invalid range response")
            cancellation.check()
            val file = File.createTempFile("n2-range-", ".part", stagingDirectory)
            output = file
            FileOutputStream(file).use { stream ->
                connection.inputStream.use { input ->
                    copyExact(input, stream, span.length) { cancellation.check(); policyCheck() }
                }
                cancellation.check()
                stream.fd.sync()
            }
            cancellation.check()
            policyCheck()
            output = null
            return file
        } finally {
            output?.delete()
            cancellation.detach(connection)
            connection.disconnect()
        }
    }
}
