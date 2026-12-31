package dev.n2k02.networkcore
import android.content.Context
import java.time.LocalDate

internal data class BudgetState(val day: String,val month: String,val daily: Long,val monthly: Long) {
    fun reserve(date: String,bytes: Long,dayLimit: Long,monthLimit: Long): BudgetState? {
        if (bytes <= 0 || dayLimit < 0 || monthLimit < 0 || daily < 0 || monthly < 0 ||
            date.length != 10 || date < day || month != day.take(7)) return null
        val m=date.take(7)
        val d=if(date==day) daily else 0
        val u=if(m==month) monthly else 0
        if(d>dayLimit || u>monthLimit || bytes>dayLimit-d || bytes>monthLimit-u) return null
        return BudgetState(date,m,d+bytes,u+bytes)
    }
}
/** Single-process persistent conservative payload reservations. No refund after failure. */
class MobileBudget(context: Context) {
    private val prefs=context.applicationContext.getSharedPreferences("n2k02_network_budget_v1",Context.MODE_PRIVATE)
    companion object { private val lock=Any() }
    fun reserve(bytes:Long,dailyLimit:Long,monthlyLimit:Long):Boolean=synchronized(lock) {
        val date=LocalDate.now().toString()
        try {
            val day=prefs.getString("day",date) ?: return@synchronized false
            val month=prefs.getString("month",day.take(7)) ?: return@synchronized false
            val next=BudgetState(day,month,prefs.getLong("daily",0),prefs.getLong("monthly",0))
                .reserve(date,bytes,dailyLimit,monthlyLimit) ?: return@synchronized false
            prefs.edit().putString("day",next.day).putString("month",next.month)
                .putLong("daily",next.daily).putLong("monthly",next.monthly).commit()
        } catch (_:RuntimeException) { false }
    }
}
