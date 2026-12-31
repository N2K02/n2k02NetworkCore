package dev.n2k02.networkcore
import java.io.Closeable
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.Socket
import java.net.InetSocketAddress

// Implemented by a trusted Android route host; tests use explicit loopback fake.
internal interface MeasurementConnections:Closeable {
    fun check(route:MeasurementRoute)
    fun open(route:MeasurementRoute,url:URL):HttpURLConnection
    // Return a pre-bound, unconnected socket and a per-network resolved address.
    fun socket(route:MeasurementRoute,host:String,port:Int):Pair<Socket,InetSocketAddress>
    fun track(close:()->Unit):Closeable
}
data class MeasuredTransfer(val payload:Long,val status:Int,val capReached:Boolean,val acknowledgedUpload:Long=0L)
class SpeedMeasurementTransport internal constructor(
    private val lease:MeasurementLease,private val connections:MeasurementConnections,
    private val clockNs:()->Long, private val telemetry:ArneTelemetry?=null
) {
    private fun begin(route:MeasurementRoute)=telemetry?.begin(when(route){
        MeasurementRoute.DEFAULT->ArneTelemetry.Route.DEFAULT
        MeasurementRoute.WIFI->ArneTelemetry.Route.WIFI
        MeasurementRoute.MOBILE->ArneTelemetry.Route.MOBILE
    },ArneTelemetry.Purpose.PROBE)
    private fun secure(url:URL){require(url.protocol.equals("https",true)&&url.userInfo==null&&url.host.isNotBlank())}
    private fun prepare(c:HttpURLConnection) {
        c.instanceFollowRedirects=false;c.useCaches=false;c.connectTimeout=8000;c.readTimeout=12000
        c.setRequestProperty("Cache-Control","no-cache")
        c.setRequestProperty("Accept-Encoding","identity")
        c.setRequestProperty("User-Agent","SpeedTester-Android/1.0")
    }
    /** Keep caller's existing random nonce, accepted payload types, test clock
     * and saturation algorithm. This only instruments explicitly routed traffic. */
    fun download(route:MeasurementRoute,url:URL,maxPayload:Long,acceptType:(String?)->Boolean,
                 onPayload:(Long)->Unit={}):MeasuredTransfer {
        secure(url);connections.check(route)
        val t=lease.issue(route,MeasurementDirection.DOWNLOAD,maxPayload)
        val attempt=begin(route)
        var finished=false
        try {
            connections.check(route)
            val c=connections.open(route,url)
            try{
                connections.track{c.disconnect()}.use{
                    prepare(c);c.requestMethod="GET"
                    val status=c.responseCode
                    if(status !in 200..299||!acceptType(c.contentType)||c.contentLengthLong==0L||
                        c.contentEncoding?.let{!it.equals("identity",true)}==true)
                        throw IOException("Invalid speed test response (HTTP $status)")
                    var payload=0L;var capped=false
                    c.inputStream.use{input->
                        val buf=ByteArray(128*1024)
                        var zeroReads=0
                        while(true){
                            connections.check(route)
                            val left=lease.allow(t)
                            if(left==0L){capped=true;break}
                            val n=input.read(buf,0,minOf(left,buf.size.toLong()).toInt())
                            if(n<0)break
                            if(n==0){if(++zeroReads>=8)throw IOException("Repeated zero-byte reads");continue}
                            zeroReads=0
                            // Generic diagnostics count the actual successful read even if the lease
                            // is revoked concurrently; invalidated measurement counters stay closed.
                            attempt?.payload(n);lease.record(t,n.toLong());payload+=n;onPayload(n.toLong())
                        }
                    }
                    if(payload==0L)throw IOException("Empty speed test payload")
                    connections.check(route);lease.complete(t,true);finished=true
                    return MeasuredTransfer(payload,status,capped)
                }
            }finally{c.disconnect()}
        }finally{attempt?.close();if(!finished)runCatching{lease.complete(t,false)}}
    }
    /** Server acceptance callback keeps existing upload sizing semantics.
     * Count actual outgoing bytes, but acknowledge only after accepted status. */
    fun upload(route:MeasurementRoute,url:URL,payload:ByteArray,size:Int,
               accepted:(Int,Int,Long)->Boolean,onPayload:(Long)->Unit={}):MeasuredTransfer {
        secure(url);require(size in 1..payload.size);connections.check(route)
        val t=lease.issue(route,MeasurementDirection.UPLOAD,size.toLong())
        // Generic PROBE payload samples represent download bytes only.
        // Sent versus server-acknowledged upload stays in measurement counters.
        val attempt=begin(route)
        var finished=false
        try{
            connections.check(route)
            val c=connections.open(route,url)
            try{
                connections.track{c.disconnect()}.use{
                    prepare(c);c.requestMethod="POST";c.doOutput=true
                    c.setFixedLengthStreamingMode(size)
                    c.setRequestProperty("Content-Type","application/octet-stream")
                    var sent=0
                    val began=clockNs()
                    c.outputStream.use{out->
                        while(sent<size){
                            connections.check(route)
                            val n=minOf(size-sent,16*1024,lease.allow(t).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                            if(n<=0)throw IOException("Payload cap ended during upload")
                            out.write(payload,sent,n);lease.record(t,n.toLong());sent+=n;onPayload(n.toLong())
                        }
                    }
                    connections.check(route)
                    val status=c.responseCode
                    val ack=accepted(status,size,(clockNs()-began).coerceAtLeast(0L))&&status in 200..299
                    val bytes=if(ack)sent.toLong()else 0L
                    lease.complete(t,ack,bytes);finished=true
                    return MeasuredTransfer(sent.toLong(),status,true,bytes)
                }
            }finally{c.disconnect()}
        }finally{attempt?.close();if(!finished)runCatching{lease.complete(t,false)}}
    }
    fun tcpLatency(route:MeasurementRoute,host:String,port:Int,timeoutMs:Int=1100):Long?{
        require(host.isNotBlank()&&host.length<=253&&port in 1..65535&&timeoutMs in 1..5000)
        connections.check(route)
        val t=lease.issue(route,MeasurementDirection.TCP_PROBE,0)
        val attempt=begin(route)
        var finished=false
        try {
        val result=try{
            val (socket,address)=connections.socket(route,host,port)
            socket.use{
                connections.track{socket.close()}.use{
                    connections.check(route);val began=clockNs();socket.connect(address,timeoutMs)
                    connections.check(route);(clockNs()-began).coerceAtLeast(0L)
                }
            }
        }catch(e:IOException){null}
        lease.probe(t,result);finished=true
        return result
        }finally{attempt?.close();if(!finished)runCatching{lease.probe(t,null)}}
    }
}
