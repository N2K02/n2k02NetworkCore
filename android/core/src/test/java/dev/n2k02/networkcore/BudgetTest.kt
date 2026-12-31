package dev.n2k02.networkcore
import org.junit.Assert.*
import org.junit.Test
class BudgetTest{
    @Test fun limitsAndRollover(){
        val s=BudgetState("2026-12-31","2026-12",8,90)
        assertNull(s.reserve("2026-12-31",3,10,100))
        assertEquals(10L,s.reserve("2026-12-31",2,10,100)!!.daily)
        assertNull(s.reserve("2026-12-30",1,10,100))
        assertEquals(5L,s.reserve("2027-01-01",5,10,100)!!.monthly)
        assertNull(s.reserve("2026-12-31",Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE))
    }
    @Test fun dailyResetKeepsMonthly(){
        val s=BudgetState("2026-12-01","2026-12",10,90)
        assertNull(s.reserve("2026-12-02",11,20,100))
        assertEquals(100L,s.reserve("2026-12-02",10,20,100)!!.monthly)
    }
}
