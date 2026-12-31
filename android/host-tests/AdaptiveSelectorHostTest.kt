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
    println("adaptive JNI trace passed")
}
