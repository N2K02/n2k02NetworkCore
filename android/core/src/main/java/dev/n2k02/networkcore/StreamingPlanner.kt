package dev.n2k02.networkcore

/** Shared native policy and exact progressive response verification. */
object StreamingPlanner {
    fun workers(current:Int,cap:Int,throughput:Long,target:Long,constrained:Boolean):Int =
        RustCore.workers(current,cap,throughput,target,constrained)
    fun validRange(status:Int,range:String,length:Long,encoding:String,start:Long,end:Long,total:Long,actualTag:String,expectedTag:String):Boolean =
        RustCore.validate(status,range,length,encoding,start,end,total,actualTag,expectedTag)
}
