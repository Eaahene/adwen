package app.adwen.rag

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln
import kotlin.math.sqrt

/** One piece of a book: about a paragraph or two. */
data class Chunk(val index: Int, val page: Int, val heading: String, val text: String)

/** How a book was made searchable. */
enum class SearchKind { KEYWORDS, EMBEDDING }

/** What the Library list needs, without the book's text (cheap to load for many books). */
data class BookInfo(
    val id: String, val title: String, val source: String, val pages: Int, val passages: Int,
    /** Search model whose vectors are complete, or null (keywords only). "self:<file>" = a chat model. */
    val embedderId: String?, val dim: Int, val created: Long, val indexMs: Long,
    /** Search model whose vectors are still being made (resumes after a restart). */
    val pending: String? = null,
    /** Passages already turned into vectors for [pending]. */
    val embedded: Int = 0,
) {
    val kind get() = if (embedderId != null && dim > 0) SearchKind.EMBEDDING else SearchKind.KEYWORDS

    fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title).put("source", source).put("pages", pages)
        .put("passages", passages).put("embedder", embedderId ?: "").put("dim", dim).put("created", created)
        .put("index_ms", indexMs).put("pending", pending ?: "")

    companion object {
        fun fromJson(o: JSONObject, passages: Int = o.optInt("passages")) = BookInfo(
            o.getString("id"), o.getString("title"), o.optString("source"), o.optInt("pages"), passages,
            o.optString("embedder").ifEmpty { null }, o.optInt("dim"), o.optLong("created"), o.optLong("index_ms"),
            o.optString("pending").ifEmpty { null })
    }
}

/** A book with its text, loaded only when it is opened. */
data class Book(val info: BookInfo, val chunks: List<Chunk>) {
    val id get() = info.id
    val title get() = info.title
    val pages get() = info.pages
    val embedderId get() = info.embedderId
    val dim get() = info.dim
    val kind get() = info.kind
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

    /** One pass over the PDF; a form-feed marks each page end so pages can be split afterwards. */
    private fun readPdf(ctx: Context, uri: Uri, title: String, onPage: (Int, Int) -> Unit): DocText {
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(ctx.applicationContext)
        val pages = ArrayList<Pair<Int, String>>()
        var docTitle: String? = null
        ctx.contentResolver.openInputStream(uri)!!.use { input ->
            com.tom_roush.pdfbox.pdmodel.PDDocument.load(input,
                com.tom_roush.pdfbox.io.MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                val n = doc.numberOfPages
                val sb = StringBuilder()
                val strip = object : com.tom_roush.pdfbox.text.PDFTextStripper() {
                    override fun endPage(page: com.tom_roush.pdfbox.pdmodel.PDPage?) {
                        super.endPage(page)
                        onPage(currentPageNo, n)
                    }
                }
                strip.sortByPosition = true
                strip.pageEnd = "\u000C"
                val w = java.io.StringWriter()
                strip.writeText(doc, w)
                sb.append(w.toString())
                sb.split('\u000C').forEachIndexed { i, t -> if (t.isNotBlank() && i < n) pages += (i + 1) to t }
                docTitle = doc.documentInformation?.title?.takeIf { it.isNotBlank() }?.trim()
            }
        }
        return DocText(docTitle ?: title, pages)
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

/**
 * Books in the app's private storage, one folder each:
 * meta.json (small, read at start), chunks.json (the text, read when opened),
 * vectors.bin (float32 vectors, appended as they are made, so indexing can resume).
 * A ".locai" pack is the same three files in a zip, to copy a ready book to other tablets.
 */
class Library(context: Context) {
    private val root = File(context.filesDir, "library").apply { mkdirs() }
    private fun dir(id: String) = File(root, id)

    fun infos(): List<BookInfo> = (root.listFiles() ?: emptyArray()).filter { it.isDirectory }
        .mapNotNull { info(it.name) }.sortedByDescending { it.created }

    fun info(id: String): BookInfo? = try {
        val d = dir(id)
        migrateOld(d)
        val i = BookInfo.fromJson(JSONObject(File(d, "meta.json").readText()))
        if (i.pending != null && i.dim > 0) i.copy(embedded = vectorCount(id, i.dim)) else i
    } catch (_: Exception) { null }

    /** v0.1.11 kept everything in book.json. */
    private fun migrateOld(d: File) {
        val old = File(d, "book.json")
        if (File(d, "meta.json").exists() || !old.exists()) return
        val o = JSONObject(old.readText())
        File(d, "chunks.json").writeText(o.getJSONArray("chunks").toString())
        val n = o.getJSONArray("chunks").length()
        File(d, "meta.json").writeText(BookInfo.fromJson(o, n).toJson().toString())
        old.delete()
    }

    fun load(id: String): Book? = try {
        val i = info(id) ?: throw IllegalStateException()
        val a = JSONArray(File(dir(id), "chunks.json").readText())
        Book(i, (0 until a.length()).map { k -> a.getJSONObject(k).let { Chunk(k, it.getInt("p"), it.optString("h"), it.getString("t")) } })
    } catch (_: Exception) { null }

    fun create(info: BookInfo, chunks: List<Chunk>): Book {
        val d = dir(info.id).apply { mkdirs() }
        File(d, "chunks.json").writeText(JSONArray().apply {
            chunks.forEach { put(JSONObject().put("p", it.page).put("h", it.heading).put("t", it.text)) }
        }.toString())
        writeInfo(info)
        return Book(info, chunks)
    }

    fun writeInfo(info: BookInfo) {
        val tmp = File(dir(info.id), "meta.json.tmp")
        tmp.writeText(info.toJson().toString())
        tmp.renameTo(File(dir(info.id), "meta.json"))
    }

    /** Start (or restart) making vectors with another search model. */
    fun startVectors(info: BookInfo, pending: String): BookInfo {
        File(dir(info.id), "vectors.bin").delete()
        return info.copy(pending = pending, dim = 0, embedderId = null, embedded = 0).also { writeInfo(it) }
    }

    fun vectorCount(id: String, dim: Int): Int =
        if (dim <= 0) 0 else (File(dir(id), "vectors.bin").length() / (4L * dim)).toInt()

    fun appendVectors(id: String, vs: List<FloatArray>) {
        if (vs.isEmpty()) return
        val dim = vs[0].size
        val bb = ByteBuffer.allocate(4 * dim * vs.size).order(ByteOrder.LITTLE_ENDIAN)
        vs.forEach { v -> v.forEach { bb.putFloat(it) } }
        java.io.FileOutputStream(File(dir(id), "vectors.bin"), true).use { it.write(bb.array()) }
    }

    fun vectors(b: Book): Array<FloatArray>? {
        val vf = File(dir(b.id), "vectors.bin")
        if (b.kind != SearchKind.EMBEDDING || !vf.exists()) return null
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

    fun delete(id: String) { dir(id).deleteRecursively() }

    /** Zip a ready book so it can be copied to other phones and tablets. */
    fun exportPack(id: String, out: File): File {
        java.util.zip.ZipOutputStream(out.outputStream().buffered()).use { z ->
            for (name in listOf("meta.json", "chunks.json", "vectors.bin")) {
                val f = File(dir(id), name)
                if (!f.exists()) continue
                z.putNextEntry(java.util.zip.ZipEntry(name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
            }
        }
        return out
    }

    /** Add a book from a pack. Gets a new id so the same pack can't clash with a book already here. */
    fun importPack(input: java.io.InputStream): BookInfo {
        val id = System.currentTimeMillis().toString()
        val d = dir(id).apply { mkdirs() }
        try {
            java.util.zip.ZipInputStream(input.buffered()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.name in setOf("meta.json", "chunks.json", "vectors.bin")) File(d, e.name).outputStream().use { z.copyTo(it) }
                }
            }
            val o = JSONObject(File(d, "meta.json").readText())
            val n = JSONArray(File(d, "chunks.json").readText()).length()
            var i = BookInfo.fromJson(o, n).copy(id = id, created = System.currentTimeMillis(), pending = null)
            if (i.dim > 0 && vectorCount(id, i.dim) != n) i = i.copy(embedderId = null, dim = 0)
            if (i.embedderId == null) File(d, "vectors.bin").delete()
            writeInfo(i)
            return i
        } catch (e: Exception) {
            d.deleteRecursively()
            throw IllegalStateException("This is not a valid LocAi book pack")
        }
    }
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

object TextExtractName {
    /** A ready-made book pack (.locai; older .adwenbook packs still work) rather than a document to read. */
    fun isPack(ctx: Context, uri: Uri): Boolean {
        val n = TextExtract.displayName(ctx, uri).lowercase()
        return n.endsWith(".locai") || n.endsWith(".adwenbook") || n.endsWith(".zip")
    }
}
