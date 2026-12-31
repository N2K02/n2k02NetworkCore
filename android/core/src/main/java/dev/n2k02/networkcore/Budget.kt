package dev.n2k02.networkcore
import android.content.Context
import java.io.File
import java.time.LocalDate
/** Rust persists reservations; Android supplies its local date and private directory. */
class MobileBudget(context:Context){
    private val app=context.applicationContext
    private val dir=File(app.noBackupFilesDir,"networkcore-budget")
    private val legacy=app.getSharedPreferences("n2k02_network_budget_v1",Context.MODE_PRIVATE)
    fun reserve(bytes:Long,dailyLimit:Long,monthlyLimit:Long):Boolean {
        // Do not reset an existing prototype quota during migration.
        if(legacy.contains("day")) return false
        return RustCore.reserve(dir.absolutePath,LocalDate.now().toString(),bytes,dailyLimit,monthlyLimit)
    }
}
