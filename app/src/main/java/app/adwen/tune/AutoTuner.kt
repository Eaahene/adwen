package app.adwen.tune

import android.content.Context
import app.adwen.bench.Report
import app.adwen.bench.ResultsDir
import app.adwen.device.Device
import app.adwen.device.Profiler
import app.adwen.engine.CrashGuard
import app.adwen.engine.Engine
import app.adwen.engine.RunConfig
import app.adwen.models.LocalModel
import app.adwen.models.ramNeededMb
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

data class TuneResult(
    val config: RunConfig, val tgTps: Double, val ppTps: Double, val freeRamMb: Int,
    val peakRssMb: Int?, val date: Long, val resultsDir: String?,
) {
    fun toJson() = JSONObject().put("config", config.toJson()).put("tg_tps", tgTps).put("pp_tps", ppTps)
        .put("free_ram_mb", freeRamMb).put("peak_rss_mb", peakRssMb).put("date", date).put("results", resultsDir)

    companion object {
        fun fromJson(o: JSONObject) = TuneResult(
            RunConfig.fromJson(o.getJSONObject("config")), o.optDouble("tg_tps"), o.optDouble("pp_tps"),
            o.optInt("free_ram_mb"), o.optInt("peak_rss_mb").takeIf { it > 0 }, o.optLong("date"),
            o.optString("results").ifEmpty { null },
        )
    }
}

/** Saved tuning per (device, model file). */
class TuneStore(context: Context) {
    private val prefs = context.getSharedPreferences("tune", Context.MODE_PRIVATE)
    private fun key(m: LocalModel) = "${Device.fingerprint()}|${m.file.name}|${m.file.length()}"
    fun get(m: LocalModel): TuneResult? = prefs.getString(key(m), null)?.let {
        try { TuneResult.fromJson(JSONObject(it)) } catch (_: Exception) { null }
    }
    fun put(m: LocalModel, r: TuneResult) = prefs.edit().putString(key(m), r.toJson().toString()).apply()
    fun clear(m: LocalModel) = prefs.edit().remove(key(m)).apply()
}

/**
 * First-run auto-tuning, like Magnitude does on desktop, using the ideas from
 * bench.py `quick`: try thread counts on all cores and on the fast cores only,
 * then batch sizes, then thread polling, and keep the fastest setup that fits
 * in free RAM. Takes 1-4 minutes on a phone.
 */
class AutoTuner(private val context: Context, private val guard: CrashGuard) {
    data class Step(val label: String, val tgTps: Double, val ppTps: Double)

    /** Defaults before tuning: a safe guess from the device, no measurement. */
    fun defaultConfig(model: LocalModel): RunConfig {
        val free = Device.freeRamMb(context)
        val big = Device.bigCores()
        val n = Device.cores().size
        val threads = when {
            n <= 2 -> n
            big.size in 4..n -> big.size
            else -> minOf(4, n)
        }.coerceAtMost(maxOf(1, guard.unsafeThreads(model) - 1))
        // MoE models stream experts from storage: keep weights memory-mapped
        // (repacking would copy every expert into RAM).
        return RunConfig(nCtx = pickContext(model, free), nBatch = 256, threads = threads,
            mmap = true, repack = !model.isMoe)
    }

    fun pickContext(model: LocalModel, freeMb: Int, nCtxTrain: Int = 32768): Int {
        val options = listOf(2048, 1024, 512)
        return options.firstOrNull { it <= nCtxTrain && ramNeededMb(model.catalog, model.sizeMb, it) <= freeMb } ?: 512
    }

    suspend fun tune(model: LocalModel, quick: Boolean, onStep: (String, Float) -> Unit): TuneResult {
        val res = ResultsDir.create(context, "tune")
        res.file("device.json").writeText(Device.info(context).put("mode", "tune").toString(2))
        val fields = listOf("model", "file_mb", "threads", "cores", "n_batch", "poll", "test", "tok_s", "tok_s_sd", "mem_avail_before_mb", "error")

        onStep("Freeing memory", 0f)
        Engine.unload()
        System.gc()
        val free = Device.freeRamMb(context)
        val nCores = Device.cores().size
        val big = Device.bigCores()
        val fast = Device.fastCores()

        // 1. context that fits
        var cfg = defaultConfig(model).copy(nCtx = pickContext(model, free))
        onStep("Loading model (context ${cfg.nCtx})", 0.05f)
        guard.begin(model, "load", cfg.threads, cfg.nBatch)
        Engine.load(model.path, model.name, cfg)?.let { err ->
            // retry smaller before giving up
            cfg = cfg.copy(nCtx = 512, nBatch = 128)
            Engine.load(model.path, model.name, cfg)?.let { throw IllegalStateException(err) }
        }
        guard.end()
        val info = Engine.loaded.value?.info
        val ctxTrain = info?.optInt("n_ctx_train", 32768) ?: 32768
        if (cfg.nCtx > ctxTrain) {
            cfg = cfg.copy(nCtx = maxOf(512, ctxTrain))
            Engine.load(model.path, model.name, cfg)
        }

        val pp = if (quick) 64 else 128
        val tg = if (quick) 16 else 32
        val reps = if (quick) 1 else 2

        suspend fun measure(label: String, threads: Int, cpus: List<Int>, batch: Int, poll: Int): Step {
            currentCoroutineContext().ensureActive()
            val b = Engine.bench(pp, tg, reps)
            guard.end()
            val row = mapOf("model" to model.name, "file_mb" to model.sizeMb, "threads" to threads,
                "cores" to (if (cpus.isEmpty()) "all" else cpus.joinToString(" ")), "n_batch" to batch, "poll" to poll,
                "mem_avail_before_mb" to free)
            res.appendCsv("quick.csv", fields, row + mapOf("test" to "read", "tok_s" to b.ppTps, "tok_s_sd" to b.ppSd))
            res.appendCsv("quick.csv", fields, row + mapOf("test" to "write", "tok_s" to b.tgTps, "tok_s_sd" to b.tgSd))
            return Step(label, b.tgTps, b.ppTps)
        }

        // 2. thread / core sweep
        data class Cand(val threads: Int, val cpus: List<Int>)
        val cands = LinkedHashSet<Cand>()
        listOf(2, 4, 6, 8, nCores).filter { it in 1..nCores }.forEach { cands += Cand(it, emptyList()) }
        if (big.isNotEmpty() && big.size < nCores) cands += Cand(big.size, big)
        if (fast.isNotEmpty() && fast.size < nCores && fast != big) cands += Cand(fast.size, fast)
        if (quick && nCores >= 8) cands.removeIf { it.cpus.isEmpty() && it.threads == 2 }
        // Skip thread counts that crashed this phone before (see CrashGuard).
        val unsafe = guard.unsafeThreads(model)
        cands.removeIf { it.threads >= unsafe }
        if (cands.isEmpty()) cands += Cand(maxOf(1, minOf(unsafe - 1, 2)), emptyList())
        if (unsafe != Int.MAX_VALUE) onStep("Skipping $unsafe+ threads (crashed last time)", 0.1f)

        var best: Pair<Cand, Step>? = null
        cands.toList().forEachIndexed { i, c ->
            val where = if (c.cpus.isEmpty()) "any core" else "fast cores ${c.cpus.joinToString(",")}"
            onStep("Trying ${c.threads} threads on $where", 0.1f + 0.5f * i / cands.size)
            guard.begin(model, "threads", c.threads, cfg.nBatch)
            Engine.setThreads(c.threads, c.cpus, cfg.poll)
            val s = measure("${c.threads} threads, $where", c.threads, c.cpus, cfg.nBatch, cfg.poll)
            if (best == null || s.tgTps > best!!.second.tgTps * 1.03 ||
                (s.tgTps >= best!!.second.tgTps * 0.97 && s.ppTps > best!!.second.ppTps)) best = c to s
        }
        val bc = best!!.first
        cfg = cfg.copy(threads = bc.threads, cpus = bc.cpus)
        var bestStep = best!!.second

        // 3. batch size (prompt reading speed vs memory)
        if (!quick) {
            val batches = listOf(128, 256, 512).filter { it != cfg.nBatch && it <= cfg.nCtx && it < guard.unsafeBatch(model) }
            batches.forEachIndexed { i, nb ->
                onStep("Trying batch size $nb", 0.6f + 0.2f * i / batches.size)
                val trial = cfg.copy(nBatch = nb)
                guard.begin(model, "batch", trial.threads, nb)
                if (Engine.load(model.path, model.name, trial) != null) { guard.end(); return@forEachIndexed }
                if (Device.freeRamMb(context) < 120) { guard.end(); return@forEachIndexed }
                val s = measure("batch $nb", trial.threads, trial.cpus, nb, trial.poll)
                // prefer the smaller batch unless the bigger one reads >8% faster
                if (s.ppTps > bestStep.ppTps * (if (nb > cfg.nBatch) 1.08 else 0.97)) {
                    cfg = trial; bestStep = s
                }
            }
            Engine.load(model.path, model.name, cfg)
        }

        // 4. polling: busy-waiting threads are a bit faster but use more battery
        onStep("Checking battery-saving mode", 0.85f)
        guard.begin(model, "poll", cfg.threads, cfg.nBatch)
        Engine.setThreads(cfg.threads, cfg.cpus, 0)
        val s0 = measure("no polling", cfg.threads, cfg.cpus, cfg.nBatch, 0)
        if (s0.tgTps >= bestStep.tgTps * 0.95) {
            cfg = cfg.copy(poll = 0); bestStep = s0
        } else {
            Engine.setThreads(cfg.threads, cfg.cpus, cfg.poll)
        }

        val result = TuneResult(cfg, bestStep.tgTps, bestStep.ppTps, free,
            Device.processMem()["peak_rss_mb"], System.currentTimeMillis(), res.dir.absolutePath)
        TuneStore(context).put(model, result)
        if (!model.isMoe && bestStep.tgTps > 0) Profiler(context).calibrate(model.sizeMb, bestStep.tgTps)
        Report.write(res)
        onStep("Done: ${"%.1f".format(bestStep.tgTps)} tokens/s with ${cfg.describe()}", 1f)
        return result
    }
}
