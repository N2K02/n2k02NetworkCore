package dev.n2k02.networkcore
import java.io.File
import java.io.IOException
import java.security.MessageDigest
internal fun validDigest(s:String)=s.length==64 && s.all{it in '0'..'9' || it in 'a'..'f'}
internal fun digest(f:File):String{
    val md=MessageDigest.getInstance("SHA-256")
    f.inputStream().use{input->
        val buf=ByteArray(32768)
        while(true){val n=input.read(buf);if(n<0)break;if(n==0)throw IOException("Empty read");md.update(buf,0,n)}
    }
    return md.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
}
/** Private, single-process cache; complete SHA-256 verified objects only. */
class VerifiedCache(private val directory:File,private val limit:Long){
    companion object{internal val lock=Any()}
    init{require(limit>=0);require(directory.isDirectory || directory.mkdirs())}
    internal fun hit(sha:String,size:Long):File?{
        require(validDigest(sha));val f=File(directory,sha)
        if(!f.isFile)return null
        if(f.length()!=size || digest(f)!=sha){f.delete();return null}
        f.setLastModified(System.currentTimeMillis());return f
    }
    internal fun store(sha:String,size:Long,staged:File):File?{
        require(validDigest(sha))
        if(size>limit || staged.length()!=size || digest(staged)!=sha)return null
        val target=File(directory,sha)
        if(target.exists())return hit(sha,size)
        val files=directory.listFiles()?.filter{validDigest(it.name)&&it.isFile}?.sortedBy{it.lastModified()}?:emptyList()
        var used=0L
        for(f in files)used=if(Long.MAX_VALUE-used<f.length())Long.MAX_VALUE else used+f.length()
        for(f in files){if(used<=limit-size)break;val n=f.length();if(f.delete())used-=n}
        if(used>limit-size)return null
        val temp=File.createTempFile("cache-",".part",directory)
        try{
            staged.copyTo(temp,overwrite=true)
            java.io.RandomAccessFile(temp,"rw").use{it.fd.sync()}
            if(!temp.renameTo(target))return null
            return target
        }finally{temp.delete()}
    }
}
