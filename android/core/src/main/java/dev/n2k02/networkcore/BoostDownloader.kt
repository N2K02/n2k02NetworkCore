package dev.n2k02.networkcore
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URL
import java.util.concurrent.atomic.AtomicLong
import dev.n2k02.networkcore.ArneTelemetry.*

data class BoostOptions(val cellularOptIn:Boolean=false,val dailyBytes:Long=0,
    val monthlyBytes:Long=0,val workers:Int=4,val maxFileBytes:Long=512L*1024*1024){
    init{require(dailyBytes>=0 && monthlyBytes>=0 && workers in 1..8 && maxFileBytes>0)}
}
data class DownloadResult(val bytes:Long,val cellularReservedBytes:Long,val cacheHit:Boolean)
/** Blocking complete-file API. Host must exclusively own destination and staging paths. */
class BoostDownloader(private val context:Context,private val cache:VerifiedCache?=null){
    companion object { private val downloadLock = Any() }
    fun download(url:URL,size:Long,etag:String,sha256:String,destination:File,
        privateStaging:File,options:BoostOptions=BoostOptions(),
        cancellation:TransferCancellation=TransferCancellation()):DownloadResult { synchronized(downloadLock) {
        require(size in 1..options.maxFileBytes && validDigest(sha256))
        require(url.protocol.equals("https",true)&&url.userInfo==null)
        require(!destination.exists() && destination.parentFile?.isDirectory==true)
        require(privateStaging.isDirectory)
        if(!RustCore.available) {
            ArneDiagnostics.log.event(Event.FALLBACK,Purpose.UPDATE,Reason.UNAVAILABLE)
            throw IOException("Native NetworkCore unavailable; use verified host transport")
        }
        synchronized(VerifiedCache.lock){
            cache?.hit(sha256,size)?.let{
                ArneDiagnostics.log.event(Event.CACHE_HIT,Purpose.UPDATE,value=size)
                publish(it,destination,sha256,cancellation)
                ArneDiagnostics.log.flush(true)
                return DownloadResult(size,0,true)
            }
            if(cache!=null) ArneDiagnostics.log.event(Event.CACHE_MISS,Purpose.UPDATE)
        }
        val work=java.nio.file.Files.createTempDirectory(privateStaging.toPath(),"n2-").toFile()
        val reserved=AtomicLong(0)
        val partialRoot=File(privateStaging,"networkcore-partial-v1")
        require(partialRoot.isDirectory || partialRoot.mkdirs())
        try{
            NetworkSession(context,options.cellularOptIn,cancellation).use{session->
                val wifi=session.wifi()?:run {
                    ArneDiagnostics.log.event(Event.FALLBACK,Purpose.UPDATE,Reason.UNAVAILABLE)
                    throw IOException("Validated Wi-Fi required; use host fallback")
                }
                val spans=RangePlanner.plan(size,options.workers)
                val mobile=if(spans.size>1 && options.dailyBytes>0 && options.monthlyBytes>0)session.mobile() else null
                val budget=MobileBudget(context)
                val bridge=NativeTransferBridge({index,span->
                    val isMobile=mobile!=null && index%2==1 &&
                        budget.reserve(span.length,options.dailyBytes,options.monthlyBytes)
                    val network=if(isMobile)checkNotNull(mobile) else wifi
                    if(isMobile)reserved.addAndGet(span.length)
                    else if(mobile!=null && index%2==1) ArneDiagnostics.log.event(Event.FALLBACK,Purpose.UPDATE,Reason.QUOTA)
                    session.check(network,isMobile)
                    RangeTransfer.fetchMeasured(network,url,span,size,etag,work,cancellation,if(isMobile)Route.MOBILE else Route.WIFI){
                        session.check(network,isMobile)
                    }.absolutePath
                },cancellation)
                val path=try{RustCore.download(partialRoot.absolutePath,work.absolutePath,size,etag,sha256,options.workers,bridge)}
                    catch(_:LinkageError){throw IOException("Native download unavailable; completed segments retained")}
                    ?:throw IOException("Native download failed; completed segments retained")
                val assembled=File(path)
                session.check(wifi,false)
                synchronized(VerifiedCache.lock){
                    if(cache!=null){
                        val stored=runCatching{cache?.store(sha256,size,assembled)}.getOrNull()
                        ArneDiagnostics.log.event(if(stored!=null)Event.CACHE_STORE else Event.BLOCK,
                            Purpose.UPDATE,if(stored!=null)Reason.NONE else Reason.CACHE_ERROR,value=if(stored!=null)size else 0)
                    }
                }
                publish(assembled,destination,sha256,cancellation)
                File(partialRoot,sha256).deleteRecursively()
                return DownloadResult(size,reserved.get(),false)
            }
        }finally{
            cancellation.close()
            work.deleteRecursively()
            ArneDiagnostics.log.flush(true)
        }
    }
    }
    private fun publish(source:File,destination:File,sha:String,cancel:TransferCancellation){
        val tmp=File.createTempFile("n2-publish-",".part",destination.parentFile)
        try{
            FileOutputStream(tmp).use{out->
                source.inputStream().use{input->
                    val buf=ByteArray(16384)
                    while(true){cancel.check();val n=input.read(buf);if(n<0)break;out.write(buf,0,n)}
                };out.fd.sync()
            }
            if(digest(tmp)!=sha)throw IOException("Digest mismatch")
            cancel.check()
            if(destination.exists() || !tmp.renameTo(destination))throw IOException("Cannot publish download")
        }finally{tmp.delete()}
    }
}
