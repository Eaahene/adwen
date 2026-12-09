package app.adwen.server

import app.adwen.engine.ChatMsg
import app.adwen.engine.Engine
import app.adwen.engine.GenOptions
import app.adwen.engine.stripThinking
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.Executors

/**
 * A tiny OpenAI-compatible HTTP server (no extra libraries, to keep the APK light).
 *
 *   GET  /health, /v1/models
 *   POST /v1/chat/completions   (stream true/false)
 *   POST /v1/completions        (prompt -> single user message)
 *
 * Requests queue up for the one model (phones can only run one at a time).
 */
class ApiServer(private val port: Int, private val lan: Boolean, private val apiKey: String?,
                private val log: (String) -> Unit) {
    private var socket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4)
    @Volatile var requests = 0; private set

    fun start() {
        val bind = if (lan) InetAddress.getByName("0.0.0.0") else InetAddress.getByName("127.0.0.1")
        val ss = ServerSocket(port, 16, bind)
        socket = ss
        Thread({
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (_: SocketException) { break }
                pool.execute { handle(s) }
            }
        }, "adwen-http").start()
    }

    fun stop() {
        try { socket?.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }

    private class Req(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

    private fun readLine(inp: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = inp.read()
            if (c < 0) return if (b.size() == 0) null else b.toString("UTF-8")
            if (c == '\n'.code) return b.toString("UTF-8").trimEnd('\r')
            b.write(c)
            if (b.size() > 16384) return null
        }
    }

    private fun parse(inp: InputStream): Req? {
        val first = readLine(inp) ?: return null
        val parts = first.split(" ")
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        while (true) {
            val l = readLine(inp) ?: break
            if (l.isEmpty()) break
            val i = l.indexOf(':')
            if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len > 8 shl 20) return null
        val body = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = inp.read(body, off, len - off)
            if (n < 0) break
            off += n
        }
        return Req(parts[0].uppercase(), parts[1].substringBefore('?'), headers, body)
    }

    private fun send(out: OutputStream, code: Int, json: JSONObject) {
        val body = json.toString().toByteArray()
        val status = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"; 503 -> "Service Unavailable"; else -> "Error" }
        out.write(("HTTP/1.1 $code $status\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(body)
        out.flush()
    }

    private fun err(out: OutputStream, code: Int, msg: String) =
        send(out, code, JSONObject().put("error", JSONObject().put("message", msg).put("type", "invalid_request_error")))

    private fun handle(s: Socket) {
        s.use { sock ->
            sock.soTimeout = 30_000
            val inp = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            val req = try { parse(inp) } catch (_: Exception) { null } ?: return
            requests++
            if (req.method == "OPTIONS") {
                out.write(("HTTP/1.1 204 No Content\r\nAccess-Control-Allow-Origin: *\r\n" +
                    "Access-Control-Allow-Headers: *\r\nAccess-Control-Allow-Methods: GET, POST, OPTIONS\r\nConnection: close\r\n\r\n").toByteArray())
                return
            }
            if (!apiKey.isNullOrEmpty() && req.path != "/health") {
                val auth = req.headers["authorization"] ?: ""
                if (auth != "Bearer $apiKey") return err(out, 401, "Missing or wrong API key")
            }
            try {
                when {
                    req.method == "GET" && (req.path == "/health" || req.path == "/") -> send(out, 200,
                        JSONObject().put("status", if (Engine.loaded.value != null) "ok" else "no_model")
                            .put("model", Engine.loaded.value?.name))
                    req.method == "GET" && req.path == "/v1/models" -> {
                        val data = JSONArray()
                        Engine.loaded.value?.let {
                            data.put(JSONObject().put("id", it.name).put("object", "model").put("owned_by", "local"))
                        }
                        send(out, 200, JSONObject().put("object", "list").put("data", data))
                    }
                    req.method == "POST" && req.path == "/v1/chat/completions" -> chat(out, JSONObject(String(req.body)), false)
                    req.method == "POST" && req.path == "/v1/completions" -> chat(out, JSONObject(String(req.body)), true)
                    else -> err(out, 404, "Unknown endpoint ${req.path}")
                }
            } catch (e: Exception) {
                try { err(out, 400, e.message ?: "bad request") } catch (_: Exception) {}
            }
        }
    }

    private fun contentText(c: Any?): String = when (c) {
        is String -> c
        is JSONArray -> (0 until c.length()).mapNotNull { c.optJSONObject(it)?.optString("text") }.joinToString("\n")
        else -> ""
    }

    private fun chat(out: OutputStream, body: JSONObject, legacy: Boolean) {
        val model = Engine.loaded.value ?: return err(out, 503, "No model loaded. Open the Adwen app and load a model.")
        val msgs = if (legacy) listOf(ChatMsg("user", body.optString("prompt")))
        else {
            val arr = body.optJSONArray("messages") ?: return err(out, 400, "messages is required")
            (0 until arr.length()).map { arr.getJSONObject(it) }.map { ChatMsg(it.optString("role", "user"), contentText(it.opt("content"))) }
        }
        val thinking = body.optJSONObject("chat_template_kwargs")?.optBoolean("enable_thinking", false)
            ?: body.optString("reasoning_effort").let { it.isNotEmpty() && it != "none" }
        val opts = GenOptions(
            maxTokens = body.optInt("max_completion_tokens", body.optInt("max_tokens", 512)).coerceIn(1, 4096),
            temperature = body.optDouble("temperature", 0.7).toFloat(),
            topP = body.optDouble("top_p", 0.95).toFloat(),
            topK = body.optInt("top_k", 40),
            seed = body.optInt("seed", -1), thinking = thinking,
        )
        val stream = body.optBoolean("stream", false)
        val id = (if (legacy) "cmpl-" else "chatcmpl-") + UUID.randomUUID().toString().take(12)
        val created = System.currentTimeMillis() / 1000
        log("${if (stream) "stream" else "request"} ${msgs.size} messages")

        if (!stream) {
            val text = StringBuilder()
            val st = runBlocking { Engine.chat(msgs, opts) { text.append(it); true } }
            val answer = if (thinking) text.toString() else stripThinking(text.toString())
            val finish = if (st.finish == "length") "length" else "stop"
            val choice = if (legacy) JSONObject().put("index", 0).put("text", answer).put("finish_reason", finish)
            else JSONObject().put("index", 0).put("finish_reason", finish)
                .put("message", JSONObject().put("role", "assistant").put("content", answer))
            send(out, 200, JSONObject().put("id", id).put("object", if (legacy) "text_completion" else "chat.completion")
                .put("created", created).put("model", model.name).put("choices", JSONArray().put(choice))
                .put("usage", JSONObject().put("prompt_tokens", st.promptTokens).put("completion_tokens", st.genTokens)
                    .put("total_tokens", st.promptTokens + st.genTokens))
                .put("timings", JSONObject().put("prompt_n", st.prefillTokens).put("prompt_ms", st.prefillMs)
                    .put("prompt_per_second", st.prefillTps).put("predicted_n", st.genTokens)
                    .put("predicted_ms", st.decodeMs).put("predicted_per_second", st.decodeTps)))
            return
        }

        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\n" +
            "Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").toByteArray())
        out.flush()
        fun event(o: JSONObject) { out.write("data: $o\n\n".toByteArray()); out.flush() }
        fun chunk(delta: JSONObject, finish: String?) = JSONObject().put("id", id)
            .put("object", if (legacy) "text_completion" else "chat.completion.chunk").put("created", created)
            .put("model", model.name).put("choices", JSONArray().put(
                (if (legacy) JSONObject().put("text", delta.optString("content")) else JSONObject().put("delta", delta))
                    .put("index", 0).put("finish_reason", finish ?: JSONObject.NULL)))

        var clientGone = false
        if (!legacy) try { event(chunk(JSONObject().put("role", "assistant").put("content", ""), null)) } catch (_: Exception) { clientGone = true }
        // Hide <think> blocks while streaming unless thinking was asked for.
        var inThink = false
        val buf = StringBuilder()
        val st = runBlocking {
            Engine.chat(msgs, opts) tok@{ piece ->
                if (clientGone) return@tok false
                var emit = piece
                if (!thinking) {
                    buf.append(piece)
                    val s = buf.toString()
                    emit = ""
                    if (inThink) {
                        val e = s.indexOf("</think>")
                        if (e >= 0) { inThink = false; buf.setLength(0); buf.append(s.substring(e + 8).trimStart()) }
                        else return@tok true
                    }
                    val s2 = buf.toString()
                    val o = s2.indexOf("<think>")
                    if (o >= 0) { emit = s2.substring(0, o); inThink = true; buf.setLength(0); buf.append(s2.substring(o + 7)) }
                    else if (s2.endsWith("<") || s2.endsWith("<t") || s2.endsWith("<th") || s2.endsWith("<thi") ||
                        s2.endsWith("<thin") || s2.endsWith("<think")) {
                        val k = s2.lastIndexOf('<'); emit = s2.substring(0, k); buf.setLength(0); buf.append(s2.substring(k))
                    } else { emit = s2; buf.setLength(0) }
                }
                if (emit.isEmpty()) return@tok true
                try { event(chunk(JSONObject().put("content", emit), null)); true } catch (_: Exception) { clientGone = true; false }
            }
        }
        if (clientGone) return
        try {
            if (!inThink && buf.isNotEmpty()) event(chunk(JSONObject().put("content", buf.toString()), null))
            event(chunk(JSONObject(), if (st.finish == "length") "length" else "stop"))
            out.write("data: [DONE]\n\n".toByteArray())
            out.flush()
        } catch (_: Exception) {}
    }
}
