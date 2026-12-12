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
import dev.seamshare.core.PairDecision
import dev.seamshare.core.PairPrompter
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.PeerStatus
import dev.seamshare.core.SeamServer
import dev.seamshare.inbox.ArrivalNotifier
import dev.seamshare.net.NearbyDevice
import dev.seamshare.onboarding.MainActivity
import dev.seamshare.overlay.ArrivalOverlay
import dev.seamshare.overlay.OrbController
import dev.seamshare.overlay.deliverArrival
import dev.seamshare.overlay.PairPromptOverlay
import dev.seamshare.overlay.orbDimmed
import dev.seamshare.stage.OutgoingCache
import dev.seamshare.stage.StageActivity
import dev.seamshare.tools.ToolRunner
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

    /**
     * Asks the user about pairing requests; used by the server on its own threads. Created on first
     * use; after [onDestroy] every request gets no answer, without a prompt.
     */
    private val prompter = object : PairPrompter {
        private var created: PairPromptOverlay? = null
        private var destroyed = false

        override suspend fun ask(from: PeerInfo): PairDecision? = take()?.ask(from)

        @Synchronized
        private fun take(): PairPromptOverlay? =
            if (destroyed) null else created ?: PairPromptOverlay(applicationContext).also { created = it }

        /** Closes the prompter if there is one; one taken just before is closed too, so its ask returns null. */
        fun close() {
            val p = synchronized(this) {
                destroyed = true
                created
            }
            p?.close()
        }
    }

    /** The floating orb; touched only on the main thread. */
    private var orb: OrbController? = null

    /** Shows arrivals while the phone is in use; touched only on the main thread. */
    private var arrivalOverlay: ArrivalOverlay? = null

    // Touched only on [serial].
    private var server: SeamServer? = null
    private var serverKey: Pair<String, String>? = null
    private var serverPort = 0
    private var boundNetwork: Network? = null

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
        if (!graph.stageShown.value) orb?.show() // every start checks the overlay permission again
        return START_STICKY
    }

    override fun onDestroy() {
        orb?.hide()
        orb = null
        arrivalOverlay?.dismiss()
        arrivalOverlay = null
        prompter.close() // an open request is removed and goes unanswered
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
                bindProcessTo(null)
            }
        }
        scope = null
        super.onDestroy()
    }

    private fun turnOff() {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                graph.prefs.setEnabled(false)
            } catch (e: Exception) { // storage failed: stop anyway, as asked; it may start again at boot
                Log.w(TAG, "cannot save that SeamShare is off", e)
            }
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
        // A failure nobody expected stops the service cleanly instead of crashing: with START_STICKY
        // a crash would restart it straight into the same failure.
        val failed = CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "stopping after an unexpected failure", e)
            stopSelf()
        }
        val s = CoroutineScope(SupervisorJob() + serial + failed)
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
        s.launch(Dispatchers.IO) {
            // Discovery keeps trusted phones first when there are too many to follow.
            val discovery = graph.discovery
            graph.trust.observe()
                .retryWhen { e, _ ->
                    Log.w(TAG, "cannot follow trusted phones for discovery; retrying", e)
                    delay(ORB_RETRY_MS)
                    true
                }
                .collect { peers -> discovery.trustedIds = peers.filter { it.status == PeerStatus.TRUSTED }.mapTo(HashSet()) { it.id } }
        }
        s.launch(Dispatchers.IO) { graph.inbox.deleteStalePending() }
        val notifier = ArrivalNotifier(this)
        val overlay = ArrivalOverlay(this)
        arrivalOverlay = overlay
        s.launch(Dispatchers.IO) {
            // In use: the arrival overlay; away, or if the overlay cannot show: a notification.
            graph.inbox.arrivals.collect { (item, copied) ->
                deliverArrival(notifier::phoneIsAway, { withContext(Dispatchers.Main) { overlay.show(item, copied) } }) { notifier.show(item, copied) }
            }
        }
        s.launch(Dispatchers.IO) { OutgoingCache.sweep(this@SeamService) } // copies left by an earlier process
        s.launch(Dispatchers.IO) { ToolRunner(this@SeamService).clearOld() } // tool results untouched for a day
        val orb = OrbController(this, graph.prefs, ::openStage)
        this.orb = orb
        s.launch(Dispatchers.Main) {
            graph.stageShown.collect { shown -> if (shown) orb.hide() else orb.show() }
        }
        s.launch(Dispatchers.Main) {
            val nearby = withContext(Dispatchers.IO) { graph.discovery.devices } // first use reads the id from disk
            combine(nearby, graph.trust.observe(), ::orbDimmed)
                .distinctUntilChanged()
                .flowOn(Dispatchers.Default)
                .retryWhen { e, _ -> // the orb keeps its state meanwhile, then follows again
                    Log.w(ORB_TAG, "cannot follow nearby devices for the orb; retrying", e)
                    delay(ORB_RETRY_MS)
                    true
                }
                .collect { dimmed -> orb.setDimmed(dimmed) }
        }
    }

    /**
     * The orb was tapped. A plain startActivity from this service is allowed from the background
     * because the user granted SYSTEM_ALERT_WINDOW (and the orb is a visible window); the
     * PendingIntent opt-ins of Android 14+ do not apply to it.
     */
    private fun openStage() {
        try {
            startActivity(StageActivity.intent(this))
        } catch (e: RuntimeException) { // ActivityNotFoundException, SecurityException
            Log.w(TAG, "cannot open the Stage", e)
        }
    }

    /**
     * Brings the server and discovery in line with the current Wi-Fi link, name and visibility.
     * The server is rebuilt only when the address or the name changes; discovery always restarts.
     * A server that does not start is retried with back-off until it does or the inputs change
     * (collectLatest cancels this then). Runs on [serial].
     */
    private suspend fun applyNetwork(link: WifiLink?, name: String, visible: Boolean) {
        visibleToNew = visible
        val discovery = graph.discovery
        bindProcessTo(link?.network)
        val key = link?.let { it.ipv4 to name }
        if (key != serverKey) {
            server?.stop()
            server = null
            serverKey = null
        }
        if (link == null) { // no Wi-Fi: nothing to serve, nobody to see
            discovery.stop()
            return
        }
        val self = PeerInfo(graph.prefs.deviceId, name)
        var failures = 0
        while (server == null) {
            val s = SeamServer(self, graph.trust, graph.once, graph.limiter, prompter,
                graph.inbox, { visibleToNew }, graph.clock)
            try {
                serverPort = s.start(link.ipv4)
                server = s
                serverKey = key
            } catch (e: Exception) {
                val wait = SERVER_RETRY_MS[minOf(failures++, SERVER_RETRY_MS.lastIndex)]
                Log.w(TAG, "server did not start; trying again in ${wait / 1000} s", e)
                discovery.stop() // nothing to advertise meanwhile
                delay(wait)
            }
        }
        discovery.start(self, serverPort, visible, link.network)
    }

    /**
     * Sends this process's new sockets over the Wi-Fi network (null: the default network again),
     * so connections to other phones never go out over mobile data when the Wi-Fi has no
     * internet. The app talks only to phones on the Wi-Fi. Runs on [serial].
     */
    private fun bindProcessTo(network: Network?) {
        if (network == boundNetwork) return
        if (!connectivity().bindProcessToNetwork(network)) Log.w(TAG, "cannot bind to the Wi-Fi network")
        boundNetwork = network
    }

    /** Keeps trusted and blocked entries' names in step with what the devices now advertise. */
    private fun renameKnown(devices: List<NearbyDevice>) {
        try {
            for (d in devices) {
                val known = graph.trust.get(d.id) ?: continue
                if (known.name != d.name) graph.trust.rename(d.id, d.name)
            }
        } catch (e: Exception) { // the database failed: try again with the next list
            Log.w(TAG, "cannot update known names", e)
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

        /** The orb's own tag, so `adb logcat -s SeamShare` shows why the orb looks wrong. */
        private const val ORB_TAG = "SeamShare"

        /** Wait before following nearby devices for the orb again after a failure. */
        private const val ORB_RETRY_MS = 5_000L

        /** Waits between attempts to start the server: 2 s, 5 s, 15 s, then every 60 s. */
        private val SERVER_RETRY_MS = longArrayOf(2_000, 5_000, 15_000, 60_000)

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
