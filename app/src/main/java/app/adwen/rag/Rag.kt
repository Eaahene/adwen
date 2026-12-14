package app.adwen.rag

import android.content.Context
import android.net.Uri
import app.adwen.engine.Engine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Book search for the teacher mode: import → split → (embed) → save, and
 * retrieve the best passages for a question.
 */
class Rag(private val context: Context) {
    val library = Library(context)
    private val dir = (context.getExternalFilesDir("embedders") ?: File(context.filesDir, "embedders")).apply { mkdirs() }
    private val open = HashMap<String, BookIndex>()

    fun file(spec: EmbedderSpec): File? = spec.fileName?.let { File(dir, it) }
    fun isDownloaded(spec: EmbedderSpec) = file(spec)?.let { it.exists() && it.length() > 1_000_000 } ?: true

    /** Download a search model with progress (0..1). Throws on failure. */
    suspend fun download(spec: EmbedderSpec, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val target = file(spec) ?: return@withContext
        val part = File(target.path + ".part")
        val conn = URL(spec.url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 20000; conn.readTimeout = 30000
        if (conn.responseCode !in 200..299) throw IllegalStateException("Download failed (HTTP ${conn.responseCode})")
        val total = conn.contentLengthLong.takeIf { it > 0 } ?: (spec.sizeMb * 1_000_000L)
        conn.inputStream.use { inp ->
            part.outputStream().use { out ->
                val buf = ByteArray(1 shl 16); var done = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                }
            }
        }
        if (!part.renameTo(target)) throw IllegalStateException("Could not save the search model")
    }

    /** The id stored with a book: tied to the chat model when the chat model makes the vectors. */
    private fun storedId(spec: EmbedderSpec): String? = when {
        spec.keywordsOnly -> null
        spec.usesChatModel -> "self:" + (Engine.loaded.value?.path?.let { File(it).name } ?: "")
        else -> spec.id
    }

    /** Make sure the embedder for [spec] is loaded. Returns an error or null. */
    suspend fun ensureEmbedder(spec: EmbedderSpec): String? = when {
        spec.keywordsOnly -> null
        spec.usesChatModel -> if (Engine.loaded.value == null) "Load a chat model first" else Engine.loadEmbedder(null)
        !isDownloaded(spec) -> "Download ${spec.name} first"
        else -> Engine.loadEmbedder(file(spec)!!.absolutePath)
    }

    data class Progress(val label: String, val fraction: Float)

    suspend fun import(uri: Uri, spec: EmbedderSpec, onProgress: (Progress) -> Unit): Book {
        onProgress(Progress("Reading the file", 0f))
        val doc = withContext(Dispatchers.IO) {
            TextExtract.read(context, uri) { p, n -> onProgress(Progress("Reading page $p of $n", 0.3f * p / n)) }
        }
        return index(doc, uri.toString(), spec, onProgress = onProgress)
    }

    suspend fun index(doc: DocText, source: String, spec: EmbedderSpec, save: Boolean = true, onProgress: (Progress) -> Unit): Book {
        if (doc.pages.isEmpty()) throw IllegalStateException(
            "No text found. If this is a scanned PDF (photos of pages), it has no text to read.")
        val chunks = withContext(Dispatchers.Default) { Chunker.split(doc) }
        if (chunks.isEmpty()) throw IllegalStateException("The file has too little text")
        val t0 = System.currentTimeMillis()
        var vectors: List<FloatArray>? = null
        var dim = 0
        if (!spec.keywordsOnly) {
            ensureEmbedder(spec)?.let { throw IllegalStateException(it) }
            onProgress(Progress("Understanding ${chunks.size} passages", 0.3f))
            val texts = chunks.map { spec.docPrefix + (if (it.heading.isNotBlank()) it.heading + ". " else "") + it.text }
            val vs = Engine.embedAll(texts) { i ->
                onProgress(Progress("Understanding passage $i of ${chunks.size}", 0.3f + 0.7f * i / chunks.size)); true
            }
            if (vs.any { it == null } || vs.size != chunks.size) throw IllegalStateException("The search model failed on some passages")
            vectors = vs.map { it!! }
            dim = vectors.first().size
        }
        val book = Book(System.currentTimeMillis().toString(), doc.title, source, doc.pages.maxOf { it.first },
            chunks, storedId(spec), dim, System.currentTimeMillis(), System.currentTimeMillis() - t0)
        if (save) withContext(Dispatchers.IO) { library.save(book, vectors) }
        else open[book.id] = BookIndex(book, vectors?.toTypedArray())
        onProgress(Progress("Ready", 1f))
        return book
    }

    fun index(book: Book): BookIndex = open.getOrPut(book.id) { BookIndex(book, library.vectors(book)) }

    fun delete(book: Book) { open.remove(book.id); library.delete(book.id) }

    /** Which embedder a book needs for meaning search right now, or null if only keywords can be used. */
    fun specFor(book: Book): EmbedderSpec? {
        val id = book.embedderId ?: return null
        if (id.startsWith("self:")) {
            val cur = Engine.loaded.value?.path?.let { File(it).name }
            return if (cur != null && id == "self:$cur") EmbedderSpec.CHAT_MODEL else null
        }
        return EmbedderSpec.ALL.firstOrNull { it.id == id }?.takeIf { isDownloaded(it) }
    }

    /** Find passages for a question. Falls back to keywords if the book's search model can't be used. */
    suspend fun retrieve(book: Book, question: String, k: Int = 6): Pair<List<Hit>, Long> {
        val t0 = System.currentTimeMillis()
        val spec = specFor(book)
        var qv: FloatArray? = null
        if (spec != null && ensureEmbedder(spec) == null) qv = Engine.embed(spec.queryPrefix + question)
        val hits = withContext(Dispatchers.Default) { index(book).search(question, qv, k) }
        return hits to (System.currentTimeMillis() - t0)
    }
}
