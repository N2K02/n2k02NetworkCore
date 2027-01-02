package dev.n2k02.networkcore

import java.io.File
import java.io.IOException

internal fun validDigest(s:String)=s.length==64 && s.all{it in '0'..'9'||it in 'a'..'f'}
internal fun digest(f:File):String {
    if(!RustCore.available)throw IOException("Native digest unavailable")
    return try{RustCore.hash(f.absolutePath)?:throw IOException("Hash failed")}
    catch(_:LinkageError){throw IOException("Native digest unavailable")}
}
internal fun validUpdateRange(status:Int,range:String,length:Long,encoding:String,start:Long,end:Long,total:Long,actualTag:String,expectedTag:String):Boolean =
    if(!RustCore.available)false else try { RustCore.validate(status,range,length,encoding,start,end,total,actualTag,expectedTag) }
    catch(_:LinkageError){false}
