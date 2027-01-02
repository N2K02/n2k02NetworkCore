package dev.n2k02.networkcore

fun main(args: Array<String>) {
    val s = AdaptiveNetworkSelector()
    val p = AdaptivePolicy(mode=AdaptiveMode.AUTO, defaultValidated=true, defaultMetered=false,
        wifiValidated=true,wifiMetered=false,mobileValidated=true,mobileRoaming=false,foreground=true,
        explicitRoutes=true,mobileConsent=true,dualConsent=true,parallelSupported=true,allowMetered=true,
        vpnOrProxy=false,dataSaver=false,powerSaver=false,thermalLimited=false,remainingMobileBytes=10_000_000,
        requestedBytes=2_000_001,targetKbps=20_000)
    val initial=s.choose(p,0)
    check(initial.route==AdaptiveRoute.WIFI && !initial.warmSecondary)
    if(args.contains("fallback")) {
        check(initial.backend==AdaptiveBackend.CONSERVATIVE)
        check(!s.observe(AdaptiveRoute.WIFI,1_500_000,1000,100,1000,AdaptiveOutcome.COMPLETE))
        check(s.choose(p.copy(mode=AdaptiveMode.MOBILE_ONLY),1).route==AdaptiveRoute.UNAVAILABLE)
        check(UpdateShareAdmission.choose(200,0,0,100,100,500,false,false)==0)
        println("adaptive fallback passed")
        return
    }
    check(initial.backend==AdaptiveBackend.RUST)
    fun sample(r:AdaptiveRoute,now:Long) = check(s.observe(r,1_500_000,1000,100,now,AdaptiveOutcome.COMPLETE))
    sample(AdaptiveRoute.WIFI,1000); check(s.choose(p,1000).warmSecondary)
    sample(AdaptiveRoute.WIFI,2000); sample(AdaptiveRoute.MOBILE,3000);sample(AdaptiveRoute.MOBILE,4000)
    check(s.choose(p,4000).route==AdaptiveRoute.WIFI)
    repeat(100) {check(s.choose(p,4001L+it).route==AdaptiveRoute.WIFI)}
    sample(AdaptiveRoute.WIFI,11_001)
    check(s.choose(p,11_001).let{it.route==AdaptiveRoute.DUAL && it.mobileSharePermille==500})
    check(s.choose(p.copy(dataSaver=true),11_002).route==AdaptiveRoute.DEFAULT)
    check(s.choose(p.copy(remainingMobileBytes=0),11_003).mobileSharePermille==0)
    s.reset()
    check(s.choose(p,11_004).route==AdaptiveRoute.WIFI)
    val rng=java.util.Random(712)
    repeat(2000) {
        val scheduled=rng.nextInt(1000000).toLong()
        val reserved=rng.nextInt(100000).toLong()
        val pending=rng.nextInt(100000).toLong()
        val bytes=1L+rng.nextInt(100000)
        val remaining=rng.nextInt(1000000).toLong()
        val share=rng.nextInt(501)
        val warm=rng.nextBoolean()
        val inFlight=rng.nextBoolean()
        val isWarm=warm&&!inFlight
        val cap=if(isWarm)500 else share
        val expected=if(cap==0||bytes>remaining||(reserved+pending+bytes)*1000>scheduled*cap)0
            else if(isWarm)2 else 1
        check(UpdateShareAdmission.choose(scheduled,reserved,pending,bytes,remaining,share,warm,inFlight)==expected)
    }
    val max=Long.MAX_VALUE
    check(UpdateShareAdmission.choose(max,max,max,1,max,500,false,false)==0)
    check(UpdateShareAdmission.choose(max,0,0,max/2,max,500,false,false)==1)
    check(UpdateShareAdmission.choose(max,0,0,max/2+1,max,500,false,false)==0)
    check(RustCore.updateShareNative(100,0,0,1,100,501,false,false)==0)
    check(RustCore.updateShareNative(-1,0,0,1,100,500,false,false)==0)
    println("adaptive JNI trace and verified-update share admission passed")
}
