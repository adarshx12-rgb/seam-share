package dev.seamshare.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import dev.seamshare.R
import dev.seamshare.core.FileSink
import dev.seamshare.core.Inbox
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.PairDecision
import dev.seamshare.core.PairPrompter
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.SeamServer
import dev.seamshare.net.NearbyDevice
import dev.seamshare.onboarding.MainActivity
import dev.seamshare.ui.displayName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.Inet4Address

/**
 * Runs while SeamShare is on: the ongoing notification, the [SeamServer] on the Wi-Fi IPv4
 * address, [dev.seamshare.net.Discovery], and a multicast lock. Start it with [start]; the
 * notification's `Turn off` action sends [ACTION_TURN_OFF].
 */
class SeamService : Service() {
    private val graph by lazy { applicationContext.graph }

    /** Non-null while the work runs; it exists from the first start until [onDestroy]. */
    private var scope: CoroutineScope? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    // Touched only on [serial].
    private var server: SeamServer? = null
    private var serverKey: Pair<String, String>? = null
    private var serverPort = 0

    /** Read by the server on its own threads. */
    @Volatile private var visibleToNew = true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_TURN_OFF) {
            turnOff()
            return START_NOT_STICKY
        }
        // Every startForegroundService() must be answered with startForeground(), including a second one.
        if (!goForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (scope == null) startWork()
        return START_STICKY
    }

    override fun onDestroy() {
        wifiCallback?.let { connectivity().unregisterNetworkCallback(it) }
        wifiCallback = null
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
        scope?.let { s ->
            s.cancel()
            // Queued on [serial] behind any network change still being applied; deliberately not
            // tied to the cancelled scope. Stopping the server can block, so it stays off the main thread.
            CoroutineScope(serial).launch {
                graph.discovery.stop()
                server?.stop()
                server = null
                serverKey = null
            }
        }
        scope = null
        super.onDestroy()
    }

    private fun turnOff() {
        CoroutineScope(Dispatchers.IO).launch {
            graph.prefs.setEnabled(false)
            stopSelf()
        }
    }

    private fun goForeground(): Boolean =
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            true
        } catch (e: RuntimeException) { // ForegroundServiceStartNotAllowedException, SecurityException
            Log.w(TAG, "cannot run in the foreground", e)
            false
        }

    private fun startWork() {
        val s = CoroutineScope(SupervisorJob() + serial)
        scope = s
        multicastLock = getSystemService(WifiManager::class.java)
            .createMulticastLock("SeamShare").apply {
                setReferenceCounted(false)
                acquire()
            }
        val wifi = MutableStateFlow<WifiLink?>(null)
        wifiCallback = watchWifi(wifi)

        s.launch {
            graph.prefs.enabled.collect { on -> if (!on) stopSelf() }
        }
        s.launch {
            combine(wifi, graph.prefs.deviceName, graph.prefs.visibleToNew, ::Triple)
                .distinctUntilChanged()
                .collectLatest { (link, name, visible) -> applyNetwork(link, name, visible) }
        }
        s.launch(Dispatchers.IO) {
            graph.discovery.devices.collect(::renameKnown)
        }
    }

    /**
     * Brings the server and discovery in line with the current Wi-Fi link, name and visibility.
     * The server is rebuilt only when the address or the name changes; discovery always restarts.
     * Runs on [serial].
     */
    private fun applyNetwork(link: WifiLink?, name: String, visible: Boolean) {
        visibleToNew = visible
        val discovery = graph.discovery
        discovery.stop()
        val key = link?.let { it.ipv4 to name }
        if (key != serverKey) {
            server?.stop()
            server = null
            serverKey = null
        }
        if (link == null) return // no Wi-Fi: nothing to serve, nobody to see
        val self = PeerInfo(graph.prefs.deviceId, name)
        if (server == null) {
            val s = SeamServer(self, graph.trust, graph.once, graph.limiter, NoAnswerPrompter,
                LoggingInbox(cacheDir), { visibleToNew }, graph.clock)
            serverPort = try {
                s.start(link.ipv4)
            } catch (e: Exception) {
                Log.w(TAG, "server did not start", e)
                return
            }
            server = s
            serverKey = key
        }
        discovery.start(self, serverPort, visible)
    }

    /** Keeps trusted and blocked entries' names in step with what the devices now advertise. */
    private fun renameKnown(devices: List<NearbyDevice>) {
        for (d in devices) {
            val known = graph.trust.get(d.id) ?: continue
            if (known.name != d.name) graph.trust.rename(d.id, d.name)
        }
    }

    /** Publishes the connected Wi-Fi network's IPv4 address into [into]; null while there is none. */
    private fun watchWifi(into: MutableStateFlow<WifiLink?>): ConnectivityManager.NetworkCallback {
        val links = LinkedHashMap<Network, WifiLink?>()
        fun publish() {
            into.value = links.values.lastOrNull { it != null }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                synchronized(links) {
                    val v4 = linkProperties.linkAddresses.firstNotNullOfOrNull { it.address as? Inet4Address }
                    links[network] = v4?.hostAddress?.let { WifiLink(network, it) }
                    publish()
                }

            override fun onLost(network: Network) = synchronized(links) {
                links.remove(network)
                publish()
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) // a Wi-Fi without internet still counts
            .build()
        connectivity().registerNetworkCallback(request, callback)
        return callback
    }

    private fun connectivity() = getSystemService(ConnectivityManager::class.java)

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "SeamShare running", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val off = PendingIntent.getService(
            this, 1, Intent(this, SeamService::class.java).setAction(ACTION_TURN_OFF), PendingIntent.FLAG_IMMUTABLE,
        )
        val icon = Icon.createWithResource(this, R.drawable.ic_stat_seam)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentText("SeamShare is on")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(icon, "Turn off", off).build())
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                }
            }
            .build()
    }

    /** A connected Wi-Fi network and its IPv4 address. */
    private data class WifiLink(val network: Network, val ipv4: String)

    companion object {
        const val ACTION_TURN_OFF = "dev.seamshare.TURN_OFF"
        const val CHANNEL_ID = "seamshare_running"
        private const val NOTIFICATION_ID = 1
        private const val TAG = "SeamService"

        /**
         * One thread for starting and stopping the server and discovery, shared by every service
         * instance so a stopping instance's clean-up always runs before a new instance's start.
         */
        private val serial = Dispatchers.IO.limitedParallelism(1)

        fun start(context: Context) {
            context.startForegroundService(Intent(context, SeamService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SeamService::class.java))
        }
    }
}

/** TEMPORARY until Task 11 adds the pairing prompt: every request goes unanswered (the sender sees "no answer"). */
private object NoAnswerPrompter : PairPrompter {
    override suspend fun ask(from: PeerInfo): PairDecision? = null
}

/**
 * TEMPORARY until Task 8 adds the MediaStore inbox: logs what arrives and keeps nothing. Files
 * still follow the [FileSink] contract: written to a temp file in [cacheDir], deleted on abort,
 * and deleted after commit.
 */
private class LoggingInbox(private val cacheDir: File) : Inbox {
    override suspend fun text(from: PeerInfo, meta: ItemMeta, text: String) {
        Log.i(TAG, "${meta.kind} from ${displayName(from.name)}: ${text.length} chars")
    }

    override fun openFile(from: PeerInfo, meta: ItemMeta): FileSink {
        val file = File.createTempFile("incoming-", ".tmp", cacheDir) // IOException when storage is full
        val stream = try {
            FileOutputStream(file)
        } catch (e: java.io.IOException) {
            file.delete()
            throw e
        }
        return object : FileSink {
            override val out: OutputStream = stream

            override fun commit(): String {
                try {
                    stream.close()
                    Log.i(TAG, "${meta.kind} from ${displayName(from.name)}: ${file.length()} bytes (discarded)")
                    return file.toURI().toString()
                } finally {
                    file.delete()
                }
            }

            override fun abort() {
                try {
                    stream.close()
                } finally {
                    file.delete()
                }
            }
        }
    }

    override fun failed(from: PeerInfo, meta: ItemMeta) {
        Log.i(TAG, "${meta.kind} from ${displayName(from.name)} failed")
    }

    private companion object {
        const val TAG = "SeamInbox"
    }
}
