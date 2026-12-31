package dev.n2k02.networkcore
fun main(){check(!MeasurementLease.available);val p=MeasurementPolicy(true,true,true,true,true,false,false,false,false,false)
check(runCatching{MeasurementLease.start(MeasurementMode.COMBINED,p,100,10,{0L},null)}.isFailure)
println("Missing native library safely denied before explicit route acquisition.")}
