package dev.n2k02.networkcore
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
class CacheTest{
    @get:Rule val tmp=TemporaryFolder()
    @Test fun cacheValidatesAndEvicts(){
        val c=VerifiedCache(tmp.newFolder(),3)
        val a=tmp.newFile().apply{writeText("abc")}
        val b=tmp.newFile().apply{writeText("xyz")}
        val ha=digest(a);val hb=digest(b)
        assertNotNull(c.store(ha,3,a))
        assertNotNull(c.hit(ha,3))
        assertNotNull(c.store(hb,3,b))
        assertNull(c.hit(ha,3))
        c.hit(hb,3)!!.writeText("bad")
        assertNull(c.hit(hb,3))
    }
}
