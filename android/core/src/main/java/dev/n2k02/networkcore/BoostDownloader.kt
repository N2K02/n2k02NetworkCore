package dev.n2k02.networkcore
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

data class BoostOptions(val cellularOptIn:Boolean=false,val dailyBytes:Long=0,
    val monthlyBytes:Long=0,val workers:Int=4,val maxFileBytes:Long=512L*1024*1024){
    init{require(dailyBytes>=0 && monthlyBytes>=0 && workers in 1..8 && maxFileBytes>0)}
}
data class DownloadResult(val bytes:Long,val cellularReservedBytes:Long,val cacheHit:Boolean)
/** Blocking complete-file API. Host must exclusively own destination and staging paths. */
class BoostDownloader(private val context:Context,private val cache:VerifiedCache?=null){
    fun download(url:URL,size:Long,etag:String,sha256:String,destination:File,
        privateStaging:File,options:BoostOptions=BoostOptions(),
        cancellation:TransferCancellation=TransferCancellation()):DownloadResult{
        require(size in 1..options.maxFileBytes && validDigest(sha256))
        require(url.protocol.equals("https",true)&&url.userInfo==null)
        require(!destination.exists() && destination.parentFile?.isDirectory==true)
        require(privateStaging.isDirectory)
        synchronized(VerifiedCache.lock){
            cache?.hit(sha256,size)?.let{
                publish(it,destination,sha256,cancellation)
                return DownloadResult(size,0,true)
            }
        }
        val work=java.nio.file.Files.createTempDirectory(privateStaging.toPath(),"n2-").toFile()
        val executor=Executors.newFixedThreadPool(options.workers)
        var reserved=0L
        try{
            NetworkSession(context,options.cellularOptIn,cancellation).use{session->
                val wifi=session.wifi()?:throw IOException("Validated Wi-Fi required; use host fallback")
                val spans=RangePlanner.plan(size,options.workers)
                val mobile=if(spans.size>1 && options.dailyBytes>0 && options.monthlyBytes>0)session.mobile() else null
                val budget=MobileBudget(context)
                val completion=ExecutorCompletionService<Pair<Int,File>>(executor)
                spans.forEachIndexed{index,span->
                    val isMobile=mobile!=null && index%2==1 &&
                        budget.reserve(span.length,options.dailyBytes,options.monthlyBytes)
                    val network=if(isMobile)checkNotNull(mobile) else wifi
                    if(isMobile)reserved+=span.length
                    completion.submit(Callable{
                        session.check(network,isMobile)
                        index to RangeTransfer.fetch(network,url,span,size,etag,work,cancellation){
                            session.check(network,isMobile)
                        }
                    })
                }
                val parts=arrayOfNulls<File>(spans.size)
                try{repeat(spans.size){val (i,f)=completion.take().get();parts[i]=f}}
                catch(e:ExecutionException){cancellation.close();throw IOException("Parallel transfer failed",e.cause)}
                val assembled=File(work,"assembled")
                FileOutputStream(assembled).use{out->
                    parts.forEach{part->cancellation.check();checkNotNull(part).inputStream().use{it.copyTo(out,16384)}}
                    out.fd.sync()
                }
                if(assembled.length()!=size || digest(assembled)!=sha256)throw IOException("Digest mismatch")
                session.check(wifi,false)
                synchronized(VerifiedCache.lock){runCatching{cache?.store(sha256,size,assembled)}}
                publish(assembled,destination,sha256,cancellation)
                return DownloadResult(size,reserved,false)
            }
        }finally{
            cancellation.close();executor.shutdownNow()
            if(executor.awaitTermination(20,TimeUnit.SECONDS))work.deleteRecursively()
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
