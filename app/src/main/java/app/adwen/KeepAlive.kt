package app.adwen

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The app's state (loaded model, chats, running jobs) lives as long as the process,
 * not the screen, so leaving and coming back doesn't start over.
 */
class LocAiApp : Application(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
    override fun onCreate() { super.onCreate(); KeepAlive.init(this) }
}

/**
 * Keeps LocAi running while you use other apps: a foreground service with a
 * notification (Android requires one) while a model is loaded or a job runs.
 * Without it Android closes the app in the background to free memory, and the
 * model, chat and any book being read would have to start again.
 */
object KeepAlive {
    data class Job(val label: String, val progress: Float?)

    val jobs = MutableStateFlow<Map<String, Job>>(emptyMap())
    /** Name of the loaded model while "keep the model ready" is on. */
    val model = MutableStateFlow<String?>(null)
    /** Called when the notification's "Unload" button is pressed. */
    var onUnload: (() -> Unit)? = null

    private lateinit var app: Context
    private var running = false

    fun init(context: Context) { app = context.applicationContext }

    fun start(id: String, label: String, progress: Float? = null) {
        jobs.value = jobs.value + (id to Job(label, progress)); ensure()
    }

    fun done(id: String) {
        if (id in jobs.value) { jobs.value = jobs.value - id; ensure() }
    }

    fun setModel(name: String?) { model.value = name; ensure() }

    private fun ensure() {
        if (!::app.isInitialized) return
        val want = jobs.value.isNotEmpty() || model.value != null
        if (want && !running) {
            try {
                val i = Intent(app, KeepAliveService::class.java)
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i) else app.startService(i)
                running = true
            } catch (_: Exception) { /* not allowed right now (app in background); try next time */ }
        }
        if (!want && running) { app.stopService(Intent(app, KeepAliveService::class.java)); running = false }
    }

    internal fun stopped() { running = false }
}

class KeepAliveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_UNLOAD) { KeepAlive.onUnload?.invoke(); return START_NOT_STICKY }
        startForegroundCompat(build("LocAi", "Ready", null))
        if (watcher == null) watcher = scope.launch {
            combine(KeepAlive.jobs, KeepAlive.model) { j, m -> j to m }.collect { (jobs, model) ->
                if (jobs.isEmpty() && model == null) { stopSelf(); return@collect }
                // keep the CPU awake only while something is actually working
                if (jobs.isNotEmpty()) acquireWake() else releaseWake()
                val first = jobs.values.firstOrNull()
                val title = first?.label ?: "$model is ready"
                val text = when {
                    jobs.size > 1 -> "${jobs.size} tasks running"
                    first != null -> "Working… you can use other apps"
                    else -> "Kept in memory so it answers straight away"
                }
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(ID, build(title, text, first?.progress))
            }
        }
        return START_NOT_STICKY
    }

    private fun acquireWake() {
        if (wake?.isHeld == true) return
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "locai:work").apply { acquire(3 * 60 * 60 * 1000L) }
    }

    private fun releaseWake() { wake?.let { if (it.isHeld) it.release() }; wake = null }

    override fun onDestroy() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        releaseWake()
        KeepAlive.stopped()
        super.onDestroy()
    }

    private fun build(title: String, text: String, progress: Float?): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Running in the background", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        b.setContentTitle(title).setContentText(text).setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
        if (progress != null) b.setProgress(1000, (progress * 1000).toInt().coerceIn(0, 1000), false)
        if (KeepAlive.jobs.value.isEmpty()) {
            val unload = PendingIntent.getService(this, 2, Intent(this, KeepAliveService::class.java).setAction(ACTION_UNLOAD),
                PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, "Unload model", unload).build())
        }
        return b.build()
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID, n)
    }

    companion object {
        private const val CHANNEL = "work"
        private const val ID = 2
        const val ACTION_UNLOAD = "app.adwen.UNLOAD"
    }
}
