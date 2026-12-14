package app.adwen.rag

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln
import kotlin.math.sqrt

/** One piece of a book: about a paragraph or two. */
data class Chunk(val index: Int, val page: Int, val heading: String, val text: String)

/** How a book was made searchable. */
enum class SearchKind { KEYWORDS, EMBEDDING }

data class Book(
    val id: String, val title: String, val source: String, val pages: Int,
    val chunks: List<Chunk>, val embedderId: String?, val dim: Int, val created: Long,
    val indexMs: Long,
) {
    val kind get() = if (embedderId != null && dim > 0) SearchKind.EMBEDDING else SearchKind.KEYWORDS
    val words get() = chunks.sumOf { it.text.split(' ').size }
}

data class Hit(val chunk: Chunk, val score: Double, val bm25Rank: Int?, val vecRank: Int?)

/** Pages of text from a document. Page numbers start at 1. */
data class DocText(val title: String, val pages: List<Pair<Int, String>>)

object TextExtract {
    fun displayName(ctx: Context, uri: Uri): String {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return it }
        }
        return uri.lastPathSegment ?: "Book"
    }

    fun read(ctx: Context, uri: Uri, onPage: (Int, Int) -> Unit): DocText {
        val name = displayName(ctx, uri)
        val title = name.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim()
        val isPdf = name.endsWith(".pdf", true) || ctx.contentResolver.getType(uri) == "application/pdf"
        return if (isPdf) readPdf(ctx, uri, title, onPage) else {
            val text = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
            fromPlainText(title, text)
        }
    }

    /** Plain text. Lines like "=== Page 12 ===" or "[page 12]" set the page number. */
    fun fromPlainText(title: String, text: String): DocText {
        val marker = Regex("^\\s*(?:=+\\s*)?\\[?\\s*page\\s+(\\d+)\\s*]?(?:\\s*=+)?\\s*$", RegexOption.IGNORE_CASE)
        val pages = ArrayList<Pair<Int, String>>()
        var page = 1
        val sb = StringBuilder()
        var sawMarker = false
        for (line in text.lines()) {
            val m = marker.matchEntire(line)
            if (m != null) {
                if (sb.isNotBlank()) pages += page to sb.toString()
                sb.clear(); page = m.groupValues[1].toInt(); sawMarker = true
            } else sb.append(line).append('\n')
        }
        if (sb.isNotBlank()) pages += page to sb.toString()
        if (!sawMarker && pages.size == 1) {
            // No page markers: call every ~400 words a "page" so references still help.
            val words = pages[0].second.split(Regex("(?<=\\n\\n)"))
            val out = ArrayList<Pair<Int, String>>()
            val cur = StringBuilder(); var n = 0; var p = 1
            for (w in words) {
                cur.append(w); n += w.split(' ').size
                if (n > 400) { out += p++ to cur.toString(); cur.clear(); n = 0 }
            }
            if (cur.isNotBlank()) out += p to cur.toString()
            return DocText(title, out)
        }
        return DocText(title, pages)
    }

    private fun readPdf(ctx: Context, uri: Uri, title: String, onPage: (Int, Int) -> Unit): DocText {
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(ctx.applicationContext)
        val pages = ArrayList<Pair<Int, String>>()
        ctx.contentResolver.openInputStream(uri)!!.use { input ->
            com.tom_roush.pdfbox.pdmodel.PDDocument.load(input,
                com.tom_roush.pdfbox.io.MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                val n = doc.numberOfPages
                val strip = com.tom_roush.pdfbox.text.PDFTextStripper()
                strip.sortByPosition = true
                for (p in 1..n) {
                    strip.startPage = p; strip.endPage = p
                    val t = try { strip.getText(doc) } catch (_: Exception) { "" }
                    if (t.isNotBlank()) pages += p to t
                    onPage(p, n)
                }
                doc.documentInformation?.title?.takeIf { it.isNotBlank() }?.let { return DocText(it.trim(), pages) }
            }
        }
        return DocText(title, pages)
    }
}

object Chunker {
    /** Split pages into chunks of about [target] words, keeping sentences whole, with a little overlap. */
    fun split(doc: DocText, target: Int = 170, overlap: Int = 30): List<Chunk> {
        val out = ArrayList<Chunk>()
        var heading = ""
        val buf = ArrayList<String>()   // sentences
        var bufWords = 0
        var bufPage = 1
        fun flush(keepOverlap: Boolean) {
            if (buf.isEmpty()) return
            val text = buf.joinToString(" ").replace(Regex("\\s+"), " ").trim()
            if (text.split(' ').size >= 12) out += Chunk(out.size, bufPage, heading, text)
            if (keepOverlap) {
                val keep = ArrayList<String>(); var w = 0
                for (s in buf.asReversed()) { if (w >= overlap) break; keep.add(0, s); w += s.split(' ').size }
                buf.clear(); buf.addAll(keep); bufWords = w
            } else { buf.clear(); bufWords = 0 }
        }
        for ((page, raw) in doc.pages) {
            val text = cleanPdfText(raw)
            for (para in text.split(Regex("\\n\\s*\\n"))) {
                val p = para.replace('\n', ' ').trim()
                if (p.isEmpty()) continue
                if (looksLikeHeading(p)) {
                    flush(false)
                    heading = p.take(80)
                    bufPage = page
                    continue
                }
                if (buf.isEmpty()) bufPage = page
                for (s in sentences(p)) {
                    buf += s; bufWords += s.split(' ').size
                    if (bufWords >= target) { flush(true); bufPage = page }
                }
            }
        }
        flush(false)
        return out
    }

    private fun looksLikeHeading(p: String): Boolean {
        if (p.length > 80 || p.length < 3) return false
        if (p.endsWith('.') || p.endsWith(',') || p.endsWith(';')) return false
        val words = p.split(' ')
        if (words.size > 10) return false
        val caps = words.count { it.firstOrNull()?.isUpperCase() == true || it.firstOrNull()?.isDigit() == true }
        return caps >= (words.size + 1) / 2
    }

    private fun sentences(p: String): List<String> =
        p.split(Regex("(?<=[.!?])\\s+(?=[A-Z0-9\"'(])")).map { it.trim() }.filter { it.isNotEmpty() }

    /** Join lines broken by the PDF layout, fix hyphenation, drop page-number-only lines. */
    fun cleanPdfText(t: String): String = t
        .replace("\r", "")
        .replace(Regex("-\\n(?=[a-z])"), "")
        .lines().filterNot { it.trim().matches(Regex("\\d{1,4}")) }.joinToString("\n")
        .replace(Regex("(?<![.!?:\\n])\\n(?!\\n)(?=[a-z(])"), " ")
}

/** Simple English word handling for keyword (BM25) search and for checking answers. */
object Words {
    val STOP = setOf("a", "an", "the", "and", "or", "but", "if", "of", "to", "in", "on", "at", "by", "for", "with",
        "is", "are", "was", "were", "be", "been", "being", "it", "its", "this", "that", "these", "those", "as", "from",
        "what", "which", "who", "whom", "how", "why", "when", "where", "do", "does", "did", "can", "could", "will",
        "would", "should", "shall", "may", "might", "must", "has", "have", "had", "not", "no", "so", "than", "then",
        "there", "their", "they", "them", "we", "you", "your", "i", "me", "my", "he", "she", "his", "her", "our", "us",
        "about", "into", "also", "such", "some", "any", "all", "each", "other", "more", "most", "very", "just", "explain",
        "tell", "describe", "give", "state", "define", "mean", "means", "meaning", "please", "example", "examples")

    fun stem(w: String): String = when {
        w.length > 5 && w.endsWith("ies") -> w.dropLast(3) + "y"
        w.length > 5 && w.endsWith("ing") -> w.dropLast(3)
        w.length > 4 && w.endsWith("ed") -> w.dropLast(2)
        w.length > 4 && w.endsWith("es") -> w.dropLast(2)
        w.length > 3 && w.endsWith("s") && !w.endsWith("ss") -> w.dropLast(1)
        else -> w
    }

    fun terms(text: String): List<String> = Regex("[A-Za-z0-9]+").findAll(text.lowercase())
        .map { it.value }.filter { it.length > 1 && it !in STOP }.map(::stem).toList()
}

class Bm25(chunks: List<Chunk>) {
    private val docs = chunks.map { Words.terms(it.heading + " " + it.text) }
    private val avgLen = docs.map { it.size }.average().takeIf { it > 0 } ?: 1.0
    private val df = HashMap<String, Int>().apply { docs.forEach { d -> d.toSet().forEach { merge(it, 1, Int::plus) } } }
    private val tf = docs.map { d -> HashMap<String, Int>().apply { d.forEach { merge(it, 1, Int::plus) } } }

    fun scores(query: String): DoubleArray {
        val q = Words.terms(query).toSet()
        val n = docs.size
        val out = DoubleArray(n)
        for (t in q) {
            val d = df[t] ?: continue
            val idf = ln(1 + (n - d + 0.5) / (d + 0.5))
            for (i in 0 until n) {
                val f = tf[i][t] ?: continue
                out[i] += idf * f * 2.2 / (f + 1.2 * (0.25 + 0.75 * docs[i].size / avgLen))
            }
        }
        return out
    }
}

/** Books saved in the app's private storage: book.json + vectors.bin per book. */
class Library(context: Context) {
    private val root = File(context.filesDir, "library").apply { mkdirs() }

    fun all(): List<Book> = (root.listFiles() ?: emptyArray()).filter { it.isDirectory }
        .mapNotNull { load(it.name) }.sortedByDescending { it.created }

    fun load(id: String): Book? = try {
        val o = JSONObject(File(root, "$id/book.json").readText())
        val a = o.getJSONArray("chunks")
        Book(o.getString("id"), o.getString("title"), o.optString("source"), o.optInt("pages"),
            (0 until a.length()).map { i -> a.getJSONObject(i).let { Chunk(i, it.getInt("p"), it.optString("h"), it.getString("t")) } },
            o.optString("embedder").ifEmpty { null }, o.optInt("dim"), o.optLong("created"), o.optLong("index_ms"))
    } catch (_: Exception) { null }

    fun save(b: Book, vectors: List<FloatArray>?) {
        val dir = File(root, b.id).apply { mkdirs() }
        val o = JSONObject().put("id", b.id).put("title", b.title).put("source", b.source).put("pages", b.pages)
            .put("embedder", b.embedderId ?: "").put("dim", b.dim).put("created", b.created).put("index_ms", b.indexMs)
            .put("chunks", JSONArray().apply { b.chunks.forEach { put(JSONObject().put("p", it.page).put("h", it.heading).put("t", it.text)) } })
        File(dir, "book.json").writeText(o.toString())
        val vf = File(dir, "vectors.bin")
        if (vectors == null) { vf.delete(); return }
        DataOutputStream(vf.outputStream().buffered()).use { out ->
            val bb = ByteBuffer.allocate(4 * b.dim).order(ByteOrder.LITTLE_ENDIAN)
            for (v in vectors) { bb.clear(); v.forEach { bb.putFloat(it) }; out.write(bb.array()) }
        }
    }

    fun vectors(b: Book): Array<FloatArray>? {
        val vf = File(root, "${b.id}/vectors.bin")
        if (!vf.exists() || b.dim <= 0) return null
        val n = (vf.length() / (4L * b.dim)).toInt()
        if (n != b.chunks.size) return null
        val out = Array(n) { FloatArray(b.dim) }
        DataInputStream(vf.inputStream().buffered()).use { inp ->
            val buf = ByteArray(4 * b.dim)
            for (i in 0 until n) {
                inp.readFully(buf)
                val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
                for (j in 0 until b.dim) out[i][j] = bb.getFloat()
            }
        }
        return out
    }

    fun delete(id: String) { File(root, id).deleteRecursively() }
}

/** In-memory search over one book: keywords (BM25), meaning (embeddings), or both fused. */
class BookIndex(val book: Book, private val vectors: Array<FloatArray>?) {
    private val bm25 = Bm25(book.chunks)

    fun search(query: String, queryVec: FloatArray?, k: Int): List<Hit> {
        val n = book.chunks.size
        if (n == 0) return emptyList()
        val kw = bm25.scores(query)
        val kwOrder = (0 until n).sortedByDescending { kw[it] }.filter { kw[it] > 0 }
        val kwRank = HashMap<Int, Int>().apply { kwOrder.forEachIndexed { r, i -> put(i, r) } }
        var vecRank: Map<Int, Int> = emptyMap()
        val sim = DoubleArray(n)
        if (queryVec != null && vectors != null && queryVec.size == book.dim) {
            for (i in 0 until n) sim[i] = dot(queryVec, vectors[i])
            vecRank = (0 until n).sortedByDescending { sim[it] }.withIndex().associate { it.value to it.index }
        }
        // Reciprocal rank fusion: robust when one of the two signals is weak.
        val fused = (0 until n).map { i ->
            val a = kwRank[i]?.let { 1.0 / (60 + it) } ?: 0.0
            val b = vecRank[i]?.let { 1.0 / (60 + it) } ?: 0.0
            i to (a + b)
        }.filter { it.second > 0 }.sortedByDescending { it.second }
        return fused.take(k).map { (i, s) -> Hit(book.chunks[i], s, kwRank[i], vecRank[i]) }
    }

    private fun dot(a: FloatArray, b: FloatArray): Double {
        var s = 0.0
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    companion object {
        fun cosineNorm(v: FloatArray): Double = sqrt(v.sumOf { (it * it).toDouble() })
    }
}
