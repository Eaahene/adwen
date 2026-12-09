package app.adwen.device

import android.content.Context
import app.adwen.engine.LlamaNative
import app.adwen.models.CatalogModel
import app.adwen.models.ramNeededMb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.pow

/** What the phone can do, measured once before choosing models (like Magnitude's hardware assessment). */
data class DeviceProfile(
    val ramBwGbs: Double,        // RAM read bandwidth, all cores
    val seqReadMbs: Double,      // storage, large sequential reads
    val randReadMbs: Double,     // storage, random 1 MB reads (an expert is ~1-4 MB)
    val direct: Boolean,         // page cache bypassed during the test
    val decodeBwMbs: Double?,    // calibrated: MB of weights per second a real dense model decoded at
    val date: Long,
) {
    fun toJson() = JSONObject().put("ram_bw_gbs", ramBwGbs).put("seq_read_mbs", seqReadMbs)
        .put("rand_read_mbs", randReadMbs).put("direct", direct).put("decode_bw_mbs", decodeBwMbs).put("date", date)

    companion object {
        fun fromJson(o: JSONObject) = DeviceProfile(
            o.optDouble("ram_bw_gbs"), o.optDouble("seq_read_mbs"), o.optDouble("rand_read_mbs"),
            o.optBoolean("direct"), o.optDouble("decode_bw_mbs").takeIf { !it.isNaN() && it > 0 }, o.optLong("date"),
        )
    }
}

enum class RunMode { IN_RAM, TIGHT, STREAMING, TOO_BIG }

data class Prediction(val tokS: Double, val mode: RunMode, val ramNeededMb: Int, val hitRate: Double?) {
    fun label(): String = when {
        mode == RunMode.TOO_BIG -> "won't fit"
        tokS >= 1 -> "~%.0f tokens/s".format(tokS)
        else -> "~%.1f tokens/s".format(tokS)
    }
}

class Profiler(private val context: Context) {
    private val prefs = context.getSharedPreferences("profile", Context.MODE_PRIVATE)

    fun saved(): DeviceProfile? = prefs.getString("p", null)?.let {
        try { DeviceProfile.fromJson(JSONObject(it)) } catch (_: Exception) { null }
    }

    private fun save(p: DeviceProfile) = prefs.edit().putString("p", p.toJson().toString()).apply()

    /** ~10-30 s: RAM bandwidth + storage read test on the folder models are kept in. */
    suspend fun run(modelsDir: String, onStep: (String) -> Unit): DeviceProfile = withContext(Dispatchers.IO) {
        onStep("Measuring memory speed")
        val threads = Device.cores().size.coerceAtLeast(1)
        val bw = LlamaNative.memBandwidth(256, threads)
        onStep("Measuring storage speed (writes and reads a 256 MB test file)")
        val o = JSONObject(LlamaNative.storageBench(modelsDir, 256))
        if (o.has("error")) throw IllegalStateException(o.getString("error"))
        val p = DeviceProfile(bw, o.optDouble("seq_mbs"), o.optDouble("rand1m_mbs"), o.optBoolean("direct"),
            saved()?.decodeBwMbs, System.currentTimeMillis())
        save(p)
        p
    }

    /** After auto-tuning a dense model: tokens/s × model size = real weight-read speed. */
    fun calibrate(modelMb: Int, tgTps: Double) {
        val cur = saved() ?: return
        save(cur.copy(decodeBwMbs = modelMb * tgTps))
    }

    companion object {
        /**
         * Predicted writing speed before download.
         * Dense: every token reads all weights from RAM.
         * MoE: every token reads the shared weights + top-k experts per layer; experts
         * not in the RAM cache come from storage. Hit rate grows faster than the cached
         * fraction because a few experts are used far more than the rest.
         */
        fun predict(c: CatalogModel, p: DeviceProfile?, freeRamMb: Int, nCtx: Int = 1024): Prediction {
            val need = ramNeededMb(c, c.sizeMb, nCtx)
            val ramMbs = p?.decodeBwMbs ?: ((p?.ramBwGbs ?: 6.0) * 1000 * 0.45)
            val moe = c.moe
            if (moe == null) {
                // Weights alone bigger than free RAM: the OS would swap them in and out (0.1 tokens/s).
                if (c.sizeMb > freeRamMb) return Prediction(0.0, RunMode.TOO_BIG, need, null)
                // Fits, but with little room for the KV cache: Android will close background apps.
                if (need > freeRamMb) return Prediction(0.7 * ramMbs / c.sizeMb, RunMode.TIGHT, need, null)
                return Prediction(ramMbs / c.sizeMb, RunMode.IN_RAM, need, null)
            }
            if (need > freeRamMb) return Prediction(0.0, RunMode.TOO_BIG, need, null)
            val sharedMb = moe.denseMb.toDouble()
            val active = moe.activeExpertMb
            val budget = freeRamMb - (need - 2 * active - moe.denseMb) - sharedMb   // RAM left for the expert cache
            val cachedFraction = (budget / moe.totalExpertMb).coerceIn(0.0, 1.0)
            if (cachedFraction >= 0.98) {
                return Prediction(ramMbs / (sharedMb + active), RunMode.IN_RAM, need, 1.0)
            }
            val hit = cachedFraction.pow(0.6)
            val storage = (p?.randReadMbs ?: 150.0).coerceAtLeast(20.0)
            val secPerTok = (sharedMb + active) / ramMbs + (1 - hit) * active / storage
            return Prediction(1 / secPerTok, RunMode.STREAMING, need, hit)
        }
    }
}
