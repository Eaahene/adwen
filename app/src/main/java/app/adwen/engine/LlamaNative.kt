package app.adwen.engine

/** Raw JNI bindings to engine.cpp. Use [Engine] instead of calling these directly. */
object LlamaNative {
    init {
        System.loadLibrary("adwen")
    }

    fun interface TokenCallback {
        /** Return false to stop generating. */
        fun onToken(piece: String): Boolean
    }

    @JvmStatic external fun init(nativeLibDir: String)
    @JvmStatic external fun systemInfo(): String
    @JvmStatic external fun loadModel(path: String, mmap: Boolean, repack: Boolean): Boolean
    @JvmStatic external fun modelInfo(): String
    @JvmStatic external fun createContext(nCtx: Int, nBatch: Int, threads: Int, cpus: String, poll: Int): Boolean
    @JvmStatic external fun embedLoad(path: String, threads: Int): Boolean
    @JvmStatic external fun embedUnload()
    @JvmStatic external fun embedDim(): Int
    @JvmStatic external fun embed(text: String): FloatArray?
    @JvmStatic external fun embedBatch(texts: Array<String>): FloatArray?
    @JvmStatic external fun countTokens(text: String): Int
    @JvmStatic external fun setCrashFile(path: String)
    @JvmStatic external fun setPhase(phase: String)
    @JvmStatic external fun setThreads(threads: Int, cpus: String, poll: Int): Boolean
    @JvmStatic external fun cancel()
    @JvmStatic external fun lastError(): String
    @JvmStatic external fun unload()
    @JvmStatic external fun clearCache()
    @JvmStatic external fun bench(pp: Int, tg: Int, reps: Int): String
    @JvmStatic external fun setExpertPrefetch(on: Boolean)
    @JvmStatic external fun expertStats(reset: Boolean): String
    @JvmStatic external fun memBandwidth(mb: Int, threads: Int): Double
    @JvmStatic external fun storageBench(dir: String, mb: Int): String
    @JvmStatic external fun chat(
        roles: Array<String>, contents: Array<String>, maxTokens: Int,
        temp: Float, topP: Float, topK: Int, seed: Int, thinking: Boolean,
        callback: TokenCallback?,
    ): String
}
