package dev.n2k02.networkcore
// Test-only stand-in for the production RustCore.available library loading property.
internal object RustCore { val available:Boolean=try{System.loadLibrary("n2k02_network_jni");true}catch(_:LinkageError){false}catch(_:SecurityException){false}
    @JvmStatic external fun updateShareNative(scheduled:Long,reserved:Long,pending:Long,bytes:Long,
        remaining:Long,share:Int,warm:Boolean,inFlight:Boolean):Int
    @JvmStatic external fun adaptiveObserveNative(state: LongArray, route: Int, bytes: Long,
        elapsedMs: Long, headerMs: Long, nowMs: Long, outcome: Int): Boolean
    @JvmStatic external fun adaptiveSelectNative(state: LongArray, mode: Int, flags: Long,
        remaining: Long, requested: Long, targetKbps: Long, nowMs: Long): Long
}
