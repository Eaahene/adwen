package app.adwen.rag

import app.adwen.engine.ChatMsg
import app.adwen.engine.Engine

/** Ways to turn text into vectors for book search. */
data class EmbedderSpec(
    val id: String, val name: String, val url: String?, val fileName: String?, val sizeMb: Int,
    val queryPrefix: String, val docPrefix: String, val notes: String,
) {
    val usesChatModel get() = id == SELF
    val keywordsOnly get() = id == KEYWORDS

    companion object {
        const val SELF = "self"
        const val KEYWORDS = "keywords"
        val BGE_SMALL = EmbedderSpec(
            "bge-small-en-v1.5", "BGE small (English)",
            "https://huggingface.co/ggml-org/bge-small-en-v1.5-Q8_0-GGUF/resolve/main/bge-small-en-v1.5-q8_0.gguf",
            "bge-small-en-v1.5-q8_0.gguf", 37,
            "Represent this sentence for searching relevant passages: ", "",
            "A dedicated search model (33M parameters). Fast and accurate for English textbooks. Recommended.")
        val CHAT_MODEL = EmbedderSpec(SELF, "The chat model itself", null, null, 0, "", "",
            "No extra download. Chat models are not trained for search, so results are usually worse. Useful to compare.")
        val KEYWORDS_ONLY = EmbedderSpec(KEYWORDS, "Keywords only", null, null, 0, "", "",
            "No AI search, just matching words (BM25). Instant to build; misses questions worded differently from the book.")
        val ALL = listOf(BGE_SMALL, CHAT_MODEL, KEYWORDS_ONLY)
        fun byId(id: String?) = ALL.firstOrNull { it.id == id } ?: KEYWORDS_ONLY
    }
}

data class Retrieval(val hits: List<Hit>, val usedTokens: Int, val budgetTokens: Int, val retrievalMs: Long)

/** Builds the "teacher" prompt from book passages, sized to fit the model's context. */
object Teacher {
    fun system(bookTitle: String) = """
        You are a kind, patient Senior High School teacher in Ghana. A student is studying the book "$bookTitle".
        Teach ONLY from the book passages you are given.
        - Explain in simple, clear English that a 15-year-old understands. Use short sentences and explain any hard word.
        - Go step by step. You may use one short everyday example to make an idea clear.
        - Use only facts from the passages. Do not add facts from elsewhere.
        - If the passages do not answer the question, say "My book does not cover that." and suggest a related topic the book does cover.
        - After a fact, show where it comes from, like (p. 12).
        - End with one short question to check the student understood.
    """.trimIndent()

    fun passages(hits: List<Hit>): String = hits.withIndex().joinToString("\n\n") { (i, h) ->
        val head = buildString {
            append("[${i + 1}] (p. ${h.chunk.page}")
            if (h.chunk.heading.isNotBlank()) append(", ${h.chunk.heading}")
            append(")")
        }
        "$head\n${h.chunk.text}"
    }

    fun userMessage(bookTitle: String, hits: List<Hit>, question: String) =
        "Passages from \"$bookTitle\":\n\n${passages(hits)}\n\nStudent's question: $question"

    /**
     * Pick passages in rank order until the prompt budget is used:
     * context − answer room − instructions − question − a safety margin, and at most [maxPassageTokens].
     */
    suspend fun fit(hits: List<Hit>, nCtx: Int, answerTokens: Int, fixedTokens: Int,
                    maxPassageTokens: Int = 900): Pair<List<Hit>, Int> {
        // Phones read prompts slowly (often 30–150 tokens/s), so also cap the passages
        // to keep the wait for the first word reasonable.
        val budget = minOf(nCtx - answerTokens - fixedTokens - 48, maxPassageTokens)
        val out = ArrayList<Hit>(); var used = 0
        for (h in hits) {
            val t = Engine.countTokens(h.chunk.text) + 16
            if (used + t > budget) { if (out.isEmpty() && budget > 64) { out += h; used += t }; break }
            out += h; used += t
        }
        return out to maxOf(0, budget)
    }

    fun buildChat(bookTitle: String, hits: List<Hit>, question: String, history: List<ChatMsg>): List<ChatMsg> =
        listOf(ChatMsg("system", system(bookTitle))) + history + ChatMsg("user", userMessage(bookTitle, hits, question))
}

/** Rough checks of an answer against the passages it was given. */
object Grounding {
    private val REFUSAL = Regex("(does not|doesn't|did not|didn't) (cover|say|mention|explain|talk)|not (in|covered in|mentioned in) (the|my) book|no information", RegexOption.IGNORE_CASE)

    fun refused(answer: String) = REFUSAL.containsMatchIn(answer)

    fun citesPage(answer: String) = Regex("\\(p+\\.\\s*\\d+").containsMatchIn(answer)

    /** Share of the answer's factual sentences whose key words mostly appear in the passages (0..1). */
    fun supported(answer: String, hits: List<Hit>): Double? {
        val source = hits.flatMap { Words.terms(it.chunk.heading + " " + it.chunk.text) }.toSet()
        val sents = answer.replace(Regex("\\(p+\\.[^)]*\\)"), " ")
            .split(Regex("(?<=[.!?])\\s+|\\n+")).map { it.trim() }
            .filter { it.length > 20 && !it.endsWith("?") && !REFUSAL.containsMatchIn(it) }
        if (sents.isEmpty()) return null
        val ok = sents.count { s ->
            val t = Words.terms(s).filter { it.length > 3 }.toSet()
            t.isEmpty() || t.count { it in source }.toDouble() / t.size >= 0.6
        }
        return ok.toDouble() / sents.size
    }

    /** Share of the expected key words that appear in the answer (0..1). */
    fun keywordRecall(answer: String, keywords: List<String>): Double? {
        if (keywords.isEmpty()) return null
        val a = Words.terms(answer).toSet()
        return keywords.count { k -> Words.terms(k).all { it in a } }.toDouble() / keywords.size
    }
}
