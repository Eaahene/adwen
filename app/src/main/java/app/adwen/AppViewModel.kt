package app.adwen

import android.app.Application
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.adwen.bench.BenchSummary
import app.adwen.bench.Benchmark
import app.adwen.bench.QuestionResult
import app.adwen.bench.ResultsDir
import app.adwen.chats.ChatStore
import app.adwen.rag.Book
import app.adwen.rag.BookInfo
import app.adwen.rag.TextExtractName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.adwen.rag.EmbedderSpec
import app.adwen.rag.Hit
import app.adwen.rag.Rag
import app.adwen.rag.RagBench
import app.adwen.rag.RagRow
import app.adwen.rag.RagSummary
import app.adwen.rag.Teacher
import app.adwen.chats.Conversation
import app.adwen.chats.SavedMsg
import app.adwen.voice.Listener
import app.adwen.voice.Speaker
import app.adwen.device.Device
import app.adwen.device.DeviceProfile
import app.adwen.device.Profiler
import app.adwen.engine.ChatMsg
import app.adwen.engine.CrashGuard
import app.adwen.engine.ChatStats
import app.adwen.engine.Engine
import app.adwen.engine.GenOptions
import app.adwen.engine.RunConfig
import app.adwen.engine.stripThinking
import app.adwen.models.CatalogModel
import app.adwen.models.LocalModel
import app.adwen.models.ModelStore
import app.adwen.tune.AutoTuner
import app.adwen.tune.TuneResult
import app.adwen.tune.TuneStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class UiMsg(val role: String, val text: String, val stats: ChatStats? = null, val note: String? = null,
                 val sources: List<Hit>? = null)

data class TaskState(val running: Boolean = false, val label: String = "", val progress: Float = 0f,
                     val lines: List<String> = emptyList())

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context get() = getApplication()
    val store = ModelStore(app)
    private val tuneStore = TuneStore(app)
    val guard = CrashGuard(app)
    private val tuner = AutoTuner(app, guard)
    /** What crashed the app last time (shown once, can be shared). */
    val lastCrash = MutableStateFlow<CrashGuard.Crash?>(null)
    private val benchmark = Benchmark(app)
    val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    val catalog = MutableStateFlow(store.catalog)
    val local = MutableStateFlow(store.local())
    val downloads = MutableStateFlow<List<ModelStore.Progress>>(emptyList())
    val freeRam = MutableStateFlow(Device.freeRamMb(app))
    val totalRam = Device.totalRamMb(app)
    val importing = MutableStateFlow<String?>(null)
    val message = MutableStateFlow<String?>(null)

    val messages = MutableStateFlow<List<UiMsg>>(emptyList())
    val generating = MutableStateFlow(false)
    val tune = MutableStateFlow(TaskState())
    val bench = MutableStateFlow(TaskState())
    val lastBench = MutableStateFlow<BenchSummary?>(null)
    val results = MutableStateFlow(ResultsDir.all(app))

    // ---- Library / teacher mode (RAG) ----
    val rag = Rag(app)
    private val ragBench = RagBench(app, rag)
    val books = MutableStateFlow(rag.library.infos())
    /** The book the student is asking about in Learn (null = general chat). Loaded only when chosen. */
    val activeBook = MutableStateFlow<Book?>(null)
    /** Books whose AI search is being prepared: id -> (done, total). */
    val embedding = MutableStateFlow<Map<String, Pair<Int, Int>>>(emptyMap())
    private var embedJob: Job? = null
    /** Keep the model in memory (with a notification) when switching apps. */
    var keepModel = settings.getBoolean("keep_model", true)
        set(v) { field = v; settings.edit().putBoolean("keep_model", v).apply(); KeepAlive.setModel(if (v) Engine.loaded.value?.name else null) }
    val bookTask = MutableStateFlow(TaskState())
    val ragTest = MutableStateFlow(TaskState())
    val ragRows = MutableStateFlow<List<RagRow>>(emptyList())
    val ragRuns = MutableStateFlow(RagSummary.all(app))
    val embedderDownload = MutableStateFlow<Float?>(null)
    var embedderId: String
        get() = settings.getString("embedder", EmbedderSpec.BGE_SMALL.id)!!
        set(v) { settings.edit().putString("embedder", v).apply() }
    private var bookJob: Job? = null
    private val profiler = Profiler(app)
    val profile = MutableStateFlow(profiler.saved())
    val profiling = MutableStateFlow<String?>(null)

    var systemPrompt = settings.getString("system_prompt", null) ?: benchmark.systemPrompt()
        set(v) { field = v; settings.edit().putString("system_prompt", v).apply() }
    var thinking = settings.getBoolean("thinking", false)
        set(v) { field = v; settings.edit().putBoolean("thinking", v).apply() }
    var maxTokens = settings.getInt("max_tokens", 512)
        set(v) { field = v; settings.edit().putInt("max_tokens", v).apply() }
    /** Include a short summary of earlier conversations in the model's instructions. */
    var memoryOn = settings.getBoolean("memory", true)
        set(v) { field = v; settings.edit().putBoolean("memory", v).apply() }
    /** Read answers aloud while they are written. */
    val speakOn = MutableStateFlow(settings.getBoolean("speak", false))
    fun setSpeak(on: Boolean) {
        speakOn.value = on; settings.edit().putBoolean("speak", on).apply()
        if (!on) speaker.stop()
    }

    private val chatStore = ChatStore(app)
    val conversations = MutableStateFlow(chatStore.all())
    val currentChat = MutableStateFlow<String?>(null)
    val speaker = Speaker(app)
    val listener = Listener(app)

    var wifiOnly = settings.getBoolean("wifi_only", false)
        set(v) { field = v; settings.edit().putBoolean("wifi_only", v).apply() }

    private var genJob: Job? = null
    private var taskJob: Job? = null

    init {
        Engine.init(app)
        viewModelScope.launch {
            if (store.refreshCatalog(BuildConfig.CATALOG_URL)) catalog.value = store.catalog
        }
        if (profile.value == null) runProfile()  // first start: profile the phone, like Magnitude does
        viewModelScope.launch {
            while (isActive) {
                freeRam.value = Device.freeRamMb(ctx)
                val d = store.pollDownloads()
                if (d.any { it.status == DownloadManager.STATUS_SUCCESSFUL || it.status == DownloadManager.STATUS_FAILED } ||
                    d.size != downloads.value.size) refreshLocal()
                d.firstOrNull { it.status == DownloadManager.STATUS_FAILED }?.let {
                    message.value = "Download of ${it.modelFile} failed ${ModelStore.reasonText(it.reason)}".trim()
                }
                downloads.value = d.filter { it.status != DownloadManager.STATUS_SUCCESSFUL && it.status != DownloadManager.STATUS_FAILED }
                delay(if (downloads.value.isEmpty()) 4000 else 1000)
            }
        }
        // reopen the most recent conversation
        conversations.value.firstOrNull()?.let { openChat(it.id) }
        settings.getString("active_book", null)?.let { id -> activeBook.value = rag.library.load(id) }
        // Keep the app alive in the background while a model is loaded or something is running.
        KeepAlive.onUnload = { unload() }
        viewModelScope.launch { Engine.loaded.collect { KeepAlive.setModel(if (keepModel) it?.name else null) } }
        fun mirror(id: String, f: kotlinx.coroutines.flow.StateFlow<TaskState>) = viewModelScope.launch {
            f.collect { t -> if (t.running) KeepAlive.start(id, t.label, t.progress) else KeepAlive.done(id) }
        }
        mirror("tune", tune); mirror("bench", bench); mirror("rag", ragTest); mirror("book", bookTask)
        viewModelScope.launch { generating.collect { if (it) KeepAlive.start("chat", "Writing an answer") else KeepAlive.done("chat") } }
        viewModelScope.launch {
            embedding.collect { m ->
                val e = m.entries.firstOrNull()
                if (e == null) KeepAlive.done("embed")
                else KeepAlive.start("embed", "Preparing AI search: ${books.value.firstOrNull { it.id == e.key }?.title ?: "book"}",
                    e.value.first.toFloat() / e.value.second.coerceAtLeast(1))
            }
        }
        // finish any book whose AI search was interrupted
        resumeEmbedding()
        lastCrash.value = guard.checkLastRun()
        if (lastCrash.value != null) {
            // Don't reload straight away: the same step could crash again.
            message.value = "Adwen closed unexpectedly last time. Details are in Tune & test."
        } else {
            // reload the last model on start
            settings.getString("last_model", null)?.let { path ->
                local.value.firstOrNull { it.path == path }?.let { load(it) }
            }
        }
    }

    /** Measure RAM and storage speed so model speeds can be predicted before download. */
    fun runProfile() {
        if (profiling.value != null) return
        viewModelScope.launch {
            profiling.value = "Starting"
            try {
                profile.value = profiler.run(store.dir.absolutePath) { profiling.value = it }
            } catch (e: Exception) {
                message.value = "Profile failed: ${e.message}"
            }
            profiling.value = null
        }
    }

    fun refreshLocal() {
        profile.value = profiler.saved()
        local.value = store.local()
        results.value = ResultsDir.all(ctx)
    }

    fun tuned(m: LocalModel): TuneResult? = tuneStore.get(m)

    fun download(c: CatalogModel) {
        val needMb = c.sizeMb + 50
        if (store.freeStorageMb() < needMb) { message.value = "Not enough storage: need $needMb MB"; return }
        store.startDownload(c.url, c.fileName, c.name, wifiOnly)
        message.value = "Downloading ${c.name} (${c.sizeMb} MB). You can leave the app."
        viewModelScope.launch { downloads.value = store.pollDownloads() }
    }

    fun downloadUrl(url: String) {
        val clean = url.trim().replace("/blob/", "/resolve/")
        if (!clean.startsWith("http") || !clean.substringBefore('?').endsWith(".gguf")) {
            message.value = "Paste a direct link to a .gguf file"; return
        }
        val name = clean.substringBefore('?').substringAfterLast('/')
        store.startDownload(clean, name, name, wifiOnly)
        viewModelScope.launch { downloads.value = store.pollDownloads() }
    }

    fun cancelDownload(id: Long) { store.cancelDownload(id); viewModelScope.launch { downloads.value = store.pollDownloads() } }

    fun importFile(uri: Uri) = viewModelScope.launch {
        importing.value = "Copying…"
        val f = store.importFile(uri) { done, total ->
            importing.value = if (total > 0) "Copying ${done * 100 / total}%" else "Copying ${done / 1_000_000} MB"
        }
        importing.value = null
        message.value = if (f != null) "Imported ${f.name}" else "Could not import that file"
        refreshLocal()
    }

    fun delete(m: LocalModel) = viewModelScope.launch {
        if (Engine.loaded.value?.path == m.path) Engine.unload()
        store.delete(m); tuneStore.clear(m); refreshLocal()
    }

    fun configFor(m: LocalModel): RunConfig = tuneStore.get(m)?.config ?: tuner.defaultConfig(m)

    /** Load a model. If it was never tuned on this device, tune it first (quick sweep). */
    fun load(m: LocalModel, autoTune: Boolean = true) {
        taskJob?.cancel()
        taskJob = viewModelScope.launch {
            settings.edit().putString("last_model", m.path).apply()
            if (autoTune && tuneStore.get(m) == null) { runTune(m, quick = true); return@launch }
            tune.value = TaskState(true, "Loading ${m.name}")
            val err = Engine.load(m.path, m.name, configFor(m))
            tune.value = TaskState()
            if (err != null) message.value = "Could not load ${m.name}: $err"
        }
    }

    fun unload() = viewModelScope.launch { Engine.unload() }

    fun startTune(m: LocalModel, quick: Boolean) {
        taskJob?.cancel()
        taskJob = viewModelScope.launch { runTune(m, quick) }
    }

    private suspend fun runTune(m: LocalModel, quick: Boolean) {
        val lines = ArrayList<String>()
        tune.value = TaskState(true, "Auto-tuning ${m.name}", 0f)
        try {
            val r = tuner.tune(m, quick) { label, p ->
                lines += label
                tune.value = TaskState(true, label, p, lines.toList())
            }
            tune.value = TaskState(false, "Tuned: ${"%.1f".format(r.tgTps)} tokens/s", 1f, lines.toList())
        } catch (e: kotlinx.coroutines.CancellationException) {
            guard.end()
            Engine.cancel(); tune.value = TaskState(false, "Tuning stopped", 0f, lines); throw e
        } catch (e: Exception) {
            guard.end()
            tune.value = TaskState(false, "Tuning failed: ${e.message}", 0f, lines)
            Engine.load(m.path, m.name, tuner.defaultConfig(m))
        }
        refreshLocal()
    }

    fun runBenchmark(m: LocalModel, limit: Int?) {
        taskJob?.cancel()
        taskJob = viewModelScope.launch {
            val lines = ArrayList<String>()
            bench.value = TaskState(true, "Starting benchmark", 0f)
            try {
                val s = benchmark.run(m, configFor(m), limit = limit) { done, total, last: QuestionResult? ->
                    last?.let {
                        lines += "${it.q.id}: write ${"%.1f".format(it.decodeTps)} t/s · read ${"%.0f".format(it.prefillTps)} t/s · first word ${"%.1f".format(it.ttftS)} s"
                    }
                    bench.value = TaskState(true, "Question $done of $total", done.toFloat() / total, lines.toList())
                }
                lastBench.value = s
                bench.value = TaskState(false, if (s.status == "ok") "Benchmark finished" else "Stopped: ${s.error}", 1f, lines)
            } catch (e: kotlinx.coroutines.CancellationException) {
                Engine.cancel(); bench.value = TaskState(false, "Benchmark stopped", 0f, lines); throw e
            } catch (e: Exception) {
                bench.value = TaskState(false, "Benchmark failed: ${e.message}", 0f, lines)
            }
            refreshLocal()
        }
    }

    /**
     * For MoE models: the same 4 questions with expert prediction/prefetch on, then off,
     * to measure what streaming smarter actually gains on this phone's storage.
     */
    fun runStreamingTest(m: LocalModel) {
        taskJob?.cancel()
        taskJob = viewModelScope.launch {
            val lines = ArrayList<String>()
            try {
                val out = ArrayList<BenchSummary>()
                for (on in listOf(true, false)) {
                    val label = if (on) "prefetch ON" else "prefetch OFF"
                    bench.value = TaskState(true, "Streaming test: $label", if (on) 0f else 0.5f, lines.toList())
                    val s = benchmark.run(m, configFor(m), maxTokens = 128, limit = 4, prefetch = on,
                        tag = if (on) "stream-on" else "stream-off") { done, total, _ ->
                        bench.value = TaskState(true, "Streaming test: $label, question $done of $total",
                            (if (on) 0f else 0.5f) + 0.5f * done / total, lines.toList())
                    }
                    out += s
                    lines += "$label: ${s.decodeMedian?.let { "%.2f".format(it) } ?: "-"} tokens/s · experts in RAM " +
                        "${s.expertRamHit?.let { (it * 100).toInt() } ?: "-"}% · predicted ${s.expertPredictionHit?.let { (it * 100).toInt() } ?: "-"}%"
                }
                Engine.setExpertPrefetch(true)
                val a = out[0].decodeMedian ?: 0.0
                val b = out[1].decodeMedian ?: 0.0
                val verdict = if (b > 0) "Prefetch speed-up: ×${"%.2f".format(a / b)}" else "Done"
                bench.value = TaskState(false, verdict, 1f, lines)
            } catch (e: kotlinx.coroutines.CancellationException) {
                Engine.cancel(); bench.value = TaskState(false, "Streaming test stopped", 0f, lines); throw e
            } catch (e: Exception) {
                bench.value = TaskState(false, "Streaming test failed: ${e.message}", 0f, lines)
            }
            refreshLocal()
        }
    }

    fun stopTask() { Engine.cancel(); taskJob?.cancel() }

    fun send(text: String) {
        if (text.isBlank() || generating.value) return
        speaker.stop()
        val history = messages.value + UiMsg("user", text.trim())
        messages.value = history + UiMsg("assistant", "")
        generating.value = true
        val id = currentChat.value ?: System.currentTimeMillis().toString().also { currentChat.value = it }
        genJob = viewModelScope.launch {
            val book = activeBook.value
            var sources: List<Hit>? = null
            var ragNote: String? = null
            val chat = if (book != null) {
                // Teacher mode: answer from the book. Search with the question (plus the previous
                // question, so follow-ups like "explain more" still find the right pages).
                val prevQ = history.dropLast(1).lastOrNull { it.role == "user" }?.text
                val query = if (prevQ != null && text.trim().split(' ').size < 6) "$prevQ ${text.trim()}" else text.trim()
                val (all, ms) = rag.retrieve(book, query)
                val nCtx = Engine.loaded.value?.config?.nCtx ?: 2048
                val prior = history.dropLast(1).takeLast(2).map { ChatMsg(it.role, it.text.take(600)) }
                val fixed = Engine.countTokens(Teacher.system(book.title) + prior.joinToString(" ") { it.content } + text) + 40
                val (hits, _) = Teacher.fit(all, nCtx, minOf(maxTokens, 400), fixed)
                sources = hits
                ragNote = "Searched the book in ${ms} ms · ${hits.size} passages used" +
                    (if (rag.specFor(book) == null && book.embedderId != null) " · keyword search (the search model for this book isn't available)" else "")
                Teacher.buildChat(book.title, hits, text.trim(), prior)
            } else {
                val memory = if (memoryOn) chatStore.memoryNote(excludeId = id) else null
                val sys = if (memory != null) systemPrompt + "\n\n" + memory else systemPrompt
                listOf(ChatMsg("system", sys)) + history.map { ChatMsg(it.role, it.text) }
            }
            Engine.expertStats(reset = true)
            val sb = StringBuilder()
            var lastPush = 0L
            var spoken = 0
            val speak = speakOn.value
            val st = Engine.chat(chat, GenOptions(maxTokens = maxTokens, thinking = thinking)) { piece ->
                sb.append(piece)
                if (speak) {
                    val clean = stripThinking(sb.toString())
                    if (clean.length > spoken && !clean.startsWith("<think>")) { speaker.feed(clean.substring(spoken)); spoken = clean.length }
                }
                val now = System.currentTimeMillis()
                if (now - lastPush > 80) {
                    lastPush = now
                    val shown = if (thinking) sb.toString() else stripThinking(sb.toString())
                    messages.value = history + UiMsg("assistant", shown, sources = sources)
                }
                genJob?.isActive != false
            }
            val final = if (thinking) sb.toString() else stripThinking(sb.toString())
            if (speak) {
                val clean = stripThinking(sb.toString())
                if (clean.length > spoken) speaker.feed(clean.substring(spoken))
                speaker.flush()
            }
            val ex = Engine.expertStats(reset = true)
            val moeNote = if (ex.optBoolean("moe")) "experts already in RAM ${(ex.optDouble("ram_hit") * 100).toInt()}% · " +
                "predicted ${(ex.optDouble("prediction_hit") * 100).toInt()}%" else null
            val note = listOfNotNull(ragNote, moeNote).joinToString(" · ").ifEmpty { null }
            messages.value = history + UiMsg("assistant", final.ifEmpty { st.error ?: "(no answer)" }, st, note, sources)
            generating.value = false
            saveChat(id)
        }
    }

    private fun saveChat(id: String) {
        val msgs = messages.value.filter { it.text.isNotBlank() }
        val first = msgs.firstOrNull { it.role == "user" } ?: return
        chatStore.save(Conversation(id, Conversation.titleFor(first.text), System.currentTimeMillis(),
            Engine.loaded.value?.name ?: "", msgs.map { SavedMsg(it.role, it.text) }))
        conversations.value = chatStore.all()
    }

    fun openChat(id: String) {
        if (generating.value) stopGenerating()
        speaker.stop()
        val c = chatStore.get(id) ?: return
        currentChat.value = c.id
        messages.value = c.messages.map { UiMsg(it.role, it.text) }
    }

    fun deleteChat(id: String) {
        chatStore.delete(id)
        conversations.value = chatStore.all()
        if (currentChat.value == id) newChat()
        viewModelScope.launch { Engine.clearCache() }
    }

    /** Delete every saved conversation and wipe the model's prompt cache. */
    fun deleteAllChats() {
        stopGenerating()
        chatStore.deleteAll()
        conversations.value = emptyList()
        newChat()
        viewModelScope.launch { Engine.clearCache() }
        message.value = "All conversations and the chat cache were deleted"
    }

    // ---- Library ----
    fun selectBook(b: BookInfo?) {
        if (activeBook.value?.id != b?.id) newChat()
        activeBook.value = b?.let { rag.library.load(it.id) }
        settings.edit().putString("active_book", b?.id).apply()
    }

    fun downloadEmbedder(spec: EmbedderSpec) {
        if (embedderDownload.value != null) return
        viewModelScope.launch {
            embedderDownload.value = 0f
            try { rag.download(spec) { embedderDownload.value = it } ; message.value = "${spec.name} is ready" }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { message.value = "Could not download ${spec.name}: ${e.message}" }
            embedderDownload.value = null
        }
    }

    /** Add a book: usable at once with keyword search; AI search is prepared in the background. */
    fun importBook(uri: Uri) {
        val spec = EmbedderSpec.byId(embedderId)
        bookJob?.cancel()
        bookJob = viewModelScope.launch {
            bookTask.value = TaskState(true, "Opening the book", 0f)
            try {
                val isPack = TextExtractName.isPack(ctx, uri)
                if (isPack) {
                    val info = withContext(Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)!!.use { rag.library.importPack(it) } }
                    books.value = rag.library.infos()
                    bookTask.value = TaskState(false, "Added \"${info.title}\" (ready-made pack)", 1f)
                } else {
                    val b = rag.import(uri) { p -> bookTask.value = TaskState(true, p.label, p.fraction) }
                    books.value = rag.library.infos()
                    bookTask.value = TaskState(false, "Added \"${b.title}\": ${b.pages} pages. You can ask questions now." +
                        (if (!spec.keywordsOnly) " AI search is being prepared in the background." else ""), 1f)
                    if (!spec.keywordsOnly) embedBook(b.id, spec)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                bookTask.value = TaskState(false, "Stopped", 0f); throw e
            } catch (e: Exception) {
                bookTask.value = TaskState(false, "Could not add the book: ${e.message}", 0f)
            } catch (e: OutOfMemoryError) {
                bookTask.value = TaskState(false, "The file is too big for this phone's memory", 0f)
            }
        }
    }

    /** Make (or finish) the AI search for a book. Runs one book at a time, in the background. */
    fun embedBook(id: String, spec: EmbedderSpec) {
        val queued = settings.getStringSet("embed_queue", emptySet())!!.toMutableSet()
        queued += "$id|${spec.id}"
        settings.edit().putStringSet("embed_queue", queued).apply()
        if (embedJob?.isActive == true) return
        embedJob = viewModelScope.launch {
            while (true) {
                val next = settings.getStringSet("embed_queue", emptySet())!!.firstOrNull() ?: break
                val (bid, sid) = next.split("|", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                val sp = EmbedderSpec.byId(sid)
                try {
                    embedding.value = embedding.value + (bid to (0 to 1))
                    val fin = rag.embed(bid, sp) { done, total -> embedding.value = embedding.value + (bid to (done to total)) }
                    if (fin != null) {
                        books.value = rag.library.infos()
                        if (activeBook.value?.id == bid) activeBook.value = rag.library.load(bid)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    embedding.value = embedding.value - bid; throw e
                } catch (e: Exception) {
                    message.value = "AI search for this book could not be prepared: ${e.message}. Keyword search still works."
                }
                embedding.value = embedding.value - bid
                val q = settings.getStringSet("embed_queue", emptySet())!!.toMutableSet().apply { remove(next) }
                settings.edit().putStringSet("embed_queue", q).apply()
            }
        }
    }

    fun stopEmbedding() {
        embedJob?.cancel(); Engine.cancel()
        settings.edit().remove("embed_queue").apply()
        embedding.value = emptyMap()
    }

    /** Books left half-done (app closed or phone restarted) carry on from where they stopped. */
    private fun resumeEmbedding() {
        books.value.filter { it.pending != null }.forEach { b ->
            val sid = if (b.pending!!.startsWith("self:")) EmbedderSpec.SELF else b.pending
            if (sid == EmbedderSpec.SELF) return@forEach  // needs that chat model loaded; user can restart it
            embedBook(b.id, EmbedderSpec.byId(sid))
        }
    }

    fun stopBookTask() { bookJob?.cancel() }

    fun deleteBook(b: BookInfo) {
        if (b.id in embedding.value) stopEmbedding()
        rag.delete(b.id)
        if (activeBook.value?.id == b.id) selectBook(null)
        books.value = rag.library.infos()
    }

    /** Share a ready book as a pack so other tablets don't have to prepare it again. */
    fun exportBook(b: BookInfo): java.io.File {
        val dir = java.io.File(ctx.cacheDir, "packs").apply { mkdirs() }
        val safe = b.title.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifEmpty { "book" }
        return rag.library.exportPack(b.id, java.io.File(dir, "$safe.adwenbook"))
    }

    fun runRagTest(spec: EmbedderSpec) {
        taskJob?.cancel()
        taskJob = viewModelScope.launch {
            ragRows.value = emptyList()
            ragTest.value = TaskState(true, "Starting", 0f)
            try {
                val sum = ragBench.run(spec) { label, p, row ->
                    if (row != null && ragRows.value.lastOrNull() !== row) ragRows.value = ragRows.value + row
                    ragTest.value = TaskState(true, label, p)
                }
                ragRuns.value = RagSummary.all(ctx)
                ragTest.value = TaskState(false, "Finished in ${"%.1f".format(sum.minutes)} min", 1f)
            } catch (e: kotlinx.coroutines.CancellationException) {
                ragTest.value = TaskState(false, "Stopped", 0f); throw e
            } catch (e: Exception) {
                ragTest.value = TaskState(false, "Test failed: ${e.message}", 0f)
            }
            results.value = ResultsDir.all(ctx)
        }
    }

    override fun onCleared() { speaker.shutdown(); listener.stop() }

    fun stopGenerating() { Engine.cancel(); speaker.stop() }

    fun newChat() { stopGenerating(); messages.value = emptyList(); currentChat.value = null }
}
