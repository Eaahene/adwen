package app.adwen.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import app.adwen.MainActivity
import app.adwen.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

data class ServerState(val running: Boolean = false, val port: Int = 8080, val lan: Boolean = false,
                       val urls: List<String> = emptyList(), val error: String? = null,
                       val log: List<String> = emptyList())

/** Keeps the local API server alive in the background (with a notification, as Android requires). */
class ServerService : Service() {
    private var server: ApiServer? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        val port = intent?.getIntExtra("port", 8080) ?: 8080
        val lan = intent?.getBooleanExtra("lan", false) ?: false
        val key = intent?.getStringExtra("key")
        startForegroundCompat(port)
        server?.stop()
        try {
            server = ApiServer(port, lan, key) { line -> addLog(line) }.also { it.start() }
            val urls = if (lan) lanAddresses().map { "http://$it:$port/v1" } + "http://127.0.0.1:$port/v1"
                       else listOf("http://127.0.0.1:$port/v1")
            _state.value = ServerState(true, port, lan, urls, null, _state.value.log)
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "adwen:server").apply { acquire(12 * 60 * 60 * 1000L) }
            if (lan) {
                @Suppress("DEPRECATION")
                wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "adwen:server").apply { acquire() }
            }
            addLog("Server started on port $port${if (lan) " (Wi-Fi)" else ""}")
        } catch (e: Exception) {
            _state.value = ServerState(false, port, lan, emptyList(), e.message ?: "Could not start server")
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        wake?.let { if (it.isHeld) it.release() }
        wifi?.let { if (it.isHeld) it.release() }
        _state.value = _state.value.copy(running = false, urls = emptyList())
        super.onDestroy()
    }

    private fun startForegroundCompat(port: Int) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Local API server", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ServerService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = b.setContentTitle("Adwen server running")
            .setContentText("OpenAI-compatible API on port $port")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
    }

    companion object {
        private const val CHANNEL = "server"
        const val ACTION_STOP = "app.adwen.STOP_SERVER"
        private val _state = MutableStateFlow(ServerState())
        val state: StateFlow<ServerState> = _state

        private fun addLog(line: String) {
            val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            _state.value = _state.value.copy(log = (_state.value.log + "$t  $line").takeLast(50))
        }

        fun start(context: Context, port: Int, lan: Boolean, key: String?) {
            val i = Intent(context, ServerService::class.java).putExtra("port", port).putExtra("lan", lan).putExtra("key", key)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }

        fun stop(context: Context) { context.stopService(Intent(context, ServerService::class.java)) }

        fun lanAddresses(): List<String> = try {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().map { it.hostAddress ?: "" }
                .filter { it.isNotEmpty() }
        } catch (_: Exception) { emptyList() }
    }
}
