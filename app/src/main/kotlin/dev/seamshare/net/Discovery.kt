package dev.seamshare.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import dev.seamshare.core.Endpoint
import dev.seamshare.core.PeerInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Another SeamShare phone seen on the network. [visible] is its "Visible to new devices" switch. */
data class NearbyDevice(val id: String, val name: String, val endpoint: Endpoint, val visible: Boolean)

/**
 * Advertises this phone and browses for others over mDNS (`_seamshare._tcp`, Android NSD).
 * A phone that drops off the Wi-Fi cannot say goodbye and mDNS records live for minutes, so each
 * found device is also probed (a TCP connect to its server) every [PROBE_PERIOD_MS]; after
 * [MAX_MISSES] failures in a row it is left out of [devices] until it answers again.
 * Thread-safe; NSD callbacks may arrive on any thread.
 */
class Discovery(context: Context, private val selfId: String) {
    private val app = context.applicationContext
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)

    private val _devices = MutableStateFlow<List<NearbyDevice>>(emptyList())

    /** Never contains [selfId]; an id appears once (latest resolution wins). Empty while stopped. */
    val devices: StateFlow<List<NearbyDevice>> = _devices.asStateFlow()

    /** The running advertise-and-browse session, if any. Guarded by `this`. */
    private var session: Session? = null

    /**
     * Registers and browses `_seamshare._tcp` with TXT `id`, `name`, `v=1`, `vis=1|0`. Replaces a
     * session already running, so calling it again re-advertises with the new values.
     */
    @Synchronized
    fun start(self: PeerInfo, port: Int, visible: Boolean) {
        session?.end()
        _devices.value = emptyList()
        session = Session(advertisement(self, port, visible)).also { it.begin() }
    }

    /** Stops advertising and browsing and empties [devices]. Does nothing when already stopped. */
    @Synchronized
    fun stop() {
        session?.end()
        session = null
        _devices.value = emptyList()
    }

    private fun advertisement(self: PeerInfo, port: Int, visible: Boolean) = NsdServiceInfo().apply {
        serviceName = selfId.take(MAX_INSTANCE_NAME)
        serviceType = SERVICE_TYPE
        this.port = port
        setAttribute(TXT_ID, selfId)
        setAttribute(TXT_NAME, txtName(self.name))
        setAttribute(TXT_VERSION, PROTOCOL_VERSION)
        setAttribute(TXT_VISIBLE, if (visible) "1" else "0")
    }

    /** IPv4 prefixes of the Wi-Fi network, when Wi-Fi is the active network. */
    private fun wifiPrefixes(): List<Ipv4Prefix> {
        val net = connectivity.activeNetwork ?: return emptyList()
        val caps = connectivity.getNetworkCapabilities(net) ?: return emptyList()
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return emptyList()
        val links = connectivity.getLinkProperties(net)?.linkAddresses ?: return emptyList()
        return links.mapNotNull { la -> (la.address as? Inet4Address)?.let { Ipv4Prefix(it, la.prefixLength) } }
    }

    /** One registration plus one browse, with its own listeners so stale callbacks can be told apart. */
    private inner class Session(private val advert: NsdServiceInfo) {
        private var active = true
        private var seq = 0L

        /** Resolved services by service instance name, with the sequence number of their resolution. */
        private val resolved = HashMap<String, Pair<Long, NearbyDevice>>()

        /** API 34+: one info callback per service instance name. */
        private val infoCallbacks = HashMap<String, NsdManager.ServiceInfoCallback>()

        /** API 29–33: services waiting to be resolved; NSD resolves one at a time there. */
        private val queue = ArrayDeque<NsdServiceInfo>()
        private var resolving = false

        /** Consecutive failed probes per service instance name. */
        private val misses = HashMap<String, Int>()
        private val prober = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "SeamDiscoveryProbe").apply { isDaemon = true }
        }

        private val registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "register failed: $errorCode")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }

        private val browse = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "discovery failed: $errorCode")
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) = found(info)
            override fun onServiceLost(info: NsdServiceInfo) = lost(info.serviceName)
        }

        fun begin() {
            try {
                nsd.registerService(advert, NsdManager.PROTOCOL_DNS_SD, registration)
                nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, browse)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "NSD refused to start", e)
            }
            prober.scheduleWithFixedDelay(::probeAll, PROBE_PERIOD_MS, PROBE_PERIOD_MS, TimeUnit.MILLISECONDS)
        }

        /** Called with the [Discovery] lock held. */
        fun end() {
            active = false
            prober.shutdownNow()
            misses.clear()
            quietly { nsd.unregisterService(registration) }
            quietly { nsd.stopServiceDiscovery(browse) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                infoCallbacks.values.forEach { cb -> quietly { nsd.unregisterServiceInfoCallback(cb) } }
            }
            infoCallbacks.clear()
            queue.clear()
            resolved.clear()
        }

        private fun found(info: NsdServiceInfo) {
            synchronized(this@Discovery) {
                if (!active) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    watch(info)
                } else {
                    queue.removeAll { it.serviceName == info.serviceName }
                    queue.addLast(info)
                    resolveNext()
                }
            }
        }

        private fun lost(name: String) {
            synchronized(this@Discovery) {
                if (!active) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    infoCallbacks.remove(name)?.let { cb -> quietly { nsd.unregisterServiceInfoCallback(cb) } }
                }
                queue.removeAll { it.serviceName == name }
                misses.remove(name)
                if (resolved.remove(name) != null) publish()
            }
        }

        /** API 34+: follow the service; NSD reports every host, port or TXT change and its loss. */
        private fun watch(info: NsdServiceInfo) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
            val name = info.serviceName
            if (name in infoCallbacks) return
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    Log.w(TAG, "info callback failed: $errorCode")
                    synchronized(this@Discovery) { if (infoCallbacks[name] === this) infoCallbacks.remove(name) }
                }
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) =
                    resolvedAs(name, serviceInfo.hostAddresses, serviceInfo)
                override fun onServiceLost() = lost(name)
                override fun onServiceInfoCallbackUnregistered() {}
            }
            try {
                nsd.registerServiceInfoCallback(info, app.mainExecutor, cb)
                infoCallbacks[name] = cb
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "info callback refused", e)
            }
        }

        /** API 29–33: resolve queued services one at a time. Called with the lock held. */
        @Suppress("DEPRECATION") // resolveService and getHost are the only way below API 34
        private fun resolveNext() {
            if (resolving || !active) return
            val info = queue.removeFirstOrNull() ?: return
            resolving = true
            val listener = object : NsdManager.ResolveListener {
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    resolvedAs(info.serviceName, listOfNotNull(serviceInfo.host), serviceInfo)
                    synchronized(this@Discovery) { resolving = false; resolveNext() }
                }

                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    synchronized(this@Discovery) { resolving = false; resolveNext() }
                }
            }
            try {
                nsd.resolveService(info, listener)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "resolve refused", e)
                resolving = false
            }
        }

        private fun resolvedAs(name: String, addresses: List<InetAddress>, info: NsdServiceInfo) {
            synchronized(this@Discovery) {
                if (!active) return
                val device = nearbyDeviceOf(info.attributes, addresses, info.port, selfId, wifiPrefixes())
                misses.remove(name)
                if (device == null) {
                    if (resolved.remove(name) != null) publish()
                } else {
                    resolved[name] = ++seq to device
                    publish()
                }
            }
        }

        /** Runs on [prober]: connects to every resolved device and hides those that stop answering. */
        private fun probeAll() {
            val targets = synchronized(this@Discovery) {
                if (!active) return
                resolved.map { (name, entry) -> Triple(name, entry.first, entry.second.endpoint) }
            }
            for ((name, seqAtStart, endpoint) in targets) {
                val ok = answers(endpoint)
                synchronized(this@Discovery) {
                    if (active && resolved[name]?.first == seqAtStart) {
                        val before = misses[name] ?: 0
                        val after = if (ok) 0 else before + 1
                        misses[name] = after
                        if ((before >= MAX_MISSES) != (after >= MAX_MISSES)) publish()
                    }
                }
            }
        }

        /** Called with the lock held. */
        private fun publish() {
            if (session !== this) return
            _devices.value = latestPerId(resolved.filterKeys { (misses[it] ?: 0) < MAX_MISSES }.values)
        }
    }

    /**
     * True if a TCP connection to [endpoint] succeeds within [PROBE_TIMEOUT_MS]. Never throws: an
     * exception escaping a scheduled task would silently end the probing.
     */
    private fun answers(endpoint: Endpoint): Boolean =
        try {
            Socket().use { it.connect(InetSocketAddress(endpoint.host, endpoint.port), PROBE_TIMEOUT_MS) }
            true
        } catch (_: IOException) {
            false
        } catch (_: RuntimeException) { // e.g. SecurityException when local network access is refused
            false
        }

    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            // The listener was never registered (its start failed) or is already gone.
        }
    }

    private companion object {
        const val TAG = "SeamDiscovery"

        /** With these, a device that went away is hidden within about 26 s. */
        const val PROBE_PERIOD_MS = 10_000L
        const val PROBE_TIMEOUT_MS = 3_000
        const val MAX_MISSES = 2
    }
}

private const val SERVICE_TYPE = "_seamshare._tcp"
private const val PROTOCOL_VERSION = "1"
private const val TXT_ID = "id"
private const val TXT_NAME = "name"
private const val TXT_VERSION = "v"
private const val TXT_VISIBLE = "vis"

/** DNS labels are at most 63 bytes; the instance name is the (ASCII) device id. */
private const val MAX_INSTANCE_NAME = 63

/** A DNS-SD TXT entry `key=value` is at most 255 bytes. */
private const val MAX_TXT_ENTRY = 255

/** Longest id or name accepted from another phone, in chars (the wire limit). */
private const val MAX_PEER_FIELD = 64

/** An IPv4 network: [address] with a [prefixLength]-bit mask. */
internal data class Ipv4Prefix(val address: Inet4Address, val prefixLength: Int) {
    operator fun contains(a: Inet4Address): Boolean {
        if (prefixLength !in 0..32) return false
        val mask = if (prefixLength == 0) 0 else -1 shl (32 - prefixLength)
        return (bits(a) and mask) == (bits(address) and mask)
    }

    private fun bits(a: Inet4Address): Int = a.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
}

/** [name] cut, on a code point boundary, so that `name=<value>` fits in one TXT entry. */
internal fun txtName(name: String): String {
    val budget = MAX_TXT_ENTRY - TXT_NAME.length - 1
    var end = name.length
    while (name.substring(0, end).toByteArray(Charsets.UTF_8).size > budget) {
        end = name.offsetByCodePoints(end, -1)
    }
    return name.substring(0, end)
}

/**
 * The device a resolved service describes, or null if it must be ignored: protocol version not
 * [PROTOCOL_VERSION], id missing, malformed or [selfId], name missing or malformed (a SeamShare
 * phone never advertises one), bad port, or no IPv4 address (the server listens on the Wi-Fi IPv4
 * address only).
 */
internal fun nearbyDeviceOf(
    attributes: Map<String, ByteArray?>,
    addresses: List<InetAddress>,
    port: Int,
    selfId: String,
    wifiPrefixes: List<Ipv4Prefix>,
): NearbyDevice? {
    fun text(key: String) = attributes[key]?.toString(Charsets.UTF_8)
    if (text(TXT_VERSION) != PROTOCOL_VERSION) return null
    val id = text(TXT_ID)?.takeIf(::isPeerField) ?: return null
    if (id == selfId) return null
    val name = text(TXT_NAME)?.takeIf(::isPeerField) ?: return null
    if (port !in 1..65535) return null
    val host = pickAddress(addresses, wifiPrefixes) ?: return null
    return NearbyDevice(id, name, Endpoint(host.hostAddress!!, port), visible = text(TXT_VISIBLE) == "1")
}

/** An IPv4 address on the Wi-Fi network if there is one, else any IPv4 address, else null. */
internal fun pickAddress(addresses: List<InetAddress>, wifiPrefixes: List<Ipv4Prefix>): Inet4Address? {
    val v4 = addresses.filterIsInstance<Inet4Address>()
    return v4.firstOrNull { a -> wifiPrefixes.any { a in it } } ?: v4.firstOrNull()
}

/** One device per id: the one from the latest resolution. Sorted by name, then id. */
internal fun latestPerId(entries: Collection<Pair<Long, NearbyDevice>>): List<NearbyDevice> =
    entries.groupBy { it.second.id }
        .map { (_, same) -> same.maxBy { it.first }.second }
        .sortedWith(compareBy({ it.name }, { it.id }))

/** The wire rule for ids and names: 1..64 chars, not blank, no line breaks. */
private fun isPeerField(s: String): Boolean =
    s.isNotBlank() && s.length <= MAX_PEER_FIELD && '\n' !in s && '\r' !in s
