package dev.n2k02.networkcore
import java.io.File
import java.io.IOException
internal fun validDigest(s:String)=s.length==64 && s.all{it in '0'..'9'||it in 'a'..'f'}
internal fun digest(f:File):String=RustCore.hash(f.absolutePath)?:throw IOException("Hash failed")
class VerifiedCache(private val directory:File,private val limit:Long){
    companion object{internal val lock=Any()}
    init{require(limit>=0);require(directory.isDirectory||directory.mkdirs())}
    internal fun hit(sha:String,size:Long):File?=RustCore.cache(directory.absolutePath,sha,size,limit,"")?.let(::File)
    internal fun store(sha:String,size:Long,staged:File):File?=RustCore.cache(directory.absolutePath,sha,size,limit,staged.absolutePath)?.let(::File)
}
