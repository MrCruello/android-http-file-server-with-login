package fileserver.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import fileserver.ClientLimit
import fileserver.FileServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.net.BindException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors

sealed interface ServerState {
    data object Stopped : ServerState
    data object Starting : ServerState
    data class Running(val port: Int, val limit: ClientLimit = ClientLimit.None) : ServerState
    data class Failed(val message: String) : ServerState
}

/** Keeps the server alive while the app is closed and the screen is off. */
class ServerService : Service() {
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock
    private val main = Handler(Looper.getMainLooper())

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = refreshNotification()
        override fun onLost(network: Network) = refreshNotification()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("WakelockTimeout") // held for as long as the user wants the server to run
    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(CHANNEL, "Server status", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fileserver:server").apply { acquire() }
        @Suppress("DEPRECATION") // the replacement only works while the screen is on
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "fileserver:server").apply { acquire() }
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            ServiceCompat.startForeground(this, NOTIFICATION, notification(), type)
        } catch (e: IllegalStateException) {
            // Android 12+ can refuse this when it restarts the service by itself in the background.
            Log.w("FileServer", "Not allowed to run in the foreground", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val context = applicationContext
        worker.execute {
            applySettings(context)
            refreshNotification()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        main.removeCallbacksAndMessages(null)
        destroyed = true
        worker.execute {
            server?.stop()
            server = null
            mutableState.value = ServerState.Stopped
        }
        wifiLock.release()
        wakeLock.release()
        super.onDestroy()
    }

    private var destroyed = false

    private fun refreshNotification() {
        main.post {
            if (!destroyed) getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
        }
    }

    private fun notification(): Notification {
        val (title, text) = when (val s = state.value) {
            is ServerState.Running -> "File server is running" to when (s.limit) {
                ClientLimit.None -> LocalAddresses.list().firstOrNull()?.let { "http://$it:${s.port}" } ?: "Not connected to a network"
                ClientLimit.ThisDevice -> "Only for this device: http://${ClientLimit.LOOPBACK}:${s.port}"
                is ClientLimit.Proxy -> "Only for the reverse proxy at ${s.limit.address}"
            }
            is ServerState.Failed -> "File server could not start" to s.message
            else -> "File server is starting" to ""
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ServerService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_server)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val CHANNEL = "server"
        private const val NOTIFICATION = 1
        const val ACTION_STOP = "fileserver.app.STOP"

        private val mutableState = MutableStateFlow<ServerState>(ServerState.Stopped)
        val state: StateFlow<ServerState> = mutableState.asStateFlow()

        // Shared by all instances of the service, so a stop has freed the port before the next start.
        private val worker = Executors.newSingleThreadExecutor()
        private var server: FileServer? = null // only touched by worker
        private var serverPort = 0
        private var serverLimit: ClientLimit = ClientLimit.None

        fun start(context: Context) {
            context.startForegroundService(Intent(context, ServerService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ServerService::class.java))
        }

        /** Applies changed settings if the server is meant to be running. */
        fun settingsChanged(context: Context) {
            if (state.value == ServerState.Stopped) return
            if (SettingsStore.get(context).settings.value.users.isEmpty()) stop(context) else start(context)
        }

        private fun applySettings(context: Context) {
            val settings = SettingsStore.get(context).settings.value
            val running = server
            if (running != null && serverPort == settings.port && serverLimit == settings.limit) {
                running.setUsers(settings.users)
                return
            }
            running?.stop()
            server = null
            mutableState.value = ServerState.Starting
            val new = FileServer(
                settings.port, settings.users, limit = settings.limit, onFileCreated = { showInGallery(context, it) },
            )
            try {
                new.start()
                server = new
                serverPort = settings.port
                serverLimit = settings.limit
                mutableState.value = ServerState.Running(settings.port, settings.limit)
            } catch (e: IOException) {
                Log.w("FileServer", "Cannot listen on port ${settings.port}", e)
                mutableState.value = ServerState.Failed(
                    if (e is BindException) "Port ${settings.port} is used by another app. Choose a different port."
                    else "Port ${settings.port} cannot be opened: ${e.message}",
                )
            }
        }

        /** Android 11+ notices new files by itself. */
        private fun showInGallery(context: Context, file: File) {
            if (Build.VERSION.SDK_INT < 30 && file.isFile) {
                MediaScannerConnection.scanFile(context, arrayOf(file.path), null, null)
            }
        }
    }
}

object LocalAddresses {
    /** IPv4 addresses other devices can use, Wi-Fi first. Mobile data is left out: carriers block it. */
    fun list(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && MOBILE.none(it.name::startsWith) }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
            .filter { it is Inet4Address && !it.isLinkLocalAddress }
            .mapNotNull { it.hostAddress }
    } catch (_: IOException) {
        emptyList()
    }

    private val MOBILE = listOf("rmnet", "ccmni", "pdp", "clat", "v4-rmnet", "dummy")
}
