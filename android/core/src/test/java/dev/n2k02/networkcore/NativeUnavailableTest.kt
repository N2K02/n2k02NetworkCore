package dev.n2k02.networkcore

import org.junit.Assert.*
import org.junit.Test

/** Local JVM test: no Android .so can be loaded. The optional planner must not crash. */
class NativeUnavailableTest {
    @Test fun unsupportedRuntimeFallsBackWithoutCallingNativeSymbol() {
        assertFalse(StreamingPlanner.nativeAvailable)
        assertEquals(1,StreamingPlanner.workers(4,8,100,200,false))
        assertFalse(StreamingPlanner.validRange(206,"bytes 0-1/2",2,"identity",0,2,2,"\"v\"","\"v\""))
    }
}
