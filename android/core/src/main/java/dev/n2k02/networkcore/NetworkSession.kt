package dev.n2k02.networkcore
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities as Caps
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Foreground explicit-network session; never binds the process. */
internal class NetworkSession(context:Context,private val optIn:Boolean,
    private val cancel:TransferCancellation):Closeable {
    private val cm=context.getSystemService(ConnectivityManager::class.java)
    private val pm=context.getSystemService(PowerManager::class.java)
    private val ready=CountDownLatch(1)
    @Volatile private var cell:Network?=null
    @Volatile private var requested=false
    @Volatile private var closed=false
    private val callback=object:ConnectivityManager.NetworkCallback(){
        override fun onCapabilitiesChanged(n:Network,c:Caps){
            if(closed)return
            if(eligible(c,Caps.TRANSPORT_CELLULAR) && c.hasCapability(Caps.NET_CAPABILITY_NOT_ROAMING) && allowed()){
                cell=n;ready.countDown()
            }else if(cell==n){cell=null;cancel.close()}
        }
        override fun onLost(n:Network){if(cell==n){cell=null;cancel.close()}}
        override fun onUnavailable(){ready.countDown()}
    }
    private fun eligible(c:Caps?,transport:Int)=c!=null && c.hasTransport(transport) &&
        !c.hasTransport(Caps.TRANSPORT_VPN) && c.hasCapability(Caps.NET_CAPABILITY_VALIDATED) &&
        c.hasCapability(Caps.NET_CAPABILITY_INTERNET) && c.hasCapability(Caps.NET_CAPABILITY_NOT_VPN)
    private fun noVpnOrProxy():Boolean {
        return try {
            val n=cm.activeNetwork ?: return false
            val c=cm.getNetworkCapabilities(n) ?: return false
            !c.hasTransport(Caps.TRANSPORT_VPN) && c.hasCapability(Caps.NET_CAPABILITY_NOT_VPN) &&
                cm.defaultProxy==null && cm.allNetworks.none {
                    cm.getNetworkCapabilities(it)?.hasTransport(Caps.TRANSPORT_VPN)==true
                }
        }catch(_:RuntimeException){false}
    }
    private fun allowed():Boolean=try{
        optIn && Build.VERSION.SDK_INT>=29 && noVpnOrProxy() &&
            cm.restrictBackgroundStatus==ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED &&
            !pm.isPowerSaveMode && pm.currentThermalStatus<PowerManager.THERMAL_STATUS_MODERATE
    }catch(_:RuntimeException){false}
    fun wifi():Network?=cm.activeNetwork?.takeIf{
        noVpnOrProxy() && eligible(cm.getNetworkCapabilities(it),Caps.TRANSPORT_WIFI) &&
            cm.getLinkProperties(it)?.httpProxy==null
    }
    private fun mobileEligible(n:Network)=eligible(cm.getNetworkCapabilities(n),Caps.TRANSPORT_CELLULAR) &&
        Build.VERSION.SDK_INT>=29 &&
        cm.getNetworkCapabilities(n)?.hasCapability(Caps.NET_CAPABILITY_NOT_ROAMING)==true &&
        cm.getLinkProperties(n)?.httpProxy==null
    fun mobile():Network?{
        if(!allowed())return null
        try{
            val req=NetworkRequest.Builder().addTransportType(Caps.TRANSPORT_CELLULAR)
                .addCapability(Caps.NET_CAPABILITY_INTERNET).addCapability(Caps.NET_CAPABILITY_NOT_VPN).build()
            cm.requestNetwork(req,callback,5000);requested=true
            ready.await(6,TimeUnit.SECONDS)
            return cell?.takeIf{allowed() && mobileEligible(it)}
        }catch(_:SecurityException){return null}
    }
    fun check(n:Network,mobile:Boolean){
        cancel.check()
        if(closed || !noVpnOrProxy() || (if(mobile) !allowed() || cell!=n || !mobileEligible(n) else wifi()!=n)){
            cancel.close();throw IOException("Network policy changed")
        }
    }
    override fun close(){
        closed=true;cancel.close()
        if(requested)runCatching{cm.unregisterNetworkCallback(callback)}
        ready.countDown()
    }
}
