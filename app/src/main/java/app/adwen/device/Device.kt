package app.adwen.device

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class CpuCore(val id: Int, val maxMhz: Int)

data class Battery(val percent: Int?, val tempC: Double?, val charging: Boolean, val currentUa: Long?)

/**
 * Device readings, ported from bench.py. Every reading fails quietly:
 * many are blocked on some phones and tablets.
 */
object Device {
    private fun read(path: String): String? = try { File(path).readText().trim() } catch (_: Exception) { null }

    fun meminfoMb(): Map<String, Int> {
        val out = HashMap<String, Int>()
        read("/proc/meminfo")?.lines()?.forEach { line ->
            val k = line.substringBefore(":")
            line.substringAfter(":").trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull()?.let {
                out[k] = (it / 1024).toInt()
            }
        }
        return out
    }

    /** RAM the system can give us right now without swapping (MB). */
    fun freeRamMb(context: Context): Int {
        meminfoMb()["MemAvailable"]?.let { return it }
        val mi = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        return (mi.availMem / 1_048_576).toInt()
    }

    fun totalRamMb(context: Context): Int {
        val mi = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        return (mi.totalMem / 1_048_576).toInt()
    }

    fun cores(): List<CpuCore> {
        val n = Runtime.getRuntime().availableProcessors().coerceAtLeast(
            File("/sys/devices/system/cpu").listFiles()?.count { it.name.matches(Regex("cpu\\d+")) } ?: 0
        )
        return (0 until n).map { i ->
            val f = read("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")?.toIntOrNull() ?: 0
            CpuCore(i, f / 1000)
        }
    }

    /** Cores in the fastest cluster (e.g. the 2 Cortex-A75 on a Helio G80/MT6769). */
    fun bigCores(): List<Int> {
        val c = cores()
        val max = c.maxOfOrNull { it.maxMhz } ?: 0
        if (max == 0) return emptyList()
        return c.filter { it.maxMhz == max }.map { it.id }
    }

    /** Fast + middle clusters: every core except the slowest cluster, when there are 3 clusters. */
    fun fastCores(): List<Int> {
        val c = cores()
        val speeds = c.map { it.maxMhz }.filter { it > 0 }.distinct().sorted()
        if (speeds.size < 3) return bigCores()
        return c.filter { it.maxMhz > speeds.first() }.map { it.id }
    }

    fun clusterSummary(): String {
        val c = cores()
        if (c.all { it.maxMhz == 0 }) return "${c.size} cores"
        return c.groupBy { it.maxMhz }.entries.sortedByDescending { it.key }
            .joinToString(" + ") { "${it.value.size}× ${it.key} MHz" }
    }

    fun cpuCurMhz(): List<Int> = cores().map {
        (read("/sys/devices/system/cpu/cpu${it.id}/cpufreq/scaling_cur_freq")?.toIntOrNull() ?: 0) / 1000
    }

    fun battery(context: Context): Battery {
        val i: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val temp = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val plugged = (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val cur = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).takeIf { it != Long.MIN_VALUE && it != 0L }
        return Battery(
            if (level >= 0 && scale > 0) level * 100 / scale else null,
            if (temp != Int.MIN_VALUE) temp / 10.0 else null, plugged, cur,
        )
    }

    /** Hottest readable thermal zone in °C, or null when the phone hides them. */
    fun maxThermalC(): Double? {
        val vals = File("/sys/class/thermal").listFiles()?.filter { it.name.startsWith("thermal_zone") }
            ?.mapNotNull { read("${it.path}/temp")?.toDoubleOrNull() }
            ?.map { if (it > 1000) it / 1000 else it }?.filter { it > 0 && it < 150 } ?: emptyList()
        return vals.maxOrNull()
    }

    /** Android's own heat level: 0 none … 6 shutdown. */
    fun thermalStatus(context: Context): Int? =
        if (Build.VERSION.SDK_INT >= 29) (context.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus else null

    /** This app's memory: current RSS, peak RSS (VmHWM) and swapped-out MB. */
    fun processMem(): Map<String, Int> {
        val out = HashMap<String, Int>()
        read("/proc/self/status")?.lines()?.forEach { line ->
            for ((key, name) in listOf("VmHWM" to "peak_rss_mb", "VmRSS" to "rss_mb", "VmSwap" to "swap_mb")) {
                if (line.startsWith(key)) line.split(Regex("\\s+")).getOrNull(1)?.toLongOrNull()?.let { out[name] = (it / 1024).toInt() }
            }
        }
        return out
    }

    /** Pages read back from storage. Climbing fast while answering = model doesn't fit in RAM. */
    fun majorFaults(): Long? = try {
        read("/proc/self/stat")!!.substringAfterLast(")").trim().split(" ")[9].toLong()
    } catch (_: Exception) { null }

    fun socName(): String {
        val parts = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            if (Build.SOC_MANUFACTURER != Build.UNKNOWN) parts += Build.SOC_MANUFACTURER
            if (Build.SOC_MODEL != Build.UNKNOWN) parts += Build.SOC_MODEL
        }
        if (parts.isEmpty()) parts += Build.HARDWARE
        return parts.joinToString(" ")
    }

    fun cpuParts(): String = (read("/proc/cpuinfo") ?: "").lines().filter { it.startsWith("CPU part") }
        .map { it.substringAfter(":").trim() }.toSortedSet().joinToString(",")

    /** CPU feature flags from /proc/cpuinfo (e.g. asimddp = dot product, i8mm). */
    fun cpuFeatures(): Set<String> = (read("/proc/cpuinfo") ?: "").lines()
        .filter { it.startsWith("Features") }.flatMap { it.substringAfter(":").trim().split(" ") }.toSet()

    /**
     * Quantisation that runs fastest on this chip. On ARM CPUs with dot-product
     * (most phones since 2018) llama.cpp repacks Q4_0 weights into interleaved
     * blocks with dedicated kernels, which is usually clearly faster than Q4_K_M.
     */
    fun preferredQuant(): String {
        val f = cpuFeatures()
        return if ("asimddp" in f || "i8mm" in f) "Q4_0" else "Q4_K_M"
    }

    /** Short id so a tuned config is only reused on the same kind of device. */
    fun fingerprint(): String = "${Build.MANUFACTURER}|${Build.MODEL}|${clusterSummary()}"

    fun info(context: Context): JSONObject {
        val m = meminfoMb()
        val b = battery(context)
        return JSONObject()
            .put("app", "adwen").put("bench_version", 2)
            .put("ro.product.manufacturer", Build.MANUFACTURER).put("ro.product.model", Build.MODEL)
            .put("ro.build.version.release", Build.VERSION.RELEASE).put("sdk_int", Build.VERSION.SDK_INT)
            .put("soc", socName()).put("ro.hardware", Build.HARDWARE)
            .put("abi", Build.SUPPORTED_ABIS.firstOrNull())
            .put("cpu_count", cores().size).put("cpu_parts", cpuParts())
            .put("cpu_max_mhz", JSONArray(cores().map { it.maxMhz }))
            .put("cpu_clusters", clusterSummary())
            .put("MemTotal_mb", m["MemTotal"] ?: totalRamMb(context))
            .put("MemAvailable_mb", m["MemAvailable"] ?: freeRamMb(context))
            .put("SwapTotal_mb", m["SwapTotal"]).put("SwapFree_mb", m["SwapFree"])
            .put("battery_pct", b.percent).put("battery_temp_c", b.tempC).put("charging", b.charging)
    }
}
