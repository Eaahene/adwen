package app.adwen.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale

/**
 * Reads answers aloud with the phone's own text-to-speech engine (works offline once the
 * voice is installed). Text can be fed while the model is still writing: whole sentences are
 * spoken as soon as they are complete.
 */
class Speaker(context: Context) {
    val speaking = MutableStateFlow(false)
    val ready = MutableStateFlow(false)
    private var pending = StringBuilder()
    private var seq = 0
    private val queued = java.util.concurrent.atomic.AtomicInteger(0)
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
            val r = tts.setLanguage(Locale.getDefault())
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) tts.setLanguage(Locale.UK)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) { speaking.value = true }
                override fun onDone(id: String?) { if (queued.decrementAndGet() <= 0) { queued.set(0); speaking.value = false } }
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) { onDone(id) }
                override fun onStop(id: String?, interrupted: Boolean) { queued.set(0); speaking.value = false }
            })
            ready.value = true
        }
    }

    /** Add newly generated text; speaks every finished sentence. */
    @Synchronized
    fun feed(piece: String) {
        pending.append(piece)
        while (true) {
            val i = sentenceEnd(pending) ?: break
            say(pending.substring(0, i + 1))
            pending.delete(0, i + 1)
        }
    }

    /** The answer is complete: speak whatever is left. */
    @Synchronized
    fun flush() { if (pending.isNotBlank()) say(pending.toString()); pending.clear() }

    /** Speak a whole text from the start (replay button). */
    fun speakAll(text: String) { stop(); feed(text); flush() }

    @Synchronized
    fun stop() {
        pending.clear()
        if (ready.value) tts.stop()
        queued.set(0)
        speaking.value = false
    }

    fun shutdown() { stop(); tts.shutdown() }

    private fun say(raw: String) {
        val t = clean(raw)
        if (t.isBlank() || !ready.value) return
        queued.incrementAndGet()
        tts.speak(t, TextToSpeech.QUEUE_ADD, null, "a${seq++}")
    }

    private fun sentenceEnd(sb: CharSequence): Int? {
        for (i in sb.indices) {
            val c = sb[i]
            if (c == '\n' && i > 0) return i
            if ((c == '.' || c == '!' || c == '?' || c == ':' || c == ';') && i + 1 < sb.length && sb[i + 1].isWhitespace()) {
                // don't split "3.5" or "e.g."-style short tokens
                if (c == '.' && i > 0 && sb[i - 1].isDigit()) continue
                return i
            }
        }
        return null
    }

    companion object {
        /** Remove markdown and <think> so it isn't read out. */
        fun clean(s: String): String = s
            .replace(Regex("<think>[\\s\\S]*?(</think>|$)"), " ")
            .replace(Regex("[*#`_>|]+"), " ")
            .replace(Regex("^\\s*[-•]\\s+", RegexOption.MULTILINE), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}

/** Speech-to-text. Prefers the phone's offline recogniser; falls back to the normal one. */
class Listener(private val context: Context) {
    val listening = MutableStateFlow(false)
    val level = MutableStateFlow(0f)
    private var rec: SpeechRecognizer? = null

    fun available(): Boolean = SpeechRecognizer.isRecognitionAvailable(context) ||
        (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context))

    /** onPartial gets live text, onFinal the end result (or null + an error message). */
    fun start(onPartial: (String) -> Unit, onFinal: (String?, String?) -> Unit, standard: Boolean = false) {
        stop()
        val onDevice = !standard && Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        val r = if (onDevice)
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        else SpeechRecognizer.createSpeechRecognizer(context)
        rec = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { listening.value = true }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) { level.value = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { listening.value = false }
            override fun onError(error: Int) {
                listening.value = false
                val userError = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                    error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS || error == SpeechRecognizer.ERROR_CLIENT
                // The on-device recogniser may lack this language: retry with the phone's normal one.
                if (onDevice && !userError && SpeechRecognizer.isRecognitionAvailable(context)) {
                    start(onPartial, onFinal, standard = true); return
                }
                onFinal(null, errorText(error))
            }
            override fun onResults(results: Bundle?) {
                listening.value = false
                onFinal(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull(), null)
            }
            override fun onPartialResults(partial: Bundle?) {
                partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(onPartial)
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        listening.value = true
        r.startListening(intent)
    }

    fun stop() {
        rec?.let { try { it.cancel(); it.destroy() } catch (_: Exception) {} }
        rec = null
        listening.value = false
    }

    private fun errorText(e: Int) = when (e) {
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch that. Tap the mic and try again."
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
            "Voice typing needs the offline speech pack. Install it in Settings › Google › Voice › Offline speech recognition."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow microphone access to use voice input."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Voice input is busy. Try again in a moment."
        else -> "Voice input failed (code $e)."
    }
}
