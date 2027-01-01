package dev.n2k02.networkcore
import java.io.File
class VerifiedCache(private val directory:File,private val limit:Long){
    companion object{internal val lock=Any()}
    init{require(limit>=0);require(directory.isDirectory||directory.mkdirs())}
    internal fun hit(sha:String,size:Long):File?=if(!RustCore.available)null else
        try{RustCore.cache(directory.absolutePath,sha,size,limit,"")?.let(::File)}catch(_:LinkageError){null}
    internal fun store(sha:String,size:Long,staged:File):File?=if(!RustCore.available)null else
        try{RustCore.cache(directory.absolutePath,sha,size,limit,staged.absolutePath)?.let(::File)}catch(_:LinkageError){null}
}
