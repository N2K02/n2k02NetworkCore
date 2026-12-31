package dev.n2k02.networkcore

import java.io.Closeable
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean

enum class MeasurementMode { DEFAULT, WIFI_ONLY, MOBILE_ONLY, COMBINED }
enum class MeasurementRoute { DEFAULT, WIFI, MOBILE }
enum class MeasurementDirection { DOWNLOAD, UPLOAD, TCP_PROBE }
enum class MeasurementStop { BACKGROUND, ROUTE_CHANGED, VPN_OR_PROXY, ROAMING, DATA_SAVER, BATTERY_SAVER, THERMAL_LIMITED, BUDGET_DENIED, USER_CANCELLED, TIME_EXPIRED }
data class MeasurementPolicy(
    val foreground:Boolean,val userStarted:Boolean,val mobileOptIn:Boolean,
    val wifiValidated:Boolean,val mobileValidated:Boolean,val vpnOrProxy:Boolean,
    val roaming:Boolean,val dataSaver:Boolean,val batterySaver:Boolean,val thermalLimited:Boolean
) {
    internal fun flags():Int=listOf(foreground,userStarted,mobileOptIn,wifiValidated,mobileValidated,
        vpnOrProxy,roaming,dataSaver,batterySaver,thermalLimited).foldIndexed(0){i,mask,on->if(on)mask or(1 shl i)else mask}
}
data class PayloadCounters(
    val receivedPayload:Long,val sentPayload:Long,val acknowledgedUpload:Long,
    val reservedMobilePayload:Long,val activeRequests:Long,val completedRequests:Long,
    val failedRequests:Long,val latencyProbes:Long,val successfulLatencyProbes:Long,val sumTcpLatencyNs:Long
)
data class MeasurementSnapshot(
    val mode:MeasurementMode,val startedNs:Long,val sampledNs:Long,val sealed:Boolean,
    val stopped:MeasurementStop?,val mobileCapPayload:Long,val mobileReservedPayload:Long,
    val default:PayloadCounters,val wifi:PayloadCounters,val mobile:PayloadCounters
) {
    fun route(route:MeasurementRoute)=when(route){
        MeasurementRoute.DEFAULT -> default
        MeasurementRoute.WIFI -> wifi
        MeasurementRoute.MOBILE -> mobile
    }
    companion object {
        internal fun unpack(raw:LongArray):MeasurementSnapshot {
            require(raw.size==38&&raw[0]==1L&&raw.all{it>=0L}&&raw[1]<4&&raw[4]<=1L&&raw[5]<=10L&&raw[3]>=raw[2])
            fun counters(i:Int)=PayloadCounters(raw[i],raw[i+1],raw[i+2],raw[i+3],raw[i+4],raw[i+5],
                raw[i+6],raw[i+7],raw[i+8],raw[i+9])
            return MeasurementSnapshot(MeasurementMode.entries[raw[1].toInt()],raw[2],raw[3],raw[4]==1L,
                raw[5].takeIf{it>0}?.let{MeasurementStop.entries[it.toInt()-1]},raw[6],raw[7],counters(8),counters(18),counters(28))
        }
    }
}
class MeasurementFailure(val code:Long):IOException("ARNE measurement stopped or denied (code=$code)")
internal data class MeasurementBudget(val privatePath:String,val dailyPayloadCap:Long,val monthlyPayloadCap:Long,
    val legacyQuotaPresent:()->Boolean, val date:()->String={LocalDate.now().toString()})
internal object MeasurementNative {
    @JvmStatic external fun version():Int
    @JvmStatic external fun start(mode:Int,policy:Int,now:Long,duration:Long,cap:Long):Long
    @JvmStatic external fun policy(handle:Long,flags:Int,now:Long):Long
    @JvmStatic external fun issue(handle:Long,route:Int,direction:Int,max:Long,now:Long,dir:String,date:String,daily:Long,monthly:Long):Long
    @JvmStatic external fun allow(handle:Long,id:Long,now:Long):Long
    @JvmStatic external fun record(handle:Long,id:Long,n:Long,now:Long):Long
    @JvmStatic external fun complete(handle:Long,id:Long,ok:Int,acked:Long,now:Long):Long
    @JvmStatic external fun probe(handle:Long,id:Long,latency:Long,now:Long):Long
    @JvmStatic external fun sample(handle:Long,now:Long,seal:Int):LongArray?
    @JvmStatic external fun revoke(handle:Long,why:Int):Long
    @JvmStatic external fun close(handle:Long)
}
class MeasurementTicket internal constructor(internal val owner:MeasurementLease,internal val id:Long,
    val route:MeasurementRoute,val direction:MeasurementDirection,val maxPayload:Long)
class MeasurementLease private constructor(private val handle:Long,private val clockNs:()->Long,
    private val budget:MeasurementBudget?):Closeable{
    private val closed=AtomicBoolean(false)
    private fun checkOpen(){if(closed.get())throw MeasurementFailure(-1)}
    private fun validate(n:Long):Long{if(n<0)throw MeasurementFailure(n);return n}
    private fun id(ticket:MeasurementTicket):Long{checkOpen();if(ticket.owner!==this)throw MeasurementFailure(-4);return ticket.id}
    fun updatePolicy(policy:MeasurementPolicy){checkOpen();validate(MeasurementNative.policy(handle,policy.flags(),clockNs()))}
    fun issue(route:MeasurementRoute,direction:MeasurementDirection,maxPayload:Long):MeasurementTicket{
        checkOpen()
        val b=if(route==MeasurementRoute.MOBILE&&maxPayload>0){
            budget?.takeUnless{it.legacyQuotaPresent()}?:throw MeasurementFailure(-108)
        }else null
        val n=validate(MeasurementNative.issue(handle,route.ordinal,direction.ordinal,maxPayload,clockNs(),
            b?.privatePath.orEmpty(),b?.date?.invoke().orEmpty(),b?.dailyPayloadCap?:0,b?.monthlyPayloadCap?:0))
        if(n==0L)throw MeasurementFailure(-2)
        return MeasurementTicket(this,n,route,direction,maxPayload)
    }
    fun allow(ticket:MeasurementTicket)=validate(MeasurementNative.allow(handle,id(ticket),clockNs()))
    fun record(ticket:MeasurementTicket,n:Long){validate(MeasurementNative.record(handle,id(ticket),n,clockNs()))}
    fun complete(ticket:MeasurementTicket,success:Boolean,acknowledgedUpload:Long=0){
        validate(MeasurementNative.complete(handle,id(ticket),if(success)1 else 0,acknowledgedUpload,clockNs()))
    }
    fun probe(ticket:MeasurementTicket,latencyNs:Long?){
        validate(MeasurementNative.probe(handle,id(ticket),latencyNs?:-1L,clockNs()))
    }
    fun snapshot():MeasurementSnapshot{
        checkOpen()
        val raw=MeasurementNative.sample(handle,clockNs(),0)?:MeasurementNative.sample(handle,clockNs(),0)?:throw MeasurementFailure(-1)
        return MeasurementSnapshot.unpack(raw)
    }
    fun seal():MeasurementSnapshot{
        checkOpen()
        return MeasurementSnapshot.unpack(MeasurementNative.sample(handle,clockNs(),1)?:throw MeasurementFailure(-1))
    }
    fun revoke(reason:MeasurementStop){if(!closed.get())MeasurementNative.revoke(handle,reason.ordinal+1)}
    override fun close(){if(closed.compareAndSet(false,true))MeasurementNative.close(handle)}
    companion object {
        // Missing or older library: explicit sessions unavailable before
        // any Android network acquisition; default path remains unchanged.
        val available:Boolean get()=RustCore.available && try{MeasurementNative.version()==1}
            catch(_:LinkageError){false} catch(_:SecurityException){false}
        // Android network/policy host is the only caller in production.
        internal fun start(mode:MeasurementMode,policy:MeasurementPolicy,durationNs:Long,capPayload:Long,
            clockNs:()->Long,budget:MeasurementBudget?):MeasurementLease {
            if(!available)throw MeasurementFailure(-1)
            if(mode==MeasurementMode.MOBILE_ONLY||mode==MeasurementMode.COMBINED){
                if(budget==null||budget.legacyQuotaPresent()||budget.dailyPayloadCap<=0||budget.monthlyPayloadCap<=0)
                    throw MeasurementFailure(-108)
            }
            val id=try{MeasurementNative.start(mode.ordinal,policy.flags(),clockNs(),durationNs,capPayload)}
                catch(_:UnsatisfiedLinkError){throw MeasurementFailure(-1)}
            if(id<=0)throw MeasurementFailure(id)
            return MeasurementLease(id,clockNs,budget)
        }
    }
}
