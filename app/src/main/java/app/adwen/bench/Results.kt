package app.adwen.bench

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A results folder in the same layout as bench.py (device.json, quick.csv,
 * requests.csv, summary.csv, answers.jsonl, report.html), so runs from the app
 * and from Termux can be compared and shared with `bench.py report`.
 */
class ResultsDir(val dir: File) {
    fun file(name: String) = File(dir, name)

    fun appendCsv(name: String, fields: List<String>, row: Map<String, Any?>) {
        val f = file(name)
        val newFile = !f.exists()
        f.appendText(buildString {
            if (newFile) appendLine(fields.joinToString(",") { csvCell(it) })
            appendLine(fields.joinToString(",") { csvCell(row[it]) })
        })
    }

    fun appendJsonl(name: String, obj: JSONObject) = file(name).appendText(obj.toString() + "\n")

    fun readCsv(name: String): List<Map<String, String>> {
        val f = file(name)
        if (!f.exists()) return emptyList()
        val lines = parseCsv(f.readText())
        if (lines.isEmpty()) return emptyList()
        val head = lines[0]
        return lines.drop(1).map { r -> head.indices.associate { head[it] to (r.getOrNull(it) ?: "") } }
    }

    /** Zip of the shareable files (no file paths or personal data). */
    fun zip(): File {
        val out = File(dir, "${dir.name}.zip")
        ZipOutputStream(out.outputStream()).use { z ->
            for (n in listOf("device.json", "summary.csv", "requests.csv", "quick.csv", "answers.jsonl", "report.html")) {
                val f = file(n)
                if (!f.exists()) continue
                z.putNextEntry(ZipEntry("${dir.name}/$n"))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
        return out
    }

    companion object {
        fun root(context: Context) = File(context.getExternalFilesDir(null) ?: context.filesDir, "results").apply { mkdirs() }

        fun create(context: Context, tag: String): ResultsDir {
            val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            return ResultsDir(File(root(context), "$ts-$tag").apply { mkdirs() })
        }

        fun all(context: Context): List<ResultsDir> =
            (root(context).listFiles() ?: emptyArray()).filter { it.isDirectory }.sortedByDescending { it.name }.map { ResultsDir(it) }

        fun csvCell(v: Any?): String {
            val s = when (v) {
                null -> ""
                is Double -> if (v.isNaN()) "" else "%.2f".format(Locale.US, v)
                is Float -> "%.2f".format(Locale.US, v)
                else -> v.toString()
            }
            return if (s.any { it == ',' || it == '"' || it == '\n' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
        }

        fun parseCsv(text: String): List<List<String>> {
            val rows = ArrayList<List<String>>()
            var row = ArrayList<String>()
            val cell = StringBuilder()
            var q = false
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (q) {
                    if (c == '"' && i + 1 < text.length && text[i + 1] == '"') { cell.append('"'); i++ }
                    else if (c == '"') q = false
                    else cell.append(c)
                } else when (c) {
                    '"' -> q = true
                    ',' -> { row.add(cell.toString()); cell.clear() }
                    '\n' -> { row.add(cell.toString()); cell.clear(); rows.add(row); row = ArrayList() }
                    '\r' -> {}
                    else -> cell.append(c)
                }
                i++
            }
            if (cell.isNotEmpty() || row.isNotEmpty()) { row.add(cell.toString()); rows.add(row) }
            return rows
        }
    }
}

object Report {
    private fun esc(s: String?) = (s ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun table(rows: List<Map<String, String>>, cols: List<Pair<String, String>>): String {
        if (rows.isEmpty()) return ""
        val sb = StringBuilder("<table><thead><tr>")
        cols.forEach { sb.append("<th>").append(esc(it.second)).append("</th>") }
        sb.append("</tr></thead><tbody>")
        for (r in rows) {
            sb.append("<tr>")
            cols.forEach { (k, _) ->
                val v = r[k] ?: ""
                val num = v.toDoubleOrNull() != null
                sb.append(if (num) "<td class='n'>" else "<td>").append(esc(v)).append("</td>")
            }
            sb.append("</tr>")
        }
        return sb.append("</tbody></table>").toString()
    }

    val SUMMARY_COLS = listOf(
        "model" to "Model", "file_mb" to "File MB", "config" to "Settings", "status" to "Status",
        "load_s" to "Load s", "peak_rss_mb" to "Peak RAM MB", "prefill_tok_s_short" to "Read t/s (short)",
        "prefill_tok_s_long" to "Read t/s (long)", "decode_tok_s_median" to "Write t/s",
        "ttft_s_median_short" to "First word s (short)", "ttft_s_median_long" to "First word s (long)",
        "battery_start_pct" to "Battery start %", "battery_end_pct" to "Battery end %",
        "temp_start_c" to "Temp start °C", "temp_max_c" to "Temp max °C", "cpu_mhz_min_seen" to "Min CPU MHz",
        "minutes_tested" to "Minutes", "expert_prefetch" to "Expert prefetch",
        "expert_ram_hit" to "Experts already in RAM", "expert_prediction_hit" to "Experts predicted", "error" to "Error",
    )
    val QUICK_COLS = listOf(
        "model" to "Model", "threads" to "Threads", "cores" to "Cores", "n_batch" to "Batch",
        "test" to "Test", "tok_s" to "t/s", "tok_s_sd" to "± sd", "mem_avail_before_mb" to "Free RAM MB", "error" to "Error",
    )

    fun write(r: ResultsDir): File {
        val dev = try { JSONObject(r.file("device.json").readText()) } catch (_: Exception) { JSONObject() }
        val name = "${dev.optString("ro.product.manufacturer")} ${dev.optString("ro.product.model")}".trim().ifEmpty { "Unknown device" }
        val facts = listOf(
            "Device" to name, "Chip" to dev.optString("soc"), "Android" to dev.optString("ro.build.version.release"),
            "RAM total / free at start (MB)" to "${dev.opt("MemTotal_mb")} / ${dev.opt("MemAvailable_mb")}",
            "CPU" to dev.optString("cpu_clusters"), "Engine" to "Adwen app (llama.cpp)",
            "Run" to r.dir.name,
        )
        val sb = StringBuilder()
        sb.append("<h1>On-device model benchmark</h1><p class='sub'>${esc(name)} · ${esc(dev.optString("soc"))}</p>")
        sb.append("<h2>Device</h2><table class='facts'>")
        facts.forEach { sb.append("<tr><th>${esc(it.first)}</th><td>${esc(it.second)}</td></tr>") }
        sb.append("</table>")
        val summary = r.readCsv("summary.csv")
        if (summary.isNotEmpty()) {
            sb.append("<h2>Results per model</h2>").append(table(summary, SUMMARY_COLS))
            sb.append("<p class='note'>Read = how fast the model takes in the question. Write = how fast the answer " +
                "appears (about 5 t/s or more feels usable). First word = wait before the answer starts.</p>")
        }
        val quick = r.readCsv("quick.csv")
        if (quick.isNotEmpty()) sb.append("<h2>Auto-tune: speed by setting</h2>").append(table(quick, QUICK_COLS))
        val answers = r.file("answers.jsonl")
        if (answers.exists()) {
            val rows = answers.readLines().filter { it.isNotBlank() }.map { JSONObject(it) }
            sb.append("<h2>Answers (${rows.size})</h2>")
            rows.take(200).forEach {
                sb.append("<details><summary>${esc(it.optString("model"))} · ${esc(it.optString("id"))} · ${esc(it.optString("question").take(90))}</summary>")
                sb.append("<pre>${esc(it.optString("answer"))}</pre></details>")
            }
        }
        val css = "body{font:15px/1.5 system-ui,sans-serif;max-width:1100px;margin:2rem auto;padding:0 1rem;color:#1d1d1f}" +
            "h1{margin-bottom:0}.sub{color:#666;margin-top:.2rem}table{border-collapse:collapse;width:100%;margin:.5rem 0 1rem;font-size:13px}" +
            "th,td{border-bottom:1px solid #e3e3e3;padding:6px 8px;text-align:left}thead th{background:#f5f5f7}" +
            "td.n{text-align:right;font-variant-numeric:tabular-nums}.facts th{width:260px;font-weight:600}" +
            ".note{color:#555;font-size:13px}pre{white-space:pre-wrap;background:#f7f7f7;padding:.6rem;border-radius:6px}" +
            "@media(prefers-color-scheme:dark){body{background:#151515;color:#eee}thead th{background:#222}th,td{border-color:#333}pre{background:#222}}"
        val page = "<!DOCTYPE html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width'>" +
            "<title>Benchmark: ${esc(name)}</title><style>$css</style></head><body>$sb</body></html>"
        return r.file("report.html").apply { writeText(page) }
    }
}
