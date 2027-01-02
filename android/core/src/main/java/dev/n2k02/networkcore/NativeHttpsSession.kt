package dev.n2k02.networkcore

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.CancellationSignal
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import dev.n2k02.networkcore.ArneTelemetry.*

/** Optional native transport for explicit, public HTTPS range sessions.
 * The app must separately opt in, enforce quota and policy, and close on revocation.
 * Do not retry a failed native TLS request using a different verifier. */
internal object NativeTlsBridge {
    val available:Boolean = try { System.loadLibrary("n2k02_native_tls_lab"); true } catch (_:LinkageError){false}
    @JvmStatic external fun initialize(context:Context):Boolean
    @JvmStatic external fun open(handle:Long,host:String):Long
    @JvmStatic external fun fetch(id:Long,path:String,start:Long,end:Long,total:Long,etag:String,addresses:Array<String>,bridge:NativeHttpsSession):ByteArray?
    @JvmStatic external fun poolCounts():LongArray?
    @JvmStatic external fun close(id:Long)
    fun reportPool(){
        try { val raw=poolCounts(); if(raw?.size==2 && raw[0] in 0L..512L && raw[1] in 0L..64L) ArneDiagnostics.log.nativePool(raw[0].toInt(),raw[1].toInt()) }
        catch(_:LinkageError){}
    }
}
class NativeHttpsSession private constructor(
    private val cm:ConnectivityManager,private val network:Network,private val host:String,
    private val policy:()->Boolean,id:Long
):Closeable{
    private val session=AtomicLong(id)
    private val pending=HashSet<CancellationSignal>()
    private val lock=Any()
    // JNI uses this method during each streamed body write.
    fun permitted():Boolean=try{
        val c=cm.getNetworkCapabilities(network)
        session.get()!=0L&&policy()&&c!=null&&c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)&&
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)&&!c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)&&
            (!c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)||c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING))&&
            cm.defaultProxy==null&&cm.getLinkProperties(network)?.httpProxy==null&&
            cm.allNetworks.none{cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)==true}
    }catch(_:RuntimeException){false}

    private fun resolve():Array<String>{
        if(Build.VERSION.SDK_INT<29||!permitted())throw IOException("Native DNS unavailable")
        val signal=CancellationSignal()
        synchronized(lock){if(!permitted())throw IOException("Session revoked");pending.add(signal)}
        try{
            val latch=CountDownLatch(1)
            val result=AtomicReference<List<InetAddress>?>(null)
            DnsResolver.getInstance().query(network,host,0,Executor{it.run()},signal,
                object:DnsResolver.Callback<List<InetAddress>>{
                    override fun onAnswer(answer:List<InetAddress>,rcode:Int){if(rcode==0)result.set(answer);latch.countDown()}
                    override fun onError(error:DnsResolver.DnsException){latch.countDown()}
                })
            val expires=System.nanoTime()+TimeUnit.SECONDS.toNanos(8)
            while(permitted()&&System.nanoTime()<expires){
                if(latch.await(100,TimeUnit.MILLISECONDS)){
                    return result.get()?.take(16)?.mapNotNull{it.hostAddress}?.toTypedArray()?.takeIf{it.isNotEmpty()}
                        ?:throw IOException("Network DNS failed")
                }
            }
            throw IOException("DNS timeout or cancelled")
        }finally{
            signal.cancel()
            synchronized(lock){pending.remove(signal)}
        }
    }
    fun fetch(path:String,span:ByteSpan,total:Long,etag:String):ByteArray{
        require(span.end<=total&&span.length<=2*1024*1024&&path.startsWith("/")&&!path.contains('?')&&!path.contains('#'))
        val caps=runCatching{cm.getNetworkCapabilities(network)}.getOrNull()
        val route=when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true -> Route.WIFI
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)==true -> Route.MOBILE
            else -> Route.EXPLICIT_UNKNOWN
        }
        val stats=ArneDiagnostics.log.begin(route,Purpose.NATIVE)
        try {
            if(!permitted()){
                ArneDiagnostics.log.event(Event.BLOCK,Purpose.NATIVE,Reason.POLICY_CHANGED)
                throw IOException("Session revoked")
            }
            val addresses=resolve()
            val id=session.get()
            if(id==0L||!permitted())throw IOException("Session revoked")
            return NativeTlsBridge.fetch(id,path,span.start,span.end,total,etag,addresses,this)
                ?.also{stats.payload(it.size)}
                ?:throw IOException("Native HTTPS failed; no automatic trust fallback")
        } catch(e:Exception) {
            ArneDiagnostics.log.event(Event.BLOCK,Purpose.NATIVE,Reason.IO)
            throw e
        } finally { stats.close(); NativeTlsBridge.reportPool() }
    }
    override fun close(){
        val id=session.getAndSet(0)
        synchronized(lock){pending.forEach{it.cancel()};pending.clear()}
        if(id!=0L){NativeTlsBridge.close(id);NativeTlsBridge.reportPool();ArneDiagnostics.log.flush(true)}
    }
    companion object{
        /** Returns null only before any native request, allowing platform transport selection. */
        fun open(context:Context,network:Network,host:String,policy:()->Boolean):NativeHttpsSession?{
            if(Build.VERSION.SDK_INT<29||!NativeTlsBridge.available||!policy()||host.length>253||
                !host.contains('.')||!host.last().isLetter()||!host.all{it in 'a'..'z'||it in 'A'..'Z'||it in '0'..'9'||it=='.'||it=='-'})return null
            val cm=context.getSystemService(ConnectivityManager::class.java)
            if(!NativeTlsBridge.initialize(context.applicationContext))return null
            val id=NativeTlsBridge.open(network.networkHandle,host)
            if(id==0L)return null
            val result=NativeHttpsSession(cm,network,host,policy,id)
            return if(result.permitted())result else {result.close();null}
        }
    }
}
