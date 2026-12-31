package dev.n2k02.networkcore

/** Shared native policy and exact progressive response verification. */
object StreamingPlanner {
    /** Check before selecting the optional native path. Host remains responsible for secure fallback. */
    val nativeAvailable:Boolean get()=RustCore.available
    fun workers(current:Int,cap:Int,throughput:Long,target:Long,constrained:Boolean):Int =
        if(!nativeAvailable)1 else try { RustCore.workers(current,cap,throughput,target,constrained) }
        catch(_:LinkageError){1}
    fun validRange(status:Int,range:String,length:Long,encoding:String,start:Long,end:Long,total:Long,actualTag:String,expectedTag:String):Boolean =
        if(!nativeAvailable)false else try { RustCore.validate(status,range,length,encoding,start,end,total,actualTag,expectedTag) }
        catch(_:LinkageError){false}
}
