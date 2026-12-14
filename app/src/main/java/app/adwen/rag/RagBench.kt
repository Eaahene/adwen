package app.adwen.rag

import android.content.Context
import app.adwen.bench.ResultsDir
import app.adwen.device.Device
import app.adwen.engine.Engine
import app.adwen.engine.GenOptions
import app.adwen.engine.stripThinking
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

data class RagQuestion(val id: String, val q: String, val page: Int, val keywords: List<String>, val outOfBook: Boolean)

data class RagRow(
    val q: RagQuestion, val retrievalMs: Long, val passages: Int, val passageTokens: Int, val hit: Boolean?,
    val ttftS: Double, val decodeTps: Double, val prefillTps: Double, val genTokens: Int,
    val grounded: Double?, val keywords: Double?, val cites: Boolean, val refused: Boolean, val answer: String,
)

data class RagSummary(
    val model: String, val embedder: String, val nCtx: Int, val questions: Int,
    val hitRate: Double?, val keywordRecall: Double?, val grounded: Double?, val citeRate: Double,
    val refusalOk: Double?, val falseRefusals: Int, val retrievalMs: Double, val ttftS: Double, val decodeTps: Double,
    val minutes: Double, val dir: String,
) {
    fun toJson(): JSONObject = JSONObject().put("model", model).put("embedder", embedder).put("n_ctx", nCtx)
        .put("questions", questions).put("hit_rate", hitRate).put("keyword_recall", keywordRecall)
        .put("grounded", grounded).put("cite_rate", citeRate).put("refusal_ok", refusalOk)
        .put("false_refusals", falseRefusals).put("retrieval_ms", retrievalMs).put("ttft_s", ttftS)
        .put("decode_tps", decodeTps).put("minutes", minutes).put("dir", dir)

    companion object {
        fun fromJson(o: JSONObject) = RagSummary(o.optString("model"), o.optString("embedder"), o.optInt("n_ctx"),
            o.optInt("questions"), o.optNullDouble("hit_rate"), o.optNullDouble("keyword_recall"), o.optNullDouble("grounded"),
            o.optDouble("cite_rate", 0.0), o.optNullDouble("refusal_ok"), o.optInt("false_refusals"),
            o.optDouble("retrieval_ms", 0.0), o.optDouble("ttft_s", 0.0), o.optDouble("decode_tps", 0.0),
            o.optDouble("minutes", 0.0), o.optString("dir"))

        private fun JSONObject.optNullDouble(k: String): Double? = if (isNull(k) || !has(k)) null else optDouble(k)

        /** All saved RAG test runs, newest first. */
        fun all(context: Context): List<RagSummary> = ResultsDir.all(context).mapNotNull { r ->
            r.file("rag_summary.json").takeIf { it.exists() }?.let {
                try { fromJson(JSONObject(it.readText())) } catch (_: Exception) { null }
            }
        }
    }
}

/**
 * Teacher-mode test: a built-in 8-page Integrated Science text, 12 questions it
 * answers and 3 it doesn't. Measures retrieval, speed, and how well answers stick
 * to the book, so chat models and search models can be compared on one phone.
 */
class RagBench(private val context: Context, private val rag: Rag) {
    fun questions(): List<RagQuestion> = context.assets.open("rag/sample_questions.jsonl").bufferedReader().readLines()
        .filter { it.isNotBlank() }.map { JSONObject(it) }.map { o ->
            val kw = o.optJSONArray("keywords")
            RagQuestion(o.getString("id"), o.getString("q"), o.optInt("page"),
                (0 until (kw?.length() ?: 0)).map { kw!!.getString(it) }, o.optBoolean("out_of_book"))
        }

    suspend fun run(spec: EmbedderSpec, answerTokens: Int = 320, onProgress: (String, Float, RagRow?) -> Unit): RagSummary {
        val model = Engine.loaded.value ?: throw IllegalStateException("Load a chat model first")
        val t0 = System.currentTimeMillis()
        val res = ResultsDir.create(context, "rag")
        res.file("device.json").writeText(Device.info(context).put("mode", "rag").toString(2))
        onProgress("Preparing the test book with ${spec.name}", 0f, null)
        val text = context.assets.open("rag/sample_book.txt").bufferedReader().readText()
        val book = rag.index(TextExtract.fromPlainText("Integrated Science sample", text), "builtin", spec, save = false) { p ->
            onProgress(p.label, 0.1f * p.fraction, null)
        }
        val qs = questions()
        val rows = ArrayList<RagRow>()
        val fields = listOf("id", "question", "out_of_book", "expected_page", "retrieved_pages", "hit", "retrieval_ms",
            "passages", "passage_tokens", "prompt_tokens", "ttft_s", "prefill_tps", "decode_tps", "gen_tokens",
            "grounded", "keyword_recall", "cites_page", "refused", "answer")
        val nCtx = model.config.nCtx
        val sysTokens = Engine.countTokens(Teacher.system(book.title)) + 40
        for ((i, q) in qs.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress("Question ${i + 1} of ${qs.size}", 0.1f + 0.9f * i / qs.size, rows.lastOrNull())
            val (all, ms) = rag.retrieve(book, q.q, 6)
            val (hits, _) = Teacher.fit(all, nCtx, answerTokens, sysTokens + Engine.countTokens(q.q))
            val pTok = hits.sumOf { Engine.countTokens(it.chunk.text) }
            val chat = Teacher.buildChat(book.title, hits, q.q, emptyList())
            Engine.clearCache()
            val sb = StringBuilder()
            val st = Engine.chat(chat, GenOptions(maxTokens = answerTokens, temperature = 0.2f, seed = 42)) { sb.append(it); true }
            val answer = stripThinking(sb.toString()).trim()
            val hit = if (q.outOfBook) null else hits.any { it.chunk.page == q.page }
            val row = RagRow(q, ms, hits.size, pTok, hit, st.ttftMs / 1000, st.decodeTps, st.prefillTps, st.genTokens,
                if (q.outOfBook) null else Grounding.supported(answer, hits),
                if (q.outOfBook) null else Grounding.keywordRecall(answer, q.keywords),
                Grounding.citesPage(answer), Grounding.refused(answer), answer)
            rows += row
            res.appendCsv("rag.csv", fields, mapOf("id" to q.id, "question" to q.q, "out_of_book" to q.outOfBook,
                "expected_page" to q.page, "retrieved_pages" to hits.joinToString(" ") { it.chunk.page.toString() },
                "hit" to hit, "retrieval_ms" to ms, "passages" to hits.size, "passage_tokens" to pTok,
                "prompt_tokens" to st.promptTokens, "ttft_s" to "%.2f".format(row.ttftS),
                "prefill_tps" to "%.1f".format(row.prefillTps), "decode_tps" to "%.2f".format(row.decodeTps),
                "gen_tokens" to st.genTokens, "grounded" to row.grounded?.let { "%.2f".format(it) },
                "keyword_recall" to row.keywords?.let { "%.2f".format(it) }, "cites_page" to row.cites,
                "refused" to row.refused, "answer" to answer))
        }
        val inBook = rows.filter { !it.q.outOfBook }
        val out = rows.filter { it.q.outOfBook }
        fun avg(xs: List<Double>) = if (xs.isEmpty()) null else xs.average()
        val summary = RagSummary(
            model.name, spec.name, nCtx, rows.size,
            avg(inBook.mapNotNull { it.hit?.let { h -> if (h) 1.0 else 0.0 } }),
            avg(inBook.mapNotNull { it.keywords }), avg(inBook.mapNotNull { it.grounded }),
            inBook.count { it.cites }.toDouble() / inBook.size.coerceAtLeast(1),
            avg(out.map { if (it.refused) 1.0 else 0.0 }), inBook.count { it.refused },
            rows.map { it.retrievalMs.toDouble() }.average(), rows.map { it.ttftS }.average(),
            rows.map { it.decodeTps }.filter { it > 0 }.ifEmpty { listOf(0.0) }.average(),
            (System.currentTimeMillis() - t0) / 60000.0, res.dir.absolutePath)
        res.file("rag_summary.json").writeText(summary.toJson().toString(2))
        onProgress("Done", 1f, rows.lastOrNull())
        return summary
    }
}
