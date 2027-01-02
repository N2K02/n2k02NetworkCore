package dev.n2k02.networkcore

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Collections
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real synthetic loopback HTTPS, test-only validator stands in for JNI; no external endpoint or APK. */
class VerifiedUpdateTransferTest {
    companion object {
        private lateinit var certDir: File
        private lateinit var serverSsl: SSLContext
        private lateinit var testTrust: SSLContext
        private const val SEGMENT = 2 * 1024 * 1024
        private val data = ByteArray(SEGMENT * 2 + 27_201).also { Random(1024).nextBytes(it) }
        private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

        @JvmStatic @BeforeClass fun certificateFixture() {
            certDir = Files.createTempDirectory("arne-update-test-cert").toFile()
            val p12 = File(certDir, "fixture.p12")
            val pass = "fixture-not-a-real-key"
            val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath
            val p = ProcessBuilder(keytool, "-genkeypair", "-alias", "loopback-fixture",
                "-keyalg", "EC", "-dname", "CN=localhost", "-ext", "SAN=ip:127.0.0.1,dns:localhost",
                "-validity", "2", "-storetype", "PKCS12", "-keystore", p12.absolutePath,
                "-storepass", pass, "-keypass", pass, "-noprompt").redirectErrorStream(true).start()
            val output = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { output }
            val store = KeyStore.getInstance("PKCS12").apply { p12.inputStream().use { load(it, pass.toCharArray()) } }
            val key = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                .apply { init(store, pass.toCharArray()) }
            serverSsl = SSLContext.getInstance("TLS").apply { init(key.keyManagers, null, null) }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(store) }
            testTrust = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        }
        @JvmStatic @AfterClass fun cleanCert() { certDir.deleteRecursively() }
    }

    @get:Rule val dir = TemporaryFolder()
    private class TestValidation(override val available: Boolean = true): UpdateValidation {
        override fun range(status: Int, range: String, length: Long, encoding: String,
            start: Long, end: Long, total: Long, tag: String, expectedTag: String): Boolean =
            status == 206 && range == "bytes $start-${end-1}/$total" && length == end-start &&
                (encoding.isEmpty() || encoding.equals("identity", true)) && tag == expectedTag &&
                tag.startsWith('"') && tag.endsWith('"')
        override fun hash(file: File) = sha(file.readBytes())
    }
    private class AssetServer(private val mode: String): AutoCloseable {
        private val pool = Executors.newFixedThreadPool(8)
        private val server = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"),0), 8)
        val port get() = server.address.port
        val starts = Collections.synchronizedList(mutableListOf<Long>())
        val requests = AtomicInteger()
        val redirects = AtomicInteger()
        private val interruptions = AtomicInteger()
        private val transient = AtomicInteger()
        init {
            server.httpsConfigurator = HttpsConfigurator(serverSsl)
            server.executor = pool
            server.createContext("/redirect") { exchange ->
                val generation = redirects.incrementAndGet()
                exchange.responseHeaders.add("Location", if (mode == "insecure") "http://127.0.0.1:$port/asset" else "/asset?fixture=$generation")
                exchange.sendResponseHeaders(302,-1); exchange.close()
            }
            server.createContext("/asset") { exchange ->
                requests.incrementAndGet()
                val header = exchange.requestHeaders.getFirst("Range")
                val a = header.substringAfter("bytes=").substringBefore('-').toLong()
                val b = header.substringAfterLast('-').toLong()
                starts += a
                if (mode == "rate") {
                    exchange.sendResponseHeaders(429, -1); exchange.close(); return@createContext
                }
                if (mode == "full") {
                    exchange.sendResponseHeaders(200, data.size.toLong())
                    exchange.responseBody.use { it.write(data) }
                    return@createContext
                }
                val len = b - a + 1
                if (mode == "transient" && a == SEGMENT.toLong() && transient.getAndIncrement() < 2) {
                    exchange.sendResponseHeaders(503, -1); exchange.close(); return@createContext
                }
                val generation = exchange.requestURI.rawQuery
                if (mode.startsWith("expired") && len > 1 && a >= SEGMENT &&
                    (generation == "fixture=1" || mode == "expired-always")) {
                    val status = when (mode) {
                        "expired-401" -> 401
                        "expired-403" -> 403
                        else -> 618
                    }
                    exchange.sendResponseHeaders(status, -1); exchange.close(); return@createContext
                }
                val etag = when {
                    mode == "expired-changed" && generation != "fixture=1" -> "\"other\""
                    mode == "weak" -> "W/\"fixture\""
                    mode == "changed" && len > 1 -> "\"other\""
                    else -> "\"fixture\""
                }
                exchange.responseHeaders.add("ETag", etag)
                exchange.responseHeaders.add("Content-Range",
                    "bytes ${if(mode=="invalid") a+1 else a}-$b/${data.size}")
                exchange.sendResponseHeaders(206,len)
                try {
                    exchange.responseBody.use { out ->
                        val n = if (mode == "interrupt" && a == SEGMENT.toLong() &&
                            interruptions.getAndIncrement() < 3) (len/2).toInt() else len.toInt()
                        out.write(data, a.toInt(), n)
                    }
                } catch (_: IOException) {} finally { exchange.close() }
            }
            server.start()
        }
        fun url(path: String = "/asset") = "https://127.0.0.1:$port$path"
        override fun close() { server.stop(0); pool.shutdownNow() }
    }

    private class TestRoutes(val trustFixture: Boolean = true, val ready: Boolean = true,
        private val dual: Boolean = false): UpdateRoutes {
        val permitted = AtomicBoolean(true)
        val choices = Collections.synchronizedList(mutableListOf<Pair<Int,Long>>())
        val observations = Collections.synchronizedList(mutableListOf<Triple<UpdateRoute,Long,VerifiedUpdateOutcome>>())
        override fun observeSegment(route: UpdateRoute, bytes: Long, elapsedMs: Long, headerMs: Long, outcome: VerifiedUpdateOutcome) {
            assertTrue(elapsedMs >= 1); assertTrue(headerMs >= 0); observations += Triple(route,bytes,outcome)
        }
        val opened = Collections.synchronizedList(mutableListOf<UpdateRoute>())
        var closes = 0
        override fun prepare() = ready
        override fun choose(index: Int, bytes: Long): UpdateRoute {
            choices += index to bytes
            return if (dual && index % 2 == 1) UpdateRoute.MOBILE else UpdateRoute.WIFI
        }
        override fun permitted(route: UpdateRoute) = permitted.get()
        override fun open(route: UpdateRoute, url: URL): HttpsURLConnection {
            opened += route
            return (url.openConnection() as HttpsURLConnection).apply {
                if (trustFixture) sslSocketFactory = testTrust.socketFactory
                // Hostname verifier remains the platform default; fixture cert SAN is localhost.
            }
        }
        override fun close() { closes++ }
    }

    private fun request(server: AssetServer, path: String = "/asset", workers: Int = 2,
                        checksum: String = sha(data)) = VerifiedUpdateRequest(
        server.url(path), data.size.toLong(), checksum, dir.root.canonicalFile,
        File(dir.root.canonicalFile,"complete.part"), 3L * data.size + 1024 * 1024, workers,
    )
    private fun execute(server: AssetServer, req: VerifiedUpdateRequest = request(server),
                        routes: TestRoutes = TestRoutes(), validation: TestValidation = TestValidation(),
                        progress: (Long) -> Unit = {}): VerifiedUpdateOutcome =
        VerifiedUpdateTransfer(req,routes,validation,UpdateCancel(),server.port).use { it.execute(progress) }

    @Test fun exactRangesUseRealHttpsWorkersAndHashWholeFile() {
        AssetServer("ok").use { server ->
            val req = request(server)
            val routes = TestRoutes(dual = true)
            val updates = Collections.synchronizedList(mutableListOf<Long>())
            assertEquals(VerifiedUpdateOutcome.Complete, execute(server, req, routes) { updates += it })
            assertArrayEquals(data, req.completedFile.readBytes())
            assertEquals(listOf(0L,0L,SEGMENT.toLong(),2L*SEGMENT), server.starts.sorted())
            assertTrue(updates.zipWithNext().all { (a,b) -> a <= b })
            assertEquals(data.size.toLong(), updates.last())
            assertTrue(routes.opened.contains(UpdateRoute.MOBILE))
            assertEquals(SEGMENT + 1L, routes.choices.first {it.first==1}.second)
            assertEquals(data.size.toLong(),routes.observations.filter {it.third==VerifiedUpdateOutcome.Complete}.sumOf {it.second})
            assertTrue(routes.observations.any {it.first==UpdateRoute.MOBILE && it.second>0})
            assertEquals(1, routes.closes)
        }
    }

    @Test fun serverIgnoringRangeReusesExactlyOneFullHttpsResponse() {
        AssetServer("full").use { server ->
            val req=request(server)
            assertEquals(VerifiedUpdateOutcome.Complete, execute(server,req))
            assertArrayEquals(data,req.completedFile.readBytes())
            assertEquals(1,server.requests.get())
        }
    }

    @Test fun networkInterruptionRetainsCommittedPrefixAndRetriesOnlyMissingChunks() {
        AssetServer("interrupt").use { server ->
            val req=request(server,workers=1)
            assertEquals(VerifiedUpdateOutcome.RetryableTransport,execute(server,req))
            assertFalse(req.completedFile.exists())
            assertTrue(File(dir.root,"verified-transfer-v1/chunk-0").isFile)
            val before=server.starts.count{it==0L}
            assertEquals(VerifiedUpdateOutcome.Complete,execute(server,req))
            assertArrayEquals(data,req.completedFile.readBytes())
            // Retry re-probes byte zero once, but never refetches already committed segment zero.
            assertEquals(before+1,server.starts.count{it==0L})
            assertEquals(4,server.starts.count{it==SEGMENT.toLong()})
        }
    }

    @Test fun transientWifiSegmentRetriesWithinSessionButMobileNeverDoubleSpends() {
        AssetServer("transient").use { server ->
            val root=dir.newFolder().canonicalFile
            val req=VerifiedUpdateRequest(server.url(),data.size.toLong(),sha(data),root,
                File(root,"complete.part"),3L*data.size+1024*1024,1)
            assertEquals(VerifiedUpdateOutcome.Complete,execute(server,req))
            assertArrayEquals(data,req.completedFile.readBytes())
            assertEquals(3,server.starts.count{it==SEGMENT.toLong()})
        }
        AssetServer("transient").use { server ->
            // Independent exclusively-owned staging directory; the prior
            // successful Wi-Fi fixture must not count as foreign stage data.
            val root=dir.newFolder().canonicalFile
            val req=VerifiedUpdateRequest(server.url(),data.size.toLong(),sha(data),root,
                File(root,"complete.part"),3L*data.size+1024*1024,1)
            val routes=TestRoutes(dual=true)
            assertEquals(VerifiedUpdateOutcome.RetryableTransport,execute(server,req,routes))
            assertEquals(1,server.starts.count{it==SEGMENT.toLong()})
            assertEquals(1,routes.choices.count{it.first==1})
            assertFalse(req.completedFile.exists())
        }
    }

    @Test fun secureRelativeRedirectFollowsToApprovedOriginAndNoNativeTls() {
        AssetServer("ok").use { server ->
            val req=request(server,path="/redirect")
            assertEquals(VerifiedUpdateOutcome.Complete,execute(server,req))
            assertArrayEquals(data,req.completedFile.readBytes())
        }
    }

    @Test fun expiredSignedAddressRefreshesWithoutRefetchingCommittedSegments() {
        for (mode in listOf("expired-401", "expired-403", "expired-618")) AssetServer(mode).use { server ->
            val root = dir.newFolder().canonicalFile
            val req = VerifiedUpdateRequest(server.url("/redirect"), data.size.toLong(), sha(data),
                root, File(root,"complete.part"), 3L * data.size + 1024 * 1024, 1)
            assertEquals(VerifiedUpdateOutcome.Complete, execute(server,req))
            assertArrayEquals(data,req.completedFile.readBytes())
            assertEquals(2,server.redirects.get())
            // Initial probe, committed segment zero, and refresh probe only.
            assertEquals(3,server.starts.count { it == 0L })
            assertEquals(2,server.starts.count { it == SEGMENT.toLong() })
        }
    }

    @Test fun refreshIsSingleFlightForParallelWorkers() {
        AssetServer("expired-618").use { server ->
            val req = request(server,path="/redirect",workers=3)
            assertEquals(VerifiedUpdateOutcome.Complete,execute(server,req))
            assertArrayEquals(data,req.completedFile.readBytes())
            assertEquals(2,server.redirects.get())
        }
    }

    @Test fun changedAssetOrRepeatedExpirationNeverPublishes() {
        for (mode in listOf("expired-changed", "expired-always")) AssetServer(mode).use { server ->
            val root=dir.newFolder().canonicalFile
            val req=VerifiedUpdateRequest(server.url("/redirect"),data.size.toLong(),sha(data),
                root,File(root,"complete.part"),3L*data.size+1024*1024,1)
            assertEquals(if(mode=="expired-changed") VerifiedUpdateOutcome.InvalidResponse
                else VerifiedUpdateOutcome.AccessOrRateLimit, execute(server,req))
            assertFalse(req.completedFile.exists())
            assertEquals(2,server.redirects.get())
        }
    }

    @Test fun insecureRedirectIsTerminalAndNotFollowed() {
        AssetServer("insecure").use { server ->
            val req=request(server,path="/redirect")
            assertEquals(VerifiedUpdateOutcome.InvalidResponse,execute(server,req))
            assertEquals(0,server.requests.get());assertFalse(req.completedFile.exists())
        }
    }

    @Test fun actualPlatformTrustFailureIsTerminalBeforeBody() {
        AssetServer("ok").use { server ->
            val req=request(server)
            assertEquals(VerifiedUpdateOutcome.TrustRejected,execute(server,req,TestRoutes(trustFixture=false)))
            assertEquals(0,server.requests.get());assertFalse(req.completedFile.exists())
        }
    }

    @Test fun rateAndMalformedRangeNeverRetryOrFallback() {
        for (mode in listOf("rate","invalid")) AssetServer(mode).use { server ->
            val req=request(server)
            val expected=if(mode=="rate") VerifiedUpdateOutcome.AccessOrRateLimit else VerifiedUpdateOutcome.InvalidResponse
            assertEquals(expected,execute(server,req))
            assertEquals(1,server.requests.get());assertFalse(req.completedFile.exists())
        }
    }

    @Test fun weakEtagDeclinesOnlyBeforePayloadAndNoNativeLibraryDeclinesWithoutRequest() {
        AssetServer("weak").use { server ->
            val req=request(server)
            assertEquals(VerifiedUpdateOutcome.NotEligibleBeforePayload,execute(server,req))
            assertEquals(1,server.requests.get());assertFalse(req.completedFile.exists())
            assertEquals(VerifiedUpdateOutcome.NotEligibleBeforePayload,
                execute(server,req,validation=TestValidation(false)))
            assertEquals(1,server.requests.get())
        }
    }

    @Test fun changedEtagAndWrongFullShaAreNeverPublished() {
        AssetServer("changed").use { server ->
            val req=request(server,workers=1)
            assertEquals(VerifiedUpdateOutcome.InvalidResponse,execute(server,req));assertFalse(req.completedFile.exists())
        }
        // Host normally discards invalid stage before selecting a new digest.
        File(dir.root,"verified-transfer-v1").deleteRecursively()
        AssetServer("ok").use { server ->
            val req=request(server,checksum="a".repeat(64))
            assertEquals(VerifiedUpdateOutcome.DigestMismatch,execute(server,req))
            assertFalse(req.completedFile.exists())
        }
    }

    @Test fun cancelAfterDurablyCommittedChunkRetainsItAndNoCompletion() {
        AssetServer("ok").use { server ->
            val req=request(server,workers=1)
            val cancel=UpdateCancel();val routes=TestRoutes()
            val transfer=VerifiedUpdateTransfer(req,routes,TestValidation(),cancel,server.port)
            val result=transfer.use { session ->
                session.execute { committed -> if (committed >= SEGMENT) session.cancel() }
            }
            assertEquals(VerifiedUpdateOutcome.Cancelled,result)
            assertFalse(req.completedFile.exists())
            assertTrue(File(dir.root,"verified-transfer-v1/chunk-0").isFile)
            assertEquals(1,routes.closes)
            assertEquals(VerifiedUpdateOutcome.Complete,execute(server,req))
            assertArrayEquals(data,req.completedFile.readBytes())
        }
    }

    @Test fun revokedForegroundPolicyStopsInsteadOfSwitchingRoutes() {
        AssetServer("ok").use { server ->
            val req=request(server,workers=1)
            val r=TestRoutes()
            assertEquals(VerifiedUpdateOutcome.PolicyRevoked,execute(server,req,r) {
                if(it>=SEGMENT)r.permitted.set(false)
            })
            assertFalse(req.completedFile.exists())
            assertTrue(File(dir.root,"verified-transfer-v1/chunk-0").isFile)
        }
    }

    @Test fun oversizedPrivateStageIsBlockedBeforeNetworkRequest() {
        AssetServer("ok").use { server ->
            val req=request(server)
            RandomAccessFile(File(dir.root,"full.tmp"),"rw").use { it.setLength(req.maxStagingBytes+1) }
            assertEquals(VerifiedUpdateOutcome.StorageFailure,execute(server,req))
            assertEquals(0,server.requests.get());assertFalse(req.completedFile.exists())
        }
    }
}
