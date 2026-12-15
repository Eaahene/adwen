package app.adwen.models

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class MoeInfo(val layers: Int, val experts: Int, val topK: Int, val expertMb: Double, val denseMb: Int) {
    /** Expert weights read for one token (MB). */
    val activeExpertMb get() = layers * topK * expertMb
    /** All expert weights (MB). */
    val totalExpertMb get() = layers * experts * expertMb
}

data class Variant(val quant: String, val url: String, val sizeMb: Int) {
    val fileName get() = url.substringAfterLast('/').substringBefore('?')
}

data class CatalogModel(
    val id: String, val name: String, val family: String, val params: String, val quant: String,
    val sizeMb: Int, val kvKbPerToken: Int, val url: String, val license: String,
    val thinking: Boolean, val recommended: Boolean, val notes: String,
    val variants: List<Variant> = emptyList(), val moe: MoeInfo? = null,
    /** Context window the model was trained for, in tokens (0 = unknown). */
    val ctxTrain: Int = 0,
) {
    val fileName get() = url.substringAfterLast('/').substringBefore('?')
    fun hasFile(name: String) = name == fileName || variants.any { it.fileName == name }

    companion object {
        /** Picks the variant (quantisation) that runs best on this CPU: see Device.preferredQuant. */
        fun parse(o: JSONObject, preferredQuant: String = "Q4_K_M"): CatalogModel {
            val vs = o.optJSONArray("variants")?.let { a ->
                (0 until a.length()).map { a.getJSONObject(it) }.map { Variant(it.getString("quant"), it.getString("url"), it.optInt("size_mb")) }
            } ?: emptyList()
            val pick = vs.firstOrNull { it.quant == preferredQuant } ?: vs.firstOrNull()
            val moe = o.optJSONObject("moe")?.let {
                MoeInfo(it.getInt("layers"), it.getInt("experts"), it.getInt("top_k"), it.getDouble("expert_mb"), it.getInt("dense_mb"))
            }
            return CatalogModel(
                o.getString("id"), o.getString("name"), o.optString("family"), o.optString("params"),
                pick?.quant ?: o.optString("quant"), pick?.sizeMb ?: o.optInt("size_mb"), o.optInt("kv_kb_per_token", 64),
                pick?.url ?: o.getString("url"), o.optString("license"), o.optBoolean("thinking"),
                o.optBoolean("recommended"), o.optString("notes"), vs, moe,
                ctxTrain = o.optInt("ctx")
            )
        }
    }
}

data class LocalModel(val file: File, val catalog: CatalogModel?) {
    val name get() = catalog?.name ?: file.nameWithoutExtension
    val sizeMb get() = (file.length() / 1_000_000).toInt()
    val path: String get() = file.absolutePath
    val isMoe get() = catalog?.moe != null
}

/**
 * Free RAM a model needs. Dense models need all their weights in RAM. MoE
 * models only need the shared weights, the KV cache and an expert cache big
 * enough for a couple of tokens: the rest streams from storage (Magnitude's
 * tiering, with RAM as the fast tier and flash as the slow one).
 */
fun ramNeededMb(c: CatalogModel?, fileMb: Int, nCtx: Int): Int {
    val kv = c?.kvKbPerToken ?: 64
    val moe = c?.moe ?: return ramNeededMb(fileMb, nCtx, kv)
    val floor = moe.denseMb + (2 * moe.activeExpertMb).toInt()
    return minOf(fileMb, floor) + (nCtx.toLong() * kv / 1024).toInt() + RAM_HEADROOM_MB
}

/** Free RAM needed to run a model: weights + KV cache + compute buffers + app. Same idea as bench.py. */
fun ramNeededMb(fileMb: Int, nCtx: Int, kvKbPerToken: Int = 64): Int =
    fileMb + (nCtx.toLong() * kvKbPerToken / 1024).toInt() + RAM_HEADROOM_MB

const val RAM_HEADROOM_MB = 250

/**
 * Models on the device, the catalog of models to download, and downloads.
 * Files live in the app's own folder (Android/data/app.adwen/files/models),
 * so no storage permission is needed and uninstalling removes them.
 */
class ModelStore(private val context: Context) {
    val dir: File = (context.getExternalFilesDir("models") ?: File(context.filesDir, "models")).apply { mkdirs() }
    private val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    private val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    private val cacheFile = File(context.filesDir, "catalog.json")

    var catalog: List<CatalogModel> = loadCatalog()
        private set

    private fun loadCatalog(): List<CatalogModel> {
        val text = cacheFile.takeIf { it.exists() }?.readText()
            ?: context.assets.open("catalog.json").bufferedReader().readText()
        return try { parseCatalog(text) } catch (_: Exception) {
            parseCatalog(context.assets.open("catalog.json").bufferedReader().readText())
        }
    }

    private fun parseCatalog(text: String): List<CatalogModel> {
        val arr = JSONObject(text).getJSONArray("models")
        val q = app.adwen.device.Device.preferredQuant()
        return (0 until arr.length()).map { CatalogModel.parse(arr.getJSONObject(it), q) }
    }

    /** Fetch the newest catalog from the website. Fails quietly when offline. */
    suspend fun refreshCatalog(url: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 5000; c.readTimeout = 5000
            val text = c.inputStream.bufferedReader().readText()
            val parsed = parseCatalog(text)
            if (parsed.isNotEmpty()) { cacheFile.writeText(text); catalog = parsed; true } else false
        } catch (_: Exception) { false }
    }

    fun local(): List<LocalModel> = (dir.listFiles() ?: emptyArray())
        .filter { it.name.endsWith(".gguf", true) && it.length() > 0 }
        .sortedBy { it.length() }
        .map { f -> LocalModel(f, catalog.firstOrNull { it.hasFile(f.name) }) }

    fun delete(m: LocalModel) { m.file.delete() }

    // ---- downloads -------------------------------------------------------

    data class Progress(val id: Long, val modelFile: String, val doneBytes: Long, val totalBytes: Long,
                        val status: Int, val reason: Int)

    fun startDownload(url: String, fileName: String, title: String, wifiOnly: Boolean): Long {
        val part = "$fileName.part"
        File(dir, part).delete()
        val req = DownloadManager.Request(Uri.parse(url))
            .setTitle(title)
            .setDescription("LocAi model download")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setDestinationInExternalFilesDir(context, "models", part)
            .setAllowedOverMetered(!wifiOnly)
            .setAllowedOverRoaming(false)
        val id = dm.enqueue(req)
        prefs.edit().putString(id.toString(), fileName).apply()
        return id
    }

    /** Progress of every download we started. Finished ones are moved into place. */
    fun pollDownloads(): List<Progress> {
        val ids = prefs.all.keys.mapNotNull { it.toLongOrNull() }
        if (ids.isEmpty()) return emptyList()
        val out = ArrayList<Progress>()
        val seen = HashSet<Long>()
        dm.query(DownloadManager.Query().setFilterById(*ids.toLongArray()))?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID))
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                val name = prefs.getString(id.toString(), null) ?: continue
                seen += id
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    val part = File(dir, "$name.part")
                    if (part.exists()) part.renameTo(File(dir, name))
                    forget(id)
                } else if (status == DownloadManager.STATUS_FAILED) {
                    File(dir, "$name.part").delete()
                    forget(id)
                }
                out += Progress(id, name, done, total, status, reason)
            }
        }
        ids.filter { it !in seen }.forEach { forget(it) }  // cleared by the system
        return out
    }

    fun cancelDownload(id: Long) {
        val name = prefs.getString(id.toString(), null)
        dm.remove(id)
        name?.let { File(dir, "$it.part").delete() }
        forget(id)
    }

    private fun forget(id: Long) = prefs.edit().remove(id.toString()).apply()

    /** Copy a .gguf the user picked (Files app, SD card, Bluetooth...) into the models folder. */
    suspend fun importFile(uri: Uri, onProgress: (Long, Long) -> Unit): File? = withContext(Dispatchers.IO) {
        val cr = context.contentResolver
        var name = "imported.gguf"
        var size = -1L
        cr.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it) }
            }
        }
        if (!name.endsWith(".gguf", true)) name += ".gguf"
        val tmp = File(dir, "$name.part")
        try {
            cr.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(1 shl 20)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        onProgress(done, size)
                    }
                }
            } ?: return@withContext null
            val dest = File(dir, name)
            tmp.renameTo(dest)
            dest
        } catch (e: Exception) {
            tmp.delete()
            null
        }
    }

    fun freeStorageMb(): Long = dir.usableSpace / 1_000_000

    companion object {
        fun reasonText(reason: Int): String = when (reason) {
            DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "waiting for internet"
            DownloadManager.PAUSED_QUEUED_FOR_WIFI -> "waiting for Wi-Fi"
            DownloadManager.PAUSED_WAITING_TO_RETRY -> "retrying"
            DownloadManager.ERROR_INSUFFICIENT_SPACE -> "not enough storage"
            DownloadManager.ERROR_HTTP_DATA_ERROR, DownloadManager.ERROR_CANNOT_RESUME -> "connection lost"
            else -> ""
        }
    }
}


/** "32K", "128K", "8K" */
fun ctxLabel(tokens: Int): String = when {
    tokens <= 0 -> "?"
    tokens >= 1024 -> "${tokens / 1024}K"
    else -> tokens.toString()
}

/**
 * Longest context this phone can hold right now: free RAM after the weights and a safety margin,
 * divided by the memory each token needs, capped by what the model was trained for.
 */
fun maxCtxOnDevice(c: CatalogModel?, fileMb: Int, freeMb: Int, kvKbPerToken: Int): Int {
    val weights = ramNeededMb(c, fileMb, 0)
    val spareMb = freeMb - weights
    if (spareMb <= 0 || kvKbPerToken <= 0) return 0
    val tokens = (spareMb * 1024L / kvKbPerToken).toInt()
    val cap = c?.ctxTrain?.takeIf { it > 0 } ?: 32768
    val steps = listOf(512, 1024, 2048, 4096, 8192, 16384, 32768, 65536, 131072, 262144)
    return steps.lastOrNull { it <= tokens && it <= cap } ?: 0
}
