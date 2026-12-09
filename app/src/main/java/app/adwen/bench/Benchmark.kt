package app.adwen.bench

import android.content.Context
import app.adwen.device.Device
import app.adwen.engine.ChatMsg
import app.adwen.engine.Engine
import app.adwen.engine.GenOptions
import app.adwen.engine.RunConfig
import app.adwen.models.LocalModel
import app.adwen.models.ramNeededMb
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import kotlin.math.roundToInt

data class Question(val id: String, val subject: String, val kind: String, val question: String,
                    val context: String?, val reference: String?, val maxTokens: Int?)

data class QuestionResult(val q: Question, val answer: String, val prefillTps: Double, val decodeTps: Double,
                          val ttftS: Double, val genTokens: Int, val finish: String, val thinkingSeen: Boolean)

data class BenchSummary(val model: String, val status: String, val decodeMedian: Double?,
                        val prefillShort: Double?, val ttftShort: Double?, val peakRssMb: Int?,
                        val batteryUsedPct: Int?, val tempMaxC: Double?, val minutes: Double,
                        val resultsDir: ResultsDir, val error: String?,
                        val expertRamHit: Double? = null, val expertPredictionHit: Double? = null)

/**
 * The 16-question NaCCA benchmark from bench.py, run inside the app.
 * Measures read/write speed, first-word wait, RAM, battery and heat, and saves
 * answers for blind grading on a laptop (`bench.py scoresheet`).
 */
class Benchmark(private val context: Context) {
    fun questions(): List<Question> = context.assets.open("questions.jsonl").bufferedReader().readLines()
        .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") }.map {
            val o = JSONObject(it)
            Question(o.getString("id"), o.optString("subject"), o.optString("kind", "short"), o.getString("question"),
                o.optString("context").ifEmpty { null }, o.optString("reference").ifEmpty { null },
                o.optInt("max_tokens", 0).takeIf { n -> n > 0 })
        }

    fun systemPrompt(): String = context.assets.open("system_prompt.txt").bufferedReader().readText().trim()

    private fun messages(q: Question, system: String): List<ChatMsg> {
        val user = if (q.context != null)
            "Use this passage from the textbook to help you answer.\n\nPASSAGE:\n${q.context}\n\nQUESTION: ${q.question}"
        else q.question
        return listOf(ChatMsg("system", system), ChatMsg("user", user))
    }

    suspend fun run(
        model: LocalModel, cfg: RunConfig, maxTokens: Int = 256, limit: Int? = null, minTokS: Double = 0.3,
        prefetch: Boolean = true, tag: String = "bench",
        onProgress: (done: Int, total: Int, last: QuestionResult?) -> Unit,
    ): BenchSummary {
        val res = ResultsDir.create(context, tag)
        val qs = questions().let { if (limit != null) it.take(limit) else it }
        val system = systemPrompt()
        val dev = Device.info(context).put("mode", "device").put("n_prompts", qs.size)
            .put("config", cfg.describe()).put("llama_system_info", Engine.systemInfo())
        res.file("device.json").writeText(dev.toString(2))

        val reqFields = listOf("model", "threads", "phase", "prompt_id", "subject", "kind", "prompt_tokens",
            "prefill_ms", "prefill_tok_s", "gen_tokens", "decode_ms", "decode_tok_s", "ttft_s", "total_s",
            "finish", "thinking_seen", "rss_after_mb", "swap_mb", "major_faults", "temp_c", "cpu_mhz_max",
            "expert_prefetch", "expert_ram_hit", "expert_prediction_hit", "error")

        val free = Device.freeRamMb(context)
        val need = ramNeededMb(model.catalog, model.sizeMb, cfg.nCtx)
        val b0 = Device.battery(context)
        val t0 = System.currentTimeMillis()
        val temps = ArrayList<Double>()
        val freqs = ArrayList<Int>()
        val results = ArrayList<QuestionResult>()
        var expertRam = 0.0
        var expertPred = 0.0
        var expertN = 0
        var status = "ok"
        var error: String? = null

        val tLoad = System.currentTimeMillis()
        val loadErr = Engine.load(model.path, model.name, cfg)
        val loadS = (System.currentTimeMillis() - tLoad) / 1000.0
        if (loadErr != null) { status = "failed"; error = loadErr }
        else {
            Engine.setExpertPrefetch(prefetch)
            Engine.chat(listOf(ChatMsg("user", "Say hello.")), GenOptions(maxTokens = 8)) { true } // warm-up
            for ((i, q) in qs.withIndex()) {
                currentCoroutineContext().ensureActive()
                val f0 = Device.majorFaults()
                Engine.expertStats(reset = true)
                val text = StringBuilder()
                val tq = System.currentTimeMillis()
                val st = Engine.chat(messages(q, system), GenOptions(maxTokens = q.maxTokens ?: maxTokens, temperature = 0.3f, seed = 42)) {
                    text.append(it); true
                }
                val totalS = (System.currentTimeMillis() - tq) / 1000.0
                val thinking = text.contains("<think>")
                val ex = Engine.expertStats(reset = true)
                if (ex.optBoolean("moe")) {
                    expertRam += ex.optDouble("ram_hit"); expertPred += ex.optDouble("prediction_hit"); expertN++
                }
                val mem = Device.processMem()
                val temp = Device.maxThermalC() ?: Device.battery(context).tempC
                temp?.let { temps += it }
                Device.cpuCurMhz().maxOrNull()?.takeIf { it > 0 }?.let { freqs += it }
                val qr = QuestionResult(q, text.toString(), st.prefillTps, st.decodeTps, st.ttftMs / 1000.0,
                    st.genTokens, st.finish, thinking)
                results += qr
                res.appendCsv("requests.csv", reqFields, mapOf(
                    "model" to model.name, "threads" to cfg.threads, "phase" to "main1", "prompt_id" to q.id,
                    "subject" to q.subject, "kind" to q.kind, "prompt_tokens" to st.promptTokens,
                    "prefill_ms" to st.prefillMs, "prefill_tok_s" to st.prefillTps, "gen_tokens" to st.genTokens,
                    "decode_ms" to st.decodeMs, "decode_tok_s" to st.decodeTps, "ttft_s" to st.ttftMs / 1000.0,
                    "total_s" to totalS, "finish" to st.finish, "thinking_seen" to thinking,
                    "rss_after_mb" to mem["rss_mb"], "swap_mb" to mem["swap_mb"],
                    "major_faults" to Device.majorFaults()?.let { f -> f0?.let { f - it } },
                    "temp_c" to temp, "cpu_mhz_max" to freqs.lastOrNull(),
                    "expert_prefetch" to (if (ex.optBoolean("moe")) prefetch else null),
                    "expert_ram_hit" to (if (ex.optBoolean("moe")) ex.optDouble("ram_hit") else null),
                    "expert_prediction_hit" to (if (ex.optBoolean("moe")) ex.optDouble("prediction_hit") else null),
                    "error" to st.error,
                ))
                res.appendJsonl("answers.jsonl", JSONObject().put("model", model.name).put("id", q.id)
                    .put("subject", q.subject).put("kind", q.kind).put("question", q.question)
                    .put("reference", q.reference).put("answer", text.toString()).put("gen_tokens", st.genTokens)
                    .put("finish", st.finish))
                onProgress(i + 1, qs.size, qr)
                if (st.genTokens > 8 && st.decodeTps < minTokS) {
                    status = "too_slow"
                    error = "too slow (${"%.2f".format(st.decodeTps)} t/s); limit is $minTokS t/s"
                    break
                }
            }
        }

        val minutes = (System.currentTimeMillis() - t0) / 60000.0
        val b1 = Device.battery(context)
        fun med(v: List<Double>) = v.filter { it > 0 }.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }
        val short = results.filter { it.q.kind == "short" }
        val long = results.filter { it.q.kind == "long" }
        val peak = Device.processMem()["peak_rss_mb"]
        val sum = mapOf(
            "model" to model.name, "file_mb" to model.sizeMb, "threads" to cfg.threads, "config" to cfg.describe(),
            "status" to status, "load_s" to loadS, "mem_avail_before_mb" to free, "ram_needed_mb" to need,
            "ram_warning" to (free < need), "peak_rss_mb" to peak, "n_ok" to results.count { it.finish != "error" },
            "n_err" to results.count { it.finish == "error" },
            "prefill_tok_s_short" to med(short.map { it.prefillTps }), "prefill_tok_s_long" to med(long.map { it.prefillTps }),
            "decode_tok_s_median" to med(results.map { it.decodeTps }),
            "ttft_s_median_short" to med(short.map { it.ttftS }), "ttft_s_median_long" to med(long.map { it.ttftS }),
            "thinking_seen" to results.any { it.thinkingSeen },
            "battery_start_pct" to b0.percent, "battery_end_pct" to b1.percent,
            "battery_pct_per_hour" to if (minutes >= 10 && b0.percent != null && b1.percent != null)
                ((b0.percent - b1.percent) / minutes * 60) else null,
            "temp_start_c" to b0.tempC, "temp_max_c" to temps.maxOrNull(), "cpu_mhz_min_seen" to freqs.minOrNull(),
            "minutes_tested" to minutes,
            "expert_prefetch" to (if (expertN > 0) prefetch else null),
            "expert_ram_hit" to (if (expertN > 0) expertRam / expertN else null),
            "expert_prediction_hit" to (if (expertN > 0) expertPred / expertN else null),
            "error" to error,
        )
        res.appendCsv("summary.csv", sum.keys.toList(), sum)
        res.file("summary.json").writeText(JSONObject(sum).toString(2))
        Report.write(res)
        return BenchSummary(model.name, status, med(results.map { it.decodeTps }), med(short.map { it.prefillTps }),
            med(short.map { it.ttftS }), peak,
            if (b0.percent != null && b1.percent != null) b0.percent - b1.percent else null,
            temps.maxOrNull(), (minutes * 10).roundToInt() / 10.0, res, error,
            if (expertN > 0) expertRam / expertN else null, if (expertN > 0) expertPred / expertN else null)
    }
}
