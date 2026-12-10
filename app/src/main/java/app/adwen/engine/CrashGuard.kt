package app.adwen.engine

import android.content.Context
import app.adwen.device.Device
import app.adwen.models.LocalModel
import org.json.JSONObject
import java.io.File

/**
 * Remembers what the engine was trying when the app died, so a setting that
 * crashes this phone (e.g. too many threads) is skipped next time instead of
 * crashing again. Native crash details come from engine.cpp's crash reporter.
 */
class CrashGuard(context: Context) {
    data class Crash(val details: String?, val model: String?, val threads: Int?, val batch: Int?, val step: String?)

    private val prefs = context.getSharedPreferences("crash_guard", Context.MODE_PRIVATE)
    private val crashFile = File(context.filesDir, "engine-crash.txt")

    init { LlamaNative.setCrashFile(crashFile.absolutePath) }

    private fun key(m: LocalModel) = "${Device.fingerprint()}|${m.file.name}"

    /** Mark the start of a risky step. Written synchronously so it survives a crash. */
    fun begin(m: LocalModel, step: String, threads: Int, batch: Int) {
        prefs.edit().putString("open", JSONObject().put("model", key(m)).put("name", m.name).put("step", step)
            .put("threads", threads).put("batch", batch).toString()).commit()
    }

    fun end() { prefs.edit().remove("open").commit() }

    /** Call once at app start. Returns what crashed last time, or null. */
    fun checkLastRun(): Crash? {
        val details = crashFile.takeIf { it.exists() }?.readText()?.trim()?.ifEmpty { null }
        crashFile.delete()
        val open = prefs.getString("open", null)?.let { try { JSONObject(it) } catch (_: Exception) { null } }
        if (open == null && details == null) return null
        prefs.edit().remove("open").commit()
        if (open != null) {
            val k = open.optString("model")
            val step = open.optString("step")
            val e = prefs.edit()
            if (step == "threads") {
                val t = open.optInt("threads")
                val cur = prefs.getInt("unsafe_threads|$k", Int.MAX_VALUE)
                e.putInt("unsafe_threads|$k", minOf(cur, t))
            } else if (step == "batch") {
                val b = open.optInt("batch")
                val cur = prefs.getInt("unsafe_batch|$k", Int.MAX_VALUE)
                e.putInt("unsafe_batch|$k", minOf(cur, b))
            }
            e.commit()
        }
        return Crash(details, open?.optString("name"), open?.optInt("threads"), open?.optInt("batch"), open?.optString("step"))
    }

    /** Thread counts at or above this crashed on this phone with this model. */
    fun unsafeThreads(m: LocalModel): Int = prefs.getInt("unsafe_threads|${key(m)}", Int.MAX_VALUE)
    fun unsafeBatch(m: LocalModel): Int = prefs.getInt("unsafe_batch|${key(m)}", Int.MAX_VALUE)

    fun forget(m: LocalModel) { prefs.edit().remove("unsafe_threads|${key(m)}").remove("unsafe_batch|${key(m)}").commit() }
}
