package dev.n2k02.networkcore
// Test-only stand-in for the production RustCore.available library loading property.
internal object RustCore { val available:Boolean=try{System.loadLibrary("n2k02_network_jni");true}catch(_:LinkageError){false}catch(_:SecurityException){false} }
