package app.adwen.engine

import android.content.Context
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** How to run a model. Found by the auto-tuner, or the safe defaults. */
data class RunConfig(
    val nCtx: Int = 1024,
    val nBatch: Int = 256,
    val threads: Int = 4,
    val cpus: List<Int> = emptyList(),   // empty = all cores
    val poll: Int = 50,
    val mmap: Boolean = true,
    val repack: Boolean = true,
) {
    val cpuString get() = cpus.joinToString(",")
    fun toJson() = JSONObject().put("n_ctx", nCtx).put("n_batch", nBatch).put("threads", threads)
        .put("cpus", cpuString).put("poll", poll).put("mmap", mmap).put("repack", repack)

    fun describe(): String {
        val cores = if (cpus.isEmpty()) "any core" else "cores $cpuString"
        return "$threads threads ($cores), context $nCtx, batch $nBatch"
    }

    companion object {
        fun fromJson(o: JSONObject) = RunConfig(
            nCtx = o.optInt("n_ctx", 1024), nBatch = o.optInt("n_batch", 256),
            threads = o.optInt("threads", 4),
            cpus = o.optString("cpus", "").split(",").mapNotNull { it.trim().toIntOrNull() },
            poll = o.optInt("poll", 50), mmap = o.optBoolean("mmap", true),
            repack = o.optBoolean("repack", true),
        )
    }
}

data class ChatMsg(val role: String, val content: String)

data class GenOptions(
    val maxTokens: Int = 512,
    val temperature: Float = 0.7f,
    val topP: Float = 0.95f,
    val topK: Int = 40,
    val seed: Int = -1,
    val thinking: Boolean = false,
)

data class ChatStats(
    val promptTokens: Int, val cachedTokens: Int, val prefillTokens: Int, val prefillMs: Double,
    val genTokens: Int, val decodeMs: Double, val ttftMs: Double, val droppedMessages: Int,
    val finish: String, val error: String?,
) {
    val prefillTps get() = if (prefillMs > 0) prefillTokens / (prefillMs / 1000) else 0.0
    val decodeTps get() = if (decodeMs > 0 && genTokens > 0) genTokens / (decodeMs / 1000) else 0.0

    companion object {
        fun parse(s: String): ChatStats {
            val o = JSONObject(s)
            return ChatStats(
                o.optInt("prompt_tokens"), o.optInt("cached_tokens"), o.optInt("prefill_tokens"),
                o.optDouble("prefill_ms", 0.0), o.optInt("gen_tokens"), o.optDouble("decode_ms", 0.0),
                o.optDouble("ttft_ms", -1.0), o.optInt("dropped_messages"),
                o.optString("finish", "error"), o.optString("error").ifEmpty { null },
            )
        }
    }
}

data class BenchResult(val ppTps: Double, val ppSd: Double, val tgTps: Double, val tgSd: Double, val cancelled: Boolean)

data class LoadedModel(val path: String, val name: String, val config: RunConfig, val info: JSONObject)

/**
 * The one llama.cpp engine in the app. All native work runs on a single
 * background thread, so the chat screen, the tuner and the API server can
 * share it safely (they queue up behind each other).
 */
object Engine {
    private val dispatcher: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { r -> Thread(null, r, "locai-engine", 16L shl 20) }
            .asCoroutineDispatcher()
    private val lock = Mutex()
    private var initialized = false

    private val _loaded = MutableStateFlow<LoadedModel?>(null)
    val loaded: StateFlow<LoadedModel?> = _loaded

    private val _busy = MutableStateFlow<String?>(null)
    /** What the engine is doing right now (null = idle). */
    val busy: StateFlow<String?> = _busy

    fun init(context: Context) {
        if (initialized) return
        LlamaNative.init(context.applicationInfo.nativeLibraryDir)
        initialized = true
    }

    private suspend fun <T> exec(what: String, block: () -> T): T = lock.withLock {
        withContext(dispatcher) {
            _busy.value = what
            try { block() } finally { _busy.value = null }
        }
    }

    fun systemInfo(): String = LlamaNative.systemInfo()

    /** Load (or reload) a model with a config. Returns an error message or null. */
    suspend fun load(path: String, name: String, cfg: RunConfig): String? = exec("Loading $name") {
        val cur = _loaded.value
        if (cur == null || cur.path != path || cur.config.mmap != cfg.mmap || cur.config.repack != cfg.repack) {
            _loaded.value = null
            if (_embedder.value?.startsWith("self:") == true) _embedder.value = null
            if (!File(path).exists()) return@exec "Model file is missing"
            if (!LlamaNative.loadModel(path, cfg.mmap, cfg.repack)) return@exec LlamaNative.lastError()
        }
        if (!LlamaNative.createContext(cfg.nCtx, cfg.nBatch, cfg.threads, cfg.cpuString, cfg.poll)) {
            _loaded.value = null
            LlamaNative.unload()
            return@exec LlamaNative.lastError()
        }
        _loaded.value = LoadedModel(path, name, cfg, JSONObject(LlamaNative.modelInfo()))
        null
    }

    /** Change threads / cores without reloading anything. */
    suspend fun setThreads(threads: Int, cpus: List<Int>, poll: Int): Boolean = exec("Tuning") {
        val ok = LlamaNative.setThreads(threads, cpus.joinToString(","), poll)
        _loaded.value?.let { if (ok) _loaded.value = it.copy(config = it.config.copy(threads = threads, cpus = cpus, poll = poll)) }
        ok
    }

    suspend fun unload() = exec("Unloading") {
        if (_embedder.value?.startsWith("self:") == true) _embedder.value = null
        LlamaNative.unload()
        _loaded.value = null
    }

    suspend fun bench(pp: Int, tg: Int, reps: Int): BenchResult = exec("Speed test") {
        val o = JSONObject(LlamaNative.bench(pp, tg, reps))
        BenchResult(o.optDouble("pp_tps", 0.0), o.optDouble("pp_sd", 0.0),
            o.optDouble("tg_tps", 0.0), o.optDouble("tg_sd", 0.0), o.optBoolean("cancelled"))
    }

    suspend fun chat(messages: List<ChatMsg>, opts: GenOptions, onToken: (String) -> Boolean): ChatStats =
        exec("Answering") {
            if (_loaded.value == null) {
                return@exec ChatStats(0, 0, 0, 0.0, 0, 0.0, -1.0, 0, "error", "No model loaded")
            }
            val raw = LlamaNative.chat(
                messages.map { it.role }.toTypedArray(), messages.map { it.content }.toTypedArray(),
                opts.maxTokens, opts.temperature, opts.topP, opts.topK, opts.seed, opts.thinking,
            ) { piece -> onToken(piece) }
            ChatStats.parse(raw)
        }

    /** Mixture-of-experts streaming counters since the last reset ({"moe":false} for dense models). */
    /** Which embedder is loaded: a file path, "self" (the chat model) or null. */
    private val _embedder = MutableStateFlow<String?>(null)
    val embedder: StateFlow<String?> = _embedder

    /** Load an embedding model (path) or use the chat model itself (path = null). Returns an error or null. */
    suspend fun loadEmbedder(path: String?): String? = exec("Loading search model") {
        val key = path ?: "self:" + (_loaded.value?.path ?: "")
        if (_embedder.value == key) return@exec null
        _embedder.value = null
        if (!LlamaNative.embedLoad(path ?: "", 4)) return@exec LlamaNative.lastError()
        _embedder.value = key
        null
    }

    suspend fun unloadEmbedder() = exec("Unloading search model") { LlamaNative.embedUnload(); _embedder.value = null }

    suspend fun embed(text: String): FloatArray? = exec("Searching") { LlamaNative.embed(text) }

    /**
     * Embed many texts, [group] at a time (the engine packs several per pass).
     * Each group is its own engine turn so chat can still run in between.
     * [onGroup] gets the vectors of each group in order; return false to stop.
     */
    suspend fun embedAll(texts: List<String>, group: Int = 16, onGroup: suspend (Int, List<FloatArray>) -> Boolean): Boolean {
        var i = 0
        while (i < texts.size) {
            val part = texts.subList(i, minOf(texts.size, i + group))
            val flat = exec("Reading the book") { LlamaNative.embedBatch(part.toTypedArray()) } ?: return false
            val dim = flat.size / part.size
            val vs = List(part.size) { k -> flat.copyOfRange(k * dim, (k + 1) * dim) }
            if (!onGroup(i, vs)) return false
            i += part.size
        }
        return true
    }

    /** Tokens in [text] for the loaded chat model, or a rough estimate if none is loaded. */
    suspend fun countTokens(text: String): Int = exec("Counting") {
        val n = if (_loaded.value != null) LlamaNative.countTokens(text) else -1
        if (n >= 0) n else (text.length / 3.6).toInt() + 1
    }

    /** Forget the cached prompt (KV cache) so nothing from earlier chats stays in memory. */
    suspend fun clearCache() = exec("Clearing cache") { if (_loaded.value != null) LlamaNative.clearCache() }

    suspend fun expertStats(reset: Boolean): JSONObject = exec("Stats") { JSONObject(LlamaNative.expertStats(reset)) }

    /** Turn expert prediction/prefetch on or off (to measure what it gains). */
    suspend fun setExpertPrefetch(on: Boolean) = exec("Settings") { LlamaNative.setExpertPrefetch(on) }

    /** Stop the current answer or speed test. Safe from any thread. */
    fun cancel() = LlamaNative.cancel()
}

/** Removes <think>...</think> blocks (and a dangling open one) from model output. */
fun stripThinking(text: String): String {
    var s = text.replace(Regex("(?s)<think>.*?</think>"), "")
    val open = s.indexOf("<think>")
    if (open >= 0) s = s.substring(0, open)
    return s.trimStart()
}
