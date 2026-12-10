package app.adwen.chats

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class SavedMsg(val role: String, val text: String)

data class Conversation(val id: String, val title: String, val updated: Long, val model: String,
                        val messages: List<SavedMsg>) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title).put("updated", updated).put("model", model)
        .put("messages", JSONArray().apply { messages.forEach { put(JSONObject().put("role", it.role).put("text", it.text)) } })

    companion object {
        fun parse(o: JSONObject): Conversation {
            val a = o.optJSONArray("messages") ?: JSONArray()
            return Conversation(o.getString("id"), o.optString("title"), o.optLong("updated"), o.optString("model"),
                (0 until a.length()).map { a.getJSONObject(it).let { m -> SavedMsg(m.getString("role"), m.getString("text")) } })
        }
        fun titleFor(firstQuestion: String): String =
            firstQuestion.trim().replace(Regex("\\s+"), " ").let { if (it.length > 60) it.take(57) + "…" else it }
    }
}

/** Conversations saved as small JSON files in the app's private storage (never leaves the phone). */
class ChatStore(context: Context) {
    private val dir = File(context.filesDir, "chats").apply { mkdirs() }

    fun all(): List<Conversation> = (dir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray())
        .mapNotNull { f -> try { Conversation.parse(JSONObject(f.readText())) } catch (_: Exception) { null } }
        .sortedByDescending { it.updated }

    fun get(id: String): Conversation? = File(dir, "$id.json").takeIf { it.exists() }
        ?.let { try { Conversation.parse(JSONObject(it.readText())) } catch (_: Exception) { null } }

    fun save(c: Conversation) {
        val tmp = File(dir, "${c.id}.json.tmp")
        tmp.writeText(c.toJson().toString())
        tmp.renameTo(File(dir, "${c.id}.json"))
    }

    fun delete(id: String) { File(dir, "$id.json").delete() }

    fun deleteAll() { dir.listFiles()?.forEach { it.delete() } }

    /**
     * A short summary of earlier conversations for the model's instructions, so it "remembers"
     * what the student asked before. Kept small because phone models have short context.
     */
    fun memoryNote(excludeId: String?, maxChars: Int = 700): String? {
        val past = all().filter { it.id != excludeId && it.messages.isNotEmpty() }.take(6)
        if (past.isEmpty()) return null
        val sb = StringBuilder("Earlier conversations with this user (most recent first):\n")
        for (c in past) {
            val q = c.messages.firstOrNull { it.role == "user" }?.text?.replace(Regex("\\s+"), " ")?.take(120) ?: continue
            val a = c.messages.firstOrNull { it.role == "assistant" }?.text
                ?.replace(Regex("<think>[\\s\\S]*?</think>"), "")?.replace(Regex("\\s+"), " ")?.trim()?.take(140)
            val line = "- They asked: \"$q\"" + (a?.let { " You answered: \"$it…\"" } ?: "") + "\n"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
        }
        sb.append("Use this only if it helps with the new question.")
        return sb.toString()
    }
}
