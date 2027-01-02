package dev.n2k02.networkcore

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities as Caps
import android.net.NetworkRequest
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/**
 * Explicit foreground route lease. Ordinary DEFAULT mode must continue
 * through the caller's original platform-selected transport (VPN included).
 * No process-wide bind, no automatic retry on a different route.
 * Host must close immediately on lifecycle stop/Quit and cancel its worker
 * scopes. A blocking per-network DNS lookup can outlive cancellation;
 * its result is checked again and never opens an unapproved connection.
 */
class AndroidMeasurementRoutes private constructor(
    context:Context,private val mode:MeasurementMode,
    private val userStarted:Boolean,private val mobileOptIn:Boolean,
    private val foreground:()->Boolean
):MeasurementConnections {
    private val app=context.applicationContext
    private val cm=requireNotNull(app.getSystemService(ConnectivityManager::class.java))
    private val pm=requireNotNull(app.getSystemService(PowerManager::class.java))
    private val lock=Any()
    private val cleanup=mutableListOf<()->Unit>()
    private val active=mutableMapOf<Any,()->Unit>()
    private val ready=CountDownLatch(1)
    private val initialDefault=cm.activeNetwork
    @Volatile private var wifi:Network?=null
    @Volatile private var mobile:Network?=null
    @Volatile private var closed=false
    @Volatile private var meter:MeasurementLease?=null
    val measurement:MeasurementLease get()=meter?:throw IOException("ARNE route lease unavailable")
    fun speedTransport():SpeedMeasurementTransport=SpeedMeasurementTransport(measurement,this,SystemClock::elapsedRealtimeNanos,ArneDiagnostics.log)
    private val wantsWifi=mode==MeasurementMode.WIFI_ONLY||mode==MeasurementMode.COMBINED
    private val wantsMobile=mode==MeasurementMode.MOBILE_ONLY||mode==MeasurementMode.COMBINED

    private fun blockedProxyOrVpn():Boolean = try {
        val caps=cm.getNetworkCapabilities(cm.activeNetwork)
        caps==null||caps.hasTransport(Caps.TRANSPORT_VPN)||!caps.hasCapability(Caps.NET_CAPABILITY_NOT_VPN)||
            cm.defaultProxy!=null||cm.allNetworks.any{cm.getNetworkCapabilities(it)?.hasTransport(Caps.TRANSPORT_VPN)==true}
    }catch(_:RuntimeException){true}
    private fun eligible(network:Network?,transport:Int):Boolean=try{
        if(network==null)false else {
            val caps=cm.getNetworkCapabilities(network)
            caps!=null&&caps.hasTransport(transport)&&!caps.hasTransport(Caps.TRANSPORT_VPN)&&
                caps.hasCapability(Caps.NET_CAPABILITY_VALIDATED)&&caps.hasCapability(Caps.NET_CAPABILITY_INTERNET)&&
                caps.hasCapability(Caps.NET_CAPABILITY_NOT_VPN)&&
                (transport!=Caps.TRANSPORT_CELLULAR||caps.hasCapability(Caps.NET_CAPABILITY_NOT_ROAMING))&&
                cm.getLinkProperties(network)?.let{it.httpProxy==null}==true
        }
    }catch(_:RuntimeException){false}
    private fun mobileAllowedBeforeRequest():Boolean=try{
        userStarted&&mobileOptIn&&foreground()&&Build.VERSION.SDK_INT>=29&&!blockedProxyOrVpn()&&
            cm.restrictBackgroundStatus==ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED&&
            !pm.isPowerSaveMode&&pm.currentThermalStatus<PowerManager.THERMAL_STATUS_MODERATE
    }catch(_:RuntimeException){false}
    private fun policy():MeasurementPolicy=try{
        MeasurementPolicy(
            !closed&&foreground(),userStarted,mobileOptIn,eligible(wifi,Caps.TRANSPORT_WIFI),
            eligible(mobile,Caps.TRANSPORT_CELLULAR),blockedProxyOrVpn(),
            wantsMobile&&!eligible(mobile,Caps.TRANSPORT_CELLULAR),
            cm.restrictBackgroundStatus!=ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED,
            pm.isPowerSaveMode,Build.VERSION.SDK_INT<29||pm.currentThermalStatus>=PowerManager.THERMAL_STATUS_MODERATE
        )
    }catch(_:RuntimeException){
        MeasurementPolicy(false,userStarted,mobileOptIn,false,false,true,true,true,true,true)
    }
    private fun evaluate() {
        if(closed)return
        if(runCatching{cm.activeNetwork!=initialDefault}.getOrDefault(true)){revoke(MeasurementStop.ROUTE_CHANGED);return}
        val m=meter
        if(m!=null)try{m.updatePolicy(policy())}catch(e:MeasurementFailure){
            val reason=( -100L-e.code).takeIf{it in 1..10}?.let{MeasurementStop.entries[it.toInt()-1]}
                ?:MeasurementStop.ROUTE_CHANGED
            revoke(reason)
        }
        // Before meter start, decline explicit acquisition if policy is no
        // longer allowed. The ready latch plus synchronous final check handles
        // mobile callback validation without speculative traffic.
        if(m==null&&wantsMobile&&!mobileAllowedBeforeRequest())revoke(MeasurementStop.ROUTE_CHANGED)
    }
    private fun register(start:()->Unit,stop:()->Unit) = synchronized(lock) {
        if(closed)throw IOException("ARNE route lease ended")
        start();cleanup.add(stop)
    }
    private val defaultCallback=object:ConnectivityManager.NetworkCallback(){
        override fun onAvailable(network:Network){if(network!=initialDefault)revoke(MeasurementStop.ROUTE_CHANGED)else evaluate()}
        override fun onLost(network:Network){if(network==initialDefault)revoke(MeasurementStop.ROUTE_CHANGED)}
        override fun onCapabilitiesChanged(network:Network,caps:Caps){evaluate()}
        override fun onLinkPropertiesChanged(network:Network,props:android.net.LinkProperties){evaluate()}
    }
    private val wifiCallback=object:ConnectivityManager.NetworkCallback(){
        override fun onLost(network:Network){if(network==wifi)revoke(MeasurementStop.ROUTE_CHANGED)}
        override fun onCapabilitiesChanged(network:Network,caps:Caps){if(network==wifi)evaluate()}
        override fun onLinkPropertiesChanged(network:Network,props:android.net.LinkProperties){if(network==wifi)evaluate()}
    }
    private val mobileCallback=object:ConnectivityManager.NetworkCallback(){
        override fun onCapabilitiesChanged(network:Network,caps:Caps){
            if(closed)return
            val prior=mobile
            if(prior!=null&&prior!=network){revoke(MeasurementStop.ROUTE_CHANGED);return}
            if(eligible(network,Caps.TRANSPORT_CELLULAR)&&mobileAllowedBeforeRequest()){
                mobile=network;ready.countDown();evaluate()
            }else if(prior==network)revoke(MeasurementStop.ROUTE_CHANGED)
        }
        override fun onLinkPropertiesChanged(network:Network,props:android.net.LinkProperties){
            if(network==mobile)evaluate()
        }
        override fun onLost(network:Network){if(network==mobile)revoke(MeasurementStop.ROUTE_CHANGED)}
        override fun onUnavailable(){ready.countDown()}
    }
    private val policyReceiver=object:BroadcastReceiver(){
        override fun onReceive(context:Context?,intent:Intent?){evaluate()}
    }
    private fun setup(durationNs:Long,capPayload:Long,dailyPayload:Long,monthlyPayload:Long){
        if(mode==MeasurementMode.DEFAULT||!userStarted||!foreground())
            throw IOException("Explicit foreground route selection required")
        if(blockedProxyOrVpn())throw IOException("Explicit route unavailable through VPN or proxy")
        val prefs=app.getSharedPreferences("n2k02_network_budget_v1",Context.MODE_PRIVATE)
        if(wantsMobile&&prefs.contains("day"))throw IOException("Existing mobile quota must be migrated first")
        if(wantsWifi){
            wifi=initialDefault?.takeIf{eligible(it,Caps.TRANSPORT_WIFI)}
                ?:throw IOException("Validated active Wi-Fi required")
        }
        register({cm.registerDefaultNetworkCallback(defaultCallback)},{cm.unregisterNetworkCallback(defaultCallback)})
        if(wantsWifi){
            val req=NetworkRequest.Builder().addTransportType(Caps.TRANSPORT_WIFI)
                .addCapability(Caps.NET_CAPABILITY_INTERNET).build()
            register({cm.registerNetworkCallback(req,wifiCallback)},{cm.unregisterNetworkCallback(wifiCallback)})
        }
        if(wantsMobile){
            if(!mobileAllowedBeforeRequest()||capPayload<=0||dailyPayload<=0||monthlyPayload<=0)
                throw IOException("Mobile test unavailable without consent and positive payload caps")
            // Mutable validation capabilities cannot be requested. Verify them
            // in onCapabilitiesChanged and again before the first request.
            val req=NetworkRequest.Builder().addTransportType(Caps.TRANSPORT_CELLULAR)
                .addCapability(Caps.NET_CAPABILITY_INTERNET).addCapability(Caps.NET_CAPABILITY_NOT_VPN).build()
            register({cm.requestNetwork(req,mobileCallback,5000)},{cm.unregisterNetworkCallback(mobileCallback)})
            if(!ready.await(6,TimeUnit.SECONDS)||closed||!eligible(mobile,Caps.TRANSPORT_CELLULAR))
                throw IOException("Validated non-roaming mobile route unavailable")
        }
        if(wantsMobile&&Build.VERSION.SDK_INT>=29){
            val listener=PowerManager.OnThermalStatusChangedListener{evaluate()}
            register({pm.addThermalStatusListener(listener)},{pm.removeThermalStatusListener(listener)})
        }
        val filter=IntentFilter().apply{
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED)
        }
        register({
            if(Build.VERSION.SDK_INT>=33)app.registerReceiver(policyReceiver,filter,Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("DEPRECATION") app.registerReceiver(policyReceiver,filter)
        },{app.unregisterReceiver(policyReceiver)})
        val budget=if(wantsMobile) MeasurementBudget(File(app.noBackupFilesDir,"networkcore-budget").absolutePath,
            dailyPayload,monthlyPayload,{prefs.contains("day")}) else null
        val m=MeasurementLease.start(mode,policy(),durationNs,capPayload,SystemClock::elapsedRealtimeNanos,budget)
        synchronized(lock){
            if(closed){m.close();throw IOException("Route changed during acquisition")}
            meter=m
        }
        evaluate()
        if(closed)throw IOException("Route policy changed")
    }
    override fun check(route:MeasurementRoute){
        if(closed)throw IOException("Route lease ended")
        if(route==MeasurementRoute.DEFAULT||route==MeasurementRoute.WIFI&&!wantsWifi||
            route==MeasurementRoute.MOBILE&&!wantsMobile)throw IOException("Route not selected")
        evaluate()
        if(closed)throw IOException("Route policy changed")
    }
    private fun network(route:MeasurementRoute):Network{
        check(route)
        return when(route){MeasurementRoute.WIFI->wifi;MeasurementRoute.MOBILE->mobile;else->null}
            ?:throw IOException("Selected route unavailable")
    }
    override fun open(route:MeasurementRoute,url:URL):HttpURLConnection{
        require(url.protocol.equals("https",true)&&url.userInfo==null&&url.host.isNotBlank())
        val c=network(route).openConnection(url) as? HttpsURLConnection?:throw IOException("HTTPS required")
        try{check(route);return c}catch(e:Exception){c.disconnect();throw e}
    }
    override fun socket(route:MeasurementRoute,host:String,port:Int):Pair<Socket,InetSocketAddress>{
        val network=network(route);val address=network.getAllByName(host).firstOrNull()
            ?:throw IOException("DNS unavailable")
        check(route);val socket=network.socketFactory.createSocket()
        try{check(route);return Pair(socket,InetSocketAddress(address,port))}
        catch(e:Exception){socket.close();throw e}
    }
    override fun track(close:()->Unit):Closeable{
        val key=Any();var reject=false
        synchronized(lock){if(closed||active.size>=32)reject=true else active[key]=close}
        if(reject){runCatching(close);throw IOException("Route closed or active request cap")}
        return Closeable{val f=synchronized(lock){active.remove(key)};f?.let{runCatching(it)}}
    }
    private fun revoke(reason:MeasurementStop){
        val release:List<()->Unit>;val calls:List<()->Unit>
        synchronized(lock){
            if(closed)return
            closed=true;calls=active.values.toList();active.clear()
            release=cleanup.toList().asReversed();cleanup.clear()
        }
        ready.countDown()
        // Mark metrics terminal first, so late callbacks cannot count stale
        // bytes; disconnect active transport promptly and release callbacks.
        runCatching{meter?.revoke(reason)}
        if(reason!=MeasurementStop.USER_CANCELLED) ArneDiagnostics.log.event(ArneTelemetry.Event.BLOCK,
            ArneTelemetry.Purpose.PROBE,when(reason){
                MeasurementStop.THERMAL_LIMITED->ArneTelemetry.Reason.THERMAL
                MeasurementStop.BATTERY_SAVER->ArneTelemetry.Reason.POWER_SAVE
                MeasurementStop.BUDGET_DENIED->ArneTelemetry.Reason.BUDGET
                MeasurementStop.TIME_EXPIRED->ArneTelemetry.Reason.DEADLINE
                MeasurementStop.ROUTE_CHANGED->ArneTelemetry.Reason.POLICY_CHANGED
                else->ArneTelemetry.Reason.NETWORK_POLICY
            })
        calls.forEach{runCatching(it)}
        release.forEach{runCatching(it)}
    }
    override fun close(){revoke(MeasurementStop.USER_CANCELLED);meter?.close();ArneDiagnostics.log.flush(force=true)}
    companion object{
        /** Blocking acquisition must be called off main thread after explicit action. */
        @SuppressLint("MissingPermission")
        fun acquire(context:Context,mode:MeasurementMode,userStarted:Boolean,mobileOptIn:Boolean,
                    durationNs:Long,capPayload:Long,dailyPayload:Long,monthlyPayload:Long,foreground:()->Boolean):AndroidMeasurementRoutes {
            if(Looper.myLooper()==Looper.getMainLooper())throw IOException("Acquire route off main thread")
            if(!MeasurementLease.available)throw IOException("ARNE measurement native API unavailable")
            require(durationNs in 1L..120_000_000_000L)
            if(mode==MeasurementMode.COMBINED||mode==MeasurementMode.MOBILE_ONLY){require(capPayload>0&&dailyPayload>0&&monthlyPayload>0)}
            val r=AndroidMeasurementRoutes(context,mode,userStarted,mobileOptIn,foreground)
            try{r.setup(durationNs,capPayload,dailyPayload,monthlyPayload);return r}
            catch(e:Exception){r.close();throw e}
        }
    }
}
