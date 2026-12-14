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

    /**
     * Step 1 (fast): read the file, split it, save it. The book can be used straight away
     * with keyword search. Call [embed] afterwards (in the background) for meaning search.
     */
    suspend fun import(uri: Uri, onProgress: (Progress) -> Unit): Book {
        onProgress(Progress("Opening the file", 0f))
        val doc = withContext(Dispatchers.IO) {
            TextExtract.read(context, uri) { p, n -> onProgress(Progress("Reading page $p of $n", 0.9f * p / n)) }
        }
        return create(doc, uri.toString(), onProgress)
    }

    suspend fun create(doc: DocText, source: String, onProgress: (Progress) -> Unit = {}): Book {
        if (doc.pages.isEmpty()) throw IllegalStateException(
            "No text found. If this is a scanned PDF (photos of pages), it has no text to read.")
        onProgress(Progress("Splitting into passages", 0.95f))
        val chunks = withContext(Dispatchers.Default) { Chunker.split(doc) }
        if (chunks.isEmpty()) throw IllegalStateException("The file has too little text")
        val info = BookInfo(System.currentTimeMillis().toString(), doc.title, source, doc.pages.maxOf { it.first },
            chunks.size, null, 0, System.currentTimeMillis(), 0)
        return withContext(Dispatchers.IO) { library.create(info, chunks) }
    }

    /**
     * Step 2 (slow, resumable): turn every passage into a vector with [spec]. Vectors are saved
     * as they are made, so if the app is stopped it carries on from where it was.
     * Returns the finished book info, or null if stopped.
     */
    suspend fun embed(bookId: String, spec: EmbedderSpec, onProgress: (Int, Int) -> Unit): BookInfo? {
        if (spec.keywordsOnly) return library.info(bookId)
        val book = withContext(Dispatchers.IO) { library.load(bookId) } ?: throw IllegalStateException("Book not found")
        ensureEmbedder(spec)?.let { throw IllegalStateException(it) }
        val target = storedId(spec)!!
        var info = book.info
        if (info.pending != target) info = withContext(Dispatchers.IO) { library.startVectors(info, target) }
        // how many are already done (resume)
        var dim = info.dim
        var done = if (dim > 0) library.vectorCount(bookId, dim) else 0
        val t0 = System.currentTimeMillis() - info.indexMs
        val texts = book.chunks.map { spec.docPrefix + (if (it.heading.isNotBlank()) it.heading + ". " else "") + it.text }
        onProgress(done, texts.size)
        val ok = Engine.embedAll(texts.drop(done)) { _, vs ->
            if (dim == 0) { dim = vs[0].size; info = info.copy(dim = dim).also { withContext(Dispatchers.IO) { library.writeInfo(it) } } }
            withContext(Dispatchers.IO) { library.appendVectors(bookId, vs) }
            done += vs.size
            info = info.copy(indexMs = System.currentTimeMillis() - t0)
            onProgress(done, texts.size)
            currentCoroutineContext().ensureActive()
            true
        }
        if (!ok || done < texts.size) {
            withContext(Dispatchers.IO) { library.writeInfo(info) }
            return null
        }
        val fin = info.copy(embedderId = target, dim = dim, pending = null, embedded = done)
        withContext(Dispatchers.IO) { library.writeInfo(fin) }
        open.remove(bookId)
        return fin
    }

    /** For the built-in test: build everything in memory, nothing saved. */
    suspend fun buildInMemory(doc: DocText, spec: EmbedderSpec, onProgress: (Progress) -> Unit): Book {
        val chunks = withContext(Dispatchers.Default) { Chunker.split(doc) }
        var vectors: Array<FloatArray>? = null
        var dim = 0
        if (!spec.keywordsOnly) {
            ensureEmbedder(spec)?.let { throw IllegalStateException(it) }
            val texts = chunks.map { spec.docPrefix + (if (it.heading.isNotBlank()) it.heading + ". " else "") + it.text }
            val all = ArrayList<FloatArray>()
            Engine.embedAll(texts) { _, vs -> all += vs; onProgress(Progress("Preparing the test book", all.size.toFloat() / texts.size)); true }
            if (all.size != texts.size) throw IllegalStateException("The search model failed")
            vectors = all.toTypedArray(); dim = all[0].size
        }
        val info = BookInfo("test-" + spec.id, doc.title, "builtin", doc.pages.maxOf { it.first }, chunks.size,
            storedId(spec), dim, System.currentTimeMillis(), 0)
        val book = Book(info, chunks)
        open[info.id] = BookIndex(book, vectors)
        return book
    }

    fun index(book: Book): BookIndex = open.getOrPut(book.id) { BookIndex(book, library.vectors(book)) }

    fun delete(id: String) { open.remove(id); library.delete(id) }

    /** Which embedder a book needs for meaning search right now, or null if only keywords can be used. */
    fun specFor(book: Book): EmbedderSpec? = specFor(book.info)

    fun specFor(book: BookInfo): EmbedderSpec? {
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
