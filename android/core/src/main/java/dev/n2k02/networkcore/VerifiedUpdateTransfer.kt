package dev.n2k02.networkcore

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.nio.channels.FileChannel
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/** Finite file transport. Android's platform HTTPS performs all connection/certificate checks. */
class VerifiedUpdateRequest(
    val sourceUrl: String,
    val expectedSize: Long,
    val expectedSha256: String,
    val stagingDirectory: File,
    val completedFile: File,
    val maxStagingBytes: Long,
    val maxWorkers: Int = 4,
    val dailyMobileBytes: Long = 0,
    val monthlyMobileBytes: Long = 0,
) {
    override fun toString(): String = "VerifiedUpdateRequest(size=$expectedSize, workers=$maxWorkers)"
}

enum class VerifiedUpdateOutcome {
    NotEligibleBeforePayload, Complete, RetryableTransport,
    AccessOrRateLimit, TrustRejected, InvalidResponse, DigestMismatch,
    PolicyRevoked, StorageFailure, InternalFailure, Cancelled
}

/** The consuming app retains its independent APK digest/package/version/certificate checks. */
interface VerifiedUpdateSession : Closeable {
    fun execute(committedBytes: (Long) -> Unit): VerifiedUpdateOutcome
    /** Signals revocation immediately; actual disconnect is best-effort on bounded workers. */
    fun cancel()
}

internal enum class UpdateRoute { WIFI, MOBILE }
internal interface UpdateRoutes : Closeable {
    fun prepare(): Boolean
    /** Reserve cellular payload bytes (including overrun sentinel) durably before choosing MOBILE. */
    fun choose(index: Int, bytes: Long): UpdateRoute
    fun observeSegment(route: UpdateRoute, bytes: Long, elapsedMs: Long, headerMs: Long, outcome: VerifiedUpdateOutcome) {}
    fun permitted(route: UpdateRoute): Boolean
    fun open(route: UpdateRoute, url: URL): HttpsURLConnection
    fun attach(connection: HttpsURLConnection) {}
    fun detach(connection: HttpsURLConnection) {}
    fun payload(connection: HttpsURLConnection, bytes: Int) {}
}

/** Android production wires these to RustCore.validate/hash; pure tests inject a strict fixture. */
internal interface UpdateValidation {
    val available: Boolean
    fun range(status: Int, range: String, length: Long, encoding: String,
              start: Long, end: Long, total: Long, tag: String, expectedTag: String): Boolean
    fun hash(file: File): String
}

internal class UpdateCancel {
    private var stopped = false
    private val active = HashSet<HttpsURLConnection>()
    val cancelled = AtomicBoolean(false)
    val revoked = AtomicBoolean(false)
    @Synchronized fun attach(c: HttpsURLConnection): Boolean {
        if (stopped || active.size >= 8) return false
        active += c
        return true
    }
    @Synchronized fun detach(c: HttpsURLConnection) { active.remove(c) }
    @Synchronized fun stopped(): Boolean = stopped
    fun cancel() { cancelled.set(true); abort() }
    fun revoke() { revoked.set(true); abort() }
    fun abort() {
        val connections = synchronized(this) {
            stopped = true
            active.toList()
        }
        for (c in connections) try {
            disconnectors.execute { runCatching { c.disconnect() }.getOrNull() }
        } catch (_: RejectedExecutionException) {
            // The revoked flag is visible immediately. Platform read/connect timeout
            // bounds the remaining blocking call; execute joins every writer.
        }
    }
    companion object {
        private val disconnectors = ThreadPoolExecutor(2, 2, 5, TimeUnit.SECONDS,
            ArrayBlockingQueue(16), { r -> Thread(r, "arne-verified-cancel").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy()).apply { allowCoreThreadTimeOut(true) }
    }
}

private class UpdateStop(val outcome: VerifiedUpdateOutcome) : IOException("verified update stopped")
private fun stop(outcome: VerifiedUpdateOutcome): Nothing = throw UpdateStop(outcome)

/**
 * Shared transport for explicit, verified, known-size files (not the small-response ArneHttp).
 * Stream each bounded 2 MiB segment directly to private storage. Fixed worker count, no polling,
 * no unbounded response buffers. Durably committed segment bytes are reported only after
 * native range validation, exact read, native chunk hash, fsync and atomic marker publication.
 * All callbacks/workers finish before execute returns. No native TLS or custom trust.
 */
internal class VerifiedUpdateTransfer(
    private val request: VerifiedUpdateRequest,
    private val routes: UpdateRoutes,
    private val validation: UpdateValidation,
    private val cancel: UpdateCancel,
    private val port: Int = 443, // production always 443; a trusted local fixture may inject another port
) : VerifiedUpdateSession {
    companion object {
        private const val SEGMENT = 2L * 1024 * 1024
        private const val MAX_SIZE = 512L * 1024 * 1024
        private const val MAX_ENTRIES = 1024
        private const val MARGIN = 5L * 1024 * 1024
        private const val TIMEOUT_MS = 10_000
        private const val MAX_REDIRECTS = 5
        private val githubHosts = setOf("github.com", "release-assets.githubusercontent.com",
            "objects.githubusercontent.com", "github-releases.githubusercontent.com")
    }

    private val lifecycle = Any()
    private var started = false
    private val finished = CountDownLatch(1)
    private val folder = File(request.stagingDirectory, "verified-transfer-v1")
    private val identity = File(folder, "identity")
    private val size get() = request.expectedSize
    private val count get() = ((size + SEGMENT - 1) / SEGMENT).toInt()
    private lateinit var originalSource: URI
    @Volatile private var source: URI? = null
    private val refreshLock = Any()
    private var tag: String? = null

    override fun cancel() = cancel.cancel()
    override fun close() {
        cancel.cancel()
        val wait = synchronized(lifecycle) {
            if (!started) {
                started = true
                try { routes.close() } finally { finished.countDown() }
                false
            } else true
        }
        if (wait) {
            var interrupted = false
            while (true) try { finished.await(); break }
            catch (_: InterruptedException) { interrupted = true }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
    override fun execute(committedBytes: (Long) -> Unit): VerifiedUpdateOutcome {
        synchronized(lifecycle) {
            if (started) return VerifiedUpdateOutcome.InternalFailure
            started = true
        }
        var result = try {
            executeLocked(committedBytes)
        } catch (e: UpdateStop) { e.outcome }
        catch (_: SSLException) { VerifiedUpdateOutcome.TrustRejected }
        catch (_: LinkageError) { VerifiedUpdateOutcome.InternalFailure }
        catch (_: Exception) {
            if (cancel.cancelled.get()) VerifiedUpdateOutcome.Cancelled
            else if (cancel.revoked.get()) VerifiedUpdateOutcome.PolicyRevoked
            else VerifiedUpdateOutcome.InternalFailure
        }
        cancel.abort()
        try { routes.close() }
        catch (_: RuntimeException) {
            if (result == VerifiedUpdateOutcome.Complete || result == VerifiedUpdateOutcome.NotEligibleBeforePayload)
                result = VerifiedUpdateOutcome.InternalFailure
        } finally { finished.countDown() }
        return result
    }

    private fun executeLocked(progress: (Long) -> Unit): VerifiedUpdateOutcome {
        checkStopped()
        if (size !in 1..MAX_SIZE || !request.expectedSha256.matches(Regex("[a-f0-9]{64}")) ||
            request.maxWorkers !in 1..8 || request.maxStagingBytes < 2 * size + 1024 * 1024 ||
            request.maxStagingBytes > 3 * size + 1024 * 1024 || request.dailyMobileBytes < 0 ||
            request.monthlyMobileBytes < request.dailyMobileBytes)
            stop(VerifiedUpdateOutcome.InvalidResponse)
        val start = try { URI(request.sourceUrl) } catch (_: Exception) { stop(VerifiedUpdateOutcome.InvalidResponse) }
        validateUrl(start, start)
        originalSource = start
        source = start
        checkedRoot()
        if (exists(request.completedFile)) stop(VerifiedUpdateOutcome.StorageFailure)
        val retained = stageBytes()
        val hasRetained = retained > 0L || exists(folder)
        if (!validation.available || !routes.prepare()) {
            checkStopped()
            return if (hasRetained) VerifiedUpdateOutcome.PolicyRevoked else VerifiedUpdateOutcome.NotEligibleBeforePayload
        }
        check(UpdateRoute.WIFI)
        val free = request.stagingDirectory.usableSpace
        if (free <= 0 || request.maxStagingBytes - retained > free - MARGIN)
            return if (hasRetained) VerifiedUpdateOutcome.StorageFailure else VerifiedUpdateOutcome.NotEligibleBeforePayload

        // One-byte proof request. A 200 is the complete response and is reused in this session;
        // don't throw away a potentially expensive full body and reopen a legacy connection.
        withResponse(UpdateRoute.WIFI, start, 0, 1, null) { c, status, finalUri ->
            source = finalUri
            if (status == 200) {
                if (hasRetained) stop(VerifiedUpdateOutcome.InvalidResponse)
                return consumeFull(c, progress)
            }
            if (status != 206) classifyStatus(status)
            val actual = header(c, "ETag")
            if (actual == null || !strongTag(actual))
                return if (hasRetained) VerifiedUpdateOutcome.InvalidResponse else VerifiedUpdateOutcome.NotEligibleBeforePayload
            exactRange(c, status, 0, 1, actual)
            // Probe remains one byte, never journalled as a segment.
            readBody(c, 1, UpdateRoute.WIFI, null)
            tag = actual
        }
        val etag = tag ?: stop(VerifiedUpdateOutcome.InvalidResponse)
        check(UpdateRoute.WIFI)
        ensureFolder(etag)
        val missing = ArrayList<Int>()
        var committed = 0L
        for (i in 0 until count) {
            checkStopped()
            if (validSegment(i)) committed += spanLength(i)
            else { clearSegment(i); missing += i }
        }
        progress(committed)
        val next = AtomicInteger()
        val firstFailure = AtomicReference<VerifiedUpdateOutcome?>(null)
        val progressLock = Any()
        if (missing.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(minOf(request.maxWorkers, missing.size)) { r ->
                Thread(r, "arne-verified-update").apply { isDaemon = true }
            }
            try {
                val futures = List(minOf(request.maxWorkers, missing.size)) {
                    pool.submit {
                        while (firstFailure.get() == null && !cancel.stopped()) {
                            val pos = next.getAndIncrement()
                            if (pos >= missing.size) break
                            val index = missing[pos]
                            var observedRoute: UpdateRoute? = null
                            var started = 0L
                            var headerMs = 0L
                            var observedOutcome = VerifiedUpdateOutcome.InternalFailure
                            var observedBytes = 0L
                            try {
                                val length = spanLength(index)
                                val route = routes.choose(index, length + 1) // reserve overrun sentinel too
                                observedRoute = route
                                started = System.nanoTime()
                                check(route)
                                val begin = index * SEGMENT
                                withSegmentResponse(route, begin, begin + length, etag) { conn, response, _ ->
                                    headerMs = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(0)
                                    exactRange(conn, response, begin, begin + length, etag)
                                    val pending = pendingData(index)
                                    readBody(conn, length, route, pending)
                                    check(route)
                                    val digest = validation.hash(pending)
                                    if (!digest.matches(Regex("[a-f0-9]{64}"))) stop(VerifiedUpdateOutcome.InternalFailure)
                                    move(pending, data(index))
                                    writeMarker(pendingHash(index), digest)
                                    move(pendingHash(index), hash(index))
                                    syncDirectory(folder)
                                }
                                observedBytes = length
                                observedOutcome = VerifiedUpdateOutcome.Complete
                                synchronized(progressLock) {
                                    committed += length
                                    progress(committed)
                                }
                            } catch (e: UpdateStop) {
                                observedOutcome = e.outcome
                                if (firstFailure.compareAndSet(null, e.outcome)) cancel.abort()
                            } catch (_: SSLException) {
                                if (firstFailure.compareAndSet(null, VerifiedUpdateOutcome.TrustRejected)) cancel.abort()
                            } catch (_: Exception) {
                                val outcome = if (cancel.cancelled.get()) VerifiedUpdateOutcome.Cancelled
                                    else if (cancel.revoked.get()) VerifiedUpdateOutcome.PolicyRevoked
                                    else VerifiedUpdateOutcome.InternalFailure
                                if (firstFailure.compareAndSet(null, outcome)) cancel.abort()
                            } catch (_: LinkageError) {
                                if (firstFailure.compareAndSet(null, VerifiedUpdateOutcome.InternalFailure)) cancel.abort()
                            } finally {
                                observedRoute?.let { r -> runCatching {
                                    routes.observeSegment(r, observedBytes, ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(1), headerMs, observedOutcome)
                                } }
                            }
                        }
                    }
                }
                var interrupted = false
                for (f in futures) while (true) try { f.get(); break }
                catch (_: InterruptedException) { interrupted = true; cancel.cancel() }
                catch (_: Exception) {
                    if (firstFailure.compareAndSet(null, VerifiedUpdateOutcome.InternalFailure)) cancel.abort()
                    break
                }
                if (interrupted) Thread.currentThread().interrupt()
            } finally {
                pool.shutdown()
                var interrupted = false
                while (true) try {
                    if (pool.awaitTermination(100, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) { interrupted = true; cancel.cancel() }
                if (interrupted) Thread.currentThread().interrupt()
            }
            firstFailure.get()?.let { failure ->
                // Internal cancellation of peer workers must never replace the original, typed
                // rate-limit/trust/range failure, but external policy/cancel wins over success.
                if (cancel.cancelled.get()) return VerifiedUpdateOutcome.Cancelled
                if (cancel.revoked.get()) return VerifiedUpdateOutcome.PolicyRevoked
                return failure
            }
        }
        checkStopped()
        check(UpdateRoute.WIFI)
        val assembled = File(folder, "assembled.tmp")
        if (exists(assembled)) remove(assembled)
        requireSpace(size)
        try {
            FileOutputStream(assembled).use { out ->
                val buffer = ByteArray(64 * 1024)
                for (i in 0 until count) {
                    check(UpdateRoute.WIFI)
                    if (!validSegment(i)) stop(VerifiedUpdateOutcome.DigestMismatch)
                    data(i).inputStream().use { input ->
                        var copied = 0L
                        while (true) {
                            checkStopped()
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n.toLong() > spanLength(i) - copied) stop(VerifiedUpdateOutcome.StorageFailure)
                            out.write(buffer, 0, n); copied += n
                        }
                        if (copied != spanLength(i)) stop(VerifiedUpdateOutcome.StorageFailure)
                    }
                }
                out.fd.sync()
            }
            check(UpdateRoute.WIFI)
            if (assembled.length() != size || validation.hash(assembled) != request.expectedSha256)
                stop(VerifiedUpdateOutcome.DigestMismatch)
            move(assembled, request.completedFile)
            syncDirectory(request.stagingDirectory)
            return VerifiedUpdateOutcome.Complete
        } catch (e: UpdateStop) { throw e }
        catch (_: IOException) { stop(VerifiedUpdateOutcome.StorageFailure) }
        finally { if (exists(assembled)) runCatching { remove(assembled) }.getOrNull() }
    }

    private fun consumeFull(c: HttpsURLConnection, progress: (Long) -> Unit): VerifiedUpdateOutcome {
        val encoding = header(c, "Content-Encoding")
        val declared = header(c, "Content-Length")?.let(::number)
        if (encoding != null && !encoding.equals("identity", true)) stop(VerifiedUpdateOutcome.InvalidResponse)
        if (declared != null && declared != size) stop(VerifiedUpdateOutcome.InvalidResponse)
        val pending = File(request.stagingDirectory, "full.tmp")
        readBody(c, size, UpdateRoute.WIFI, pending)
        try {
            check(UpdateRoute.WIFI)
            if (validation.hash(pending) != request.expectedSha256) stop(VerifiedUpdateOutcome.DigestMismatch)
            move(pending, request.completedFile)
            syncDirectory(request.stagingDirectory)
            progress(size)
            return VerifiedUpdateOutcome.Complete
        } finally { if (exists(pending)) runCatching { remove(pending) }.getOrNull() }
    }

    /** Expiration is not a trust bypass. Only a previously redirected URL may
     * be refreshed, from the original source, using a strict one-byte proof
     * on Wi-Fi. Other workers share the refresh; no extra mobile payload is
     * read before the retry and each segment gets at most one refresh. */
    private fun withSegmentResponse(route: UpdateRoute, begin: Long, end: Long,
        etag: String, block: (HttpsURLConnection, Int, URI) -> Unit) {
        var refreshUsed = false
        var retries = 0
        while (true) {
            val attempted = source ?: stop(VerifiedUpdateOutcome.InternalFailure)
            var refreshInProgress = false
            try {
                var expired = false
                withResponse(route, attempted, begin, end, etag) { conn, status, finalUri ->
                    if (attempted != originalSource && !refreshUsed && status in setOf(401, 403, 618)) {
                        expired = true
                    } else {
                        block(conn, status, finalUri)
                    }
                }
                if (!expired) return
                refreshUsed = true
                refreshInProgress = true
                synchronized(refreshLock) {
                    check(route)
                    check(UpdateRoute.WIFI)
                    if (source == attempted) {
                        val refreshed = withResponse(UpdateRoute.WIFI, originalSource, 0, 1, etag) { c, status, uri ->
                            exactRange(c, status, 0, 1, etag)
                            if (uri == attempted) stop(VerifiedUpdateOutcome.AccessOrRateLimit)
                            readBody(c, 1, UpdateRoute.WIFI, null)
                            uri
                        }
                        source = refreshed
                    }
                }
            } catch (failure: UpdateStop) {
                // Never repeat charged cellular payload under a single durable
                // reservation. Wi-Fi retries do not change the route or quota.
                if (failure.outcome != VerifiedUpdateOutcome.RetryableTransport ||
                    route != UpdateRoute.WIFI || refreshInProgress || retries >= 2) throw failure
                check(route)
                try { Thread.sleep(if (retries++ == 0) 150L else 400L) }
                catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    stop(VerifiedUpdateOutcome.Cancelled)
                }
                check(route)
            }
        }
    }

    private inline fun <T> withResponse(route: UpdateRoute, url: URI, begin: Long, end: Long,
        etag: String?, block: (HttpsURLConnection, Int, URI) -> T): T {
        var current = url
        val seen = HashSet<String>()
        for (hops in 0..MAX_REDIRECTS) {
            check(route)
            validateUrl(current, originalSource)
            if (!seen.add(current.toASCIIString())) stop(VerifiedUpdateOutcome.InvalidResponse)
            val c = network { routes.open(route, current.toURL()) }
            try {
                if (!cancel.attach(c)) { checkStopped(); stop(VerifiedUpdateOutcome.InternalFailure) }
                routes.attach(c)
                c.instanceFollowRedirects = false
                c.useCaches = false
                c.connectTimeout = TIMEOUT_MS
                c.readTimeout = TIMEOUT_MS
                c.requestMethod = "GET"
                c.setRequestProperty("Accept-Encoding", "identity")
                c.setRequestProperty("User-Agent", "N2K02Updater-Android")
                c.setRequestProperty("Range", "bytes=$begin-${end-1}")
                if (etag != null) c.setRequestProperty("If-Range", etag)
                val status = network { c.responseCode }
                check(route)
                if (status in setOf(301, 302, 303, 307, 308)) {
                    if (hops == MAX_REDIRECTS) stop(VerifiedUpdateOutcome.InvalidResponse)
                    val location = header(c, "Location") ?: stop(VerifiedUpdateOutcome.InvalidResponse)
                    if (location.length > 8192) stop(VerifiedUpdateOutcome.InvalidResponse)
                    current = try { current.resolve(URI(location)) }
                        catch (_: Exception) { stop(VerifiedUpdateOutcome.InvalidResponse) }
                    validateUrl(current, originalSource)
                } else return block(c, status, current)
            } finally {
                try { routes.detach(c) } finally {
                    cancel.detach(c)
                    runCatching { c.disconnect() }.getOrNull()
                }
            }
        }
        stop(VerifiedUpdateOutcome.InvalidResponse)
    }

    private fun validateUrl(uri: URI, origin: URI) {
        val host = uri.host?.lowercase() ?: stop(VerifiedUpdateOutcome.InvalidResponse)
        val allowed = origin.host?.lowercase() ?: stop(VerifiedUpdateOutcome.InvalidResponse)
        if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || uri.rawFragment != null ||
            (uri.port != -1 && uri.port != port) || (uri.port == -1 && port != 443) ||
            uri.toASCIIString().length > 8192 || (host != allowed &&
            !(host in githubHosts && allowed in githubHosts))) stop(VerifiedUpdateOutcome.InvalidResponse)
    }
    private fun classifyStatus(status: Int): Nothing = stop(when (status) {
        403, 429, 401, 618 -> VerifiedUpdateOutcome.AccessOrRateLimit
        408, 502, 503, 504 -> VerifiedUpdateOutcome.RetryableTransport
        else -> VerifiedUpdateOutcome.InvalidResponse
    })
    private fun exactRange(c: HttpsURLConnection, status: Int, begin: Long, end: Long, etag: String) {
        if (status != 206) classifyStatus(status)
        val range = header(c, "Content-Range") ?: stop(VerifiedUpdateOutcome.InvalidResponse)
        val length = header(c, "Content-Length")?.let(::number) ?: stop(VerifiedUpdateOutcome.InvalidResponse)
        val encoding = header(c, "Content-Encoding") ?: ""
        val actual = header(c, "ETag") ?: stop(VerifiedUpdateOutcome.InvalidResponse)
        if (range != "bytes $begin-${end-1}/$size" || length != end - begin || actual != etag ||
            (encoding.isNotEmpty() && !encoding.equals("identity", true)) ||
            !validation.range(status, range, length, encoding, begin, end, size, actual, etag))
            stop(VerifiedUpdateOutcome.InvalidResponse)
    }
    private fun header(c: HttpsURLConnection, name: String): String? {
        val values = c.headerFields.entries.filter { it.key?.equals(name, true) == true }.flatMap { it.value }
        if (values.size > 1) stop(VerifiedUpdateOutcome.InvalidResponse)
        return values.singleOrNull()?.also { if (it.length > 8192) stop(VerifiedUpdateOutcome.InvalidResponse) }
    }
    private fun number(v: String): Long {
        if (v.isEmpty() || !v.all { it in '0'..'9' }) stop(VerifiedUpdateOutcome.InvalidResponse)
        return v.toLongOrNull() ?: stop(VerifiedUpdateOutcome.InvalidResponse)
    }
    private fun strongTag(value: String): Boolean = value.length in 2..1024 &&
        value.first() == '"' && value.last() == '"' &&
        value.substring(1, value.length-1).all { c -> c.code == 0x21 || c.code in 0x23..0x7e || c.code in 0x80..0xff }

    private fun readBody(c: HttpsURLConnection, length: Long, route: UpdateRoute, file: File?) {
        if (file != null) {
            if (exists(file)) remove(file)
            // Disjoint 2 MiB segments have an aggregate preflight cap; avoid racing
            // another worker's atomic marker rename while walking the stage.
            if (length > request.stagingDirectory.usableSpace - MARGIN) stop(VerifiedUpdateOutcome.StorageFailure)
        }
        var success = false
        var out: FileOutputStream? = null
        try {
            if (file != null) out = try { FileOutputStream(file) } catch (_: IOException) { stop(VerifiedUpdateOutcome.StorageFailure) }
            network { c.inputStream }.use { input ->
                val buffer = ByteArray(64 * 1024)
                var left = length
                while (left > 0) {
                    check(route)
                    val n = network { input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()) }
                    if (n <= 0) stop(VerifiedUpdateOutcome.RetryableTransport)
                    routes.payload(c, n)
                    check(route)
                    if (out != null) try { out.write(buffer, 0, n) }
                        catch (_: IOException) { stop(VerifiedUpdateOutcome.StorageFailure) }
                    left -= n
                }
                check(route)
                if (network { input.read() } != -1) {
                    routes.payload(c, 1)
                    stop(VerifiedUpdateOutcome.InvalidResponse)
                }
            }
            check(route)
            if (out != null) try { out.fd.sync() } catch (_: IOException) { stop(VerifiedUpdateOutcome.StorageFailure) }
            success = true
        } finally {
            try { out?.close() } catch (_: IOException) { if (success) stop(VerifiedUpdateOutcome.StorageFailure) }
            finally { if (!success && file != null && exists(file)) remove(file) }
        }
    }
    private inline fun <T> network(block: () -> T): T = try { block() }
        catch (e: UpdateStop) { throw e }
        catch (_: SSLException) { stop(VerifiedUpdateOutcome.TrustRejected) }
        catch (_: SocketTimeoutException) { checkStopped(); stop(VerifiedUpdateOutcome.RetryableTransport) }
        catch (_: SocketException) { checkStopped(); stop(VerifiedUpdateOutcome.RetryableTransport) }
        catch (_: EOFException) { checkStopped(); stop(VerifiedUpdateOutcome.RetryableTransport) }
        catch (_: IOException) { checkStopped(); stop(VerifiedUpdateOutcome.InternalFailure) }

    private fun checkStopped() {
        if (cancel.cancelled.get() || Thread.currentThread().isInterrupted) stop(VerifiedUpdateOutcome.Cancelled)
        if (cancel.revoked.get()) stop(VerifiedUpdateOutcome.PolicyRevoked)
        if (cancel.stopped()) stop(VerifiedUpdateOutcome.InternalFailure)
    }
    private fun check(route: UpdateRoute) {
        checkStopped()
        if (!routes.permitted(route)) {
            cancel.revoke()
            stop(VerifiedUpdateOutcome.PolicyRevoked)
        }
    }

    private fun checkedRoot() {
        val d = request.stagingDirectory
        if (!Files.isDirectory(d.toPath(), LinkOption.NOFOLLOW_LINKS) || d.canonicalFile != d ||
            request.completedFile != File(d, "complete.part")) stop(VerifiedUpdateOutcome.StorageFailure)
    }
    private fun ensureFolder(etag: String) {
        checkStopped()
        val body = "$size\n${request.expectedSha256}\n${Base64.getEncoder().encodeToString(etag.toByteArray(Charsets.UTF_8))}"
        try {
            if (!exists(folder)) Files.createDirectory(folder.toPath())
            if (!Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS)) stop(VerifiedUpdateOutcome.StorageFailure)
            if (exists(identity)) {
                if (!regular(identity) || identity.length() > 2048 || identity.readText() != body)
                    stop(VerifiedUpdateOutcome.InvalidResponse)
            } else {
                // Crash before journal identity commit may leave only its temp marker.
                val children = folder.listFiles() ?: stop(VerifiedUpdateOutcome.StorageFailure)
                if (children.any { it.name != "identity.tmp" }) stop(VerifiedUpdateOutcome.InvalidResponse)
                val temp = File(folder, "identity.tmp")
                writeMarker(temp, body)
                move(temp, identity)
                syncDirectory(folder)
            }
        } catch (e: UpdateStop) { throw e }
        catch (_: IOException) { stop(VerifiedUpdateOutcome.StorageFailure) }
    }
    private fun data(i: Int) = File(folder, "chunk-$i")
    private fun hash(i: Int) = File(folder, "sha-$i")
    private fun pendingData(i: Int) = File(folder, "chunk-$i.tmp")
    private fun pendingHash(i: Int) = File(folder, "sha-$i.tmp")
    private fun spanLength(i: Int): Long = minOf(SEGMENT, size - i * SEGMENT)
    private fun validSegment(i: Int): Boolean {
        val f = data(i); val h = hash(i)
        if (!regular(f) || !regular(h) || f.length() != spanLength(i) || h.length() != 64L) return false
        val expected = try { h.readText() } catch (_: IOException) { return false }
        if (!expected.matches(Regex("[a-f0-9]{64}"))) return false
        return validation.hash(f) == expected
    }
    private fun clearSegment(i: Int) {
        for (f in listOf(data(i), hash(i), pendingData(i), pendingHash(i))) if (exists(f)) remove(f)
    }
    private fun regular(f: File) = Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS) &&
        f.canonicalFile == f
    private fun exists(f: File) = Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)
    private fun move(from: File, to: File) {
        if (!regular(from) || exists(to)) stop(VerifiedUpdateOutcome.StorageFailure)
        try { Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE) }
        catch (_: IOException) { stop(VerifiedUpdateOutcome.StorageFailure) }
    }
    private fun remove(f: File) {
        if (!regular(f)) stop(VerifiedUpdateOutcome.StorageFailure)
        try { Files.delete(f.toPath()) } catch (_: IOException) { stop(VerifiedUpdateOutcome.StorageFailure) }
    }
    private fun writeMarker(file: File, text: String) {
        if (exists(file)) remove(file)
        try {
            FileOutputStream(file).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8)); out.fd.sync()
            }
        } catch (_: IOException) { stop(VerifiedUpdateOutcome.StorageFailure) }
    }
    private fun syncDirectory(dir: File) {
        try { FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } }
        catch (_: IOException) { stop(VerifiedUpdateOutcome.StorageFailure) }
    }
    private fun requireSpace(bytes: Long) {
        val used = stageBytes()
        if (bytes > request.maxStagingBytes - used || bytes > request.stagingDirectory.usableSpace - MARGIN)
            stop(VerifiedUpdateOutcome.StorageFailure)
    }
    // Concurrent chunks are disjoint and total payload+markers+assembly is statically bounded.
    // This disk scan is an additional guard for a corrupted or stale private staging scope.
    private fun stageBytes(): Long {
        var bytes = 0L
        var entries = 0
        try {
            Files.walkFileTree(request.stagingDirectory.toPath(), object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (++entries > MAX_ENTRIES || (dir.toFile() != request.stagingDirectory && dir.toFile() != folder))
                        stop(VerifiedUpdateOutcome.StorageFailure)
                    return FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val name = file.fileName.toString()
                    val parent = file.parent.toFile()
                    val known = (parent == request.stagingDirectory && name in setOf("complete.part", "full.tmp")) ||
                        (parent == folder && (name in setOf("identity", "identity.tmp", "assembled.tmp") ||
                            Regex("(chunk|sha)-[0-9]{1,3}(\\.tmp)?").matches(name) &&
                            name.substringAfter('-').substringBefore('.').toInt() in 0 until count))
                    if (++entries > MAX_ENTRIES || !known || !attrs.isRegularFile || attrs.isSymbolicLink ||
                        attrs.size() < 0 || attrs.size() > request.maxStagingBytes - bytes)
                        stop(VerifiedUpdateOutcome.StorageFailure)
                    bytes += attrs.size()
                    return FileVisitResult.CONTINUE
                }
            })
        } catch (e: UpdateStop) { throw e }
        catch (_: IOException) { stop(VerifiedUpdateOutcome.StorageFailure) }
        return bytes
    }
}
