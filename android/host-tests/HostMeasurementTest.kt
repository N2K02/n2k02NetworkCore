package dev.n2k02.networkcore
import com.sun.net.httpserver.HttpServer
import java.net.*
import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private fun mustFail(f:()->Unit){check(runCatching(f).isFailure)}
private fun policy()=MeasurementPolicy(true,true,true,true,true,false,false,false,false,false)
private class LoopbackConnections(private val server:HttpServer):MeasurementConnections{
    val requests=mutableListOf<MeasurementRoute>()
    @Volatile var closed=false
    override fun check(route:MeasurementRoute){if(closed)throw IOException("revoked")}
    override fun open(route:MeasurementRoute,url:URL):HttpURLConnection{
        check(route);synchronized(requests){requests.add(route)}
        // Only this test fixture substitutes localhost HTTP for a dummy HTTPS URL.
        return URL("http://127.0.0.1:"+server.address.port+url.file).openConnection() as HttpURLConnection
    }
    override fun socket(route:MeasurementRoute,host:String,port:Int):Pair<Socket,InetSocketAddress>{
        check(route);return Pair(Socket(),InetSocketAddress("127.0.0.1",server.address.port))
    }
    override fun track(close:()->Unit)=Closeable{close()}
    override fun close(){closed=true}
}
fun main(){
    val tick=AtomicLong(1_000_000_000)
    val clock={tick.incrementAndGet()}
    val dir=Files.createTempDirectory("arne-measurement-host-").toFile()
    val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
    val redirected=AtomicInteger()
    server.createContext("/get"){h->
        check(h.requestHeaders.getFirst("Cache-Control")=="no-cache")
        h.responseHeaders.set("Content-Type","image/jpeg")
        h.sendResponseHeaders(200,32);h.responseBody.use{it.write(ByteArray(32){5})};h.close()
    }
    server.createContext("/post"){h->
        check(h.requestMethod=="POST");check(h.requestBody.use{it.readBytes()}.contentEquals(ByteArray(41){9}))
        h.sendResponseHeaders(200,-1);h.close()
    }
    server.createContext("/reject"){h->
        check(h.requestBody.use{it.readBytes()}.size==8);h.sendResponseHeaders(413,-1);h.close()
    }
    server.createContext("/redirect"){h->h.responseHeaders.set("Location","/other");h.sendResponseHeaders(302,-1);h.close()}
    server.createContext("/other"){h->redirected.incrementAndGet();h.sendResponseHeaders(200,-1);h.close()}
    server.start()
    try {
        val budget=MeasurementBudget(dir.absolutePath,60,100,{false},{"2026-12-31"})
        fun open(mode:MeasurementMode=MeasurementMode.COMBINED,cap:Long=100,p:MeasurementPolicy=policy())=
            MeasurementLease.start(mode,p,10_000_000_000L,cap,clock,budget)
        mustFail{open(p=policy().copy(mobileOptIn=false))}
        mustFail{open(p=policy().copy(vpnOrProxy=true))}
        open(MeasurementMode.WIFI_ONLY).use{m->mustFail{m.issue(MeasurementRoute.MOBILE,MeasurementDirection.DOWNLOAD,1)}}
        val routes=LoopbackConnections(server)
        val logs=mutableListOf<String>()
        val logClock=AtomicLong(0L)
        val telemetry=ArneTelemetry({logClock.addAndGet(2_000L)}){logs.add(it)}
        open().use{m->
            val t=SpeedMeasurementTransport(m,routes,clock,telemetry)
            var downloaded=0L;var sent=0L
            val get=t.download(MeasurementRoute.WIFI,URL("https://fixture.invalid/get"),17,{it=="image/jpeg"}){
                downloaded+=it;check(m.snapshot().wifi.activeRequests==1L)
            }
            check(get.payload==17L&&get.capReached&&downloaded==17L)
            val post=t.upload(MeasurementRoute.MOBILE,URL("https://fixture.invalid/post"),ByteArray(41){9},41,
                {status,_,_->status==200}){sent+=it;check(m.snapshot().mobile.acknowledgedUpload==0L)}
            check(post.acknowledgedUpload==41L&&sent==41L)
            val reject=t.upload(MeasurementRoute.MOBILE,URL("https://fixture.invalid/reject"),ByteArray(8),8,{status,_,_->status==200})
            check(reject.status==413&&reject.acknowledgedUpload==0L)
            check(t.tcpLatency(MeasurementRoute.WIFI,"fixture.invalid",443)!=null)
            mustFail{t.download(MeasurementRoute.WIFI,URL("https://fixture.invalid/redirect"),17,{true})}
            check(redirected.get()==0)
            mustFail{t.download(MeasurementRoute.WIFI,URL("http://fixture.invalid/get"),17,{true})}
            val x=m.seal();check(x.sealed&&x.stopped==null)
            check(x.wifi.receivedPayload==17L&&x.wifi.successfulLatencyProbes==1L)
            check(x.mobile.sentPayload==49L&&x.mobile.acknowledgedUpload==41L&&x.mobile.reservedMobilePayload==49L)
            check(x.mobile.failedRequests==1L&&x.wifi.activeRequests==0L&&x.mobile.activeRequests==0L)
            check(x.sampledNs>=x.startedNs)
        }
        telemetry.flush(force=true)
        check(logs.any{"route=WIFI" in it && "purpose=PROBE" in it && "payload_total=17 " in it})
        check(logs.any{"route=MOBILE" in it && "purpose=PROBE" in it && "payload_total=0 " in it})
        check(logs.none{"fixture.invalid" in it || "localhost" in it})
        val faulty=object:MeasurementConnections{
            override fun check(route:MeasurementRoute){}
            override fun open(route:MeasurementRoute,url:URL):HttpURLConnection=object:HttpURLConnection(url){
                override fun connect(){}
                override fun usingProxy()=false
                override fun disconnect(){}
                override fun getResponseCode()=200
                override fun getContentType()="image/jpeg"
                override fun getContentLengthLong()=32L
                override fun getInputStream()=object:java.io.InputStream(){
                    override fun read()=0
                    override fun read(b:ByteArray,off:Int,len:Int)=0
                }
            }
            override fun socket(route:MeasurementRoute,host:String,port:Int):Pair<Socket,InetSocketAddress>{
                throw IllegalStateException("synthetic unexpected socket failure")
            }
            override fun track(close:()->Unit)=Closeable{close()}
            override fun close(){}
        }
        open(MeasurementMode.WIFI_ONLY).use{m->
            val t=SpeedMeasurementTransport(m,faulty,clock,telemetry)
            mustFail{t.download(MeasurementRoute.WIFI,URL("https://fixture.invalid/get"),17,{true})}
            check(m.snapshot().wifi.activeRequests==0L && m.snapshot().wifi.failedRequests==1L)
            mustFail{t.tcpLatency(MeasurementRoute.WIFI,"fixture.invalid",443)}
            check(m.snapshot().wifi.activeRequests==0L && m.snapshot().wifi.latencyProbes==1L)
        }
        // Durable quota survives closing the first native session.
        open().use{m->mustFail{m.issue(MeasurementRoute.MOBILE,MeasurementDirection.UPLOAD,12)}}
        check(dir.resolve("quota-v1").readText().trim()=="2026-12-31 49 49")
        open().use{m->
            val t=SpeedMeasurementTransport(m,LoopbackConnections(server),clock)
            mustFail{t.download(MeasurementRoute.WIFI,URL("https://fixture.invalid/get"),17,{true}){m.revoke(MeasurementStop.ROUTE_CHANGED)}}
            val x=m.snapshot();check(x.sealed&&x.stopped==MeasurementStop.ROUTE_CHANGED&&x.wifi.activeRequests==0L)
            mustFail{m.issue(MeasurementRoute.WIFI,MeasurementDirection.DOWNLOAD,1)}
        }
        check(routes.requests.count{it==MeasurementRoute.MOBILE}==2)
        println("Kotlin 2.1.10 + actual JNI + localhost HTTP fixture passed: strict route and consent; 17/32 bounded download, 41 acknowledged upload, 413 unacknowledged 8; no redirect/HTTP; TCP probe; durable quota; revoke cancels result; route-only diagnostics; repeated zero-read cap; unexpected probe cleanup. Payload only.")
    }finally{server.stop(0);dir.deleteRecursively()}
}
