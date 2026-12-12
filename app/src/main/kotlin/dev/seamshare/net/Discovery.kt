package dev.seamshare.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log
import dev.seamshare.core.Endpoint
import dev.seamshare.core.PROTOCOL_VERSION
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.SERVICE_TYPE
import dev.seamshare.core.TxtKeys
import dev.seamshare.core.isValidPeerField
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Another SeamShare phone seen on the network. [visible] is its "Visible to new devices" switch. */
data class NearbyDevice(val id: String, val name: String, val endpoint: Endpoint, val visible: Boolean)

/**
 * Advertises this phone and browses for others over mDNS (`_seamshare._tcp`, Android NSD).
 * A phone that drops off the Wi-Fi cannot say goodbye and mDNS records live for minutes, so each
 * found device is also probed (a TCP connect to its server over the Wi-Fi network) every 10 s
 * while the screen is on and every 60 s while it is off ([probeDue]); after [MAX_MISSES] failures
 * in a row it is left out of [devices] until it answers again. At most [MAX_TRACKED_SERVICES]
 * services are tracked at once ([admitService]; [trustedIds] are kept over others). Only
 * addresses on the Wi-Fi network itself are used ([pickAddress]). Thread-safe; NSD callbacks may
 * arrive on any thread.
 */
class Discovery(context: Context, private val selfId: String) {
    private val app = context.applicationContext
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)

    /** Ids of trusted devices, kept current by the service: they are tracked first when the list is full. */
    @Volatile var trustedIds: Set<String> = emptySet()

    private val _devices = MutableStateFlow<List<NearbyDevice>>(emptyList())

    /** Never contains [selfId]; an id appears once (latest resolution wins). Empty while stopped. */
    val devices: StateFlow<List<NearbyDevice>> = _devices.asStateFlow()

    /** The running advertise-and-browse session, if any. Guarded by `this`. */
    private var session: Session? = null

    /** Orders resolutions; kept across sessions so carried entries stay comparable. Guarded by `this`. */
    private var seq = 0L

    /**
     * One thread for NSD callbacks (on API 34+ browse and info callbacks alike, so they arrive in
     * order) and for resolve timeouts and retries. Never shut down: NSD may still deliver to it
     * after a session ended, and a rejecting executor would throw on NSD's thread.
     */
    private val nsdThread: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SeamDiscoveryNsd").apply { isDaemon = true }
    }

    /**
     * Registers and browses `_seamshare._tcp` on [wifi] with TXT `id`, `name`, `v=1`, `vis=1|0`.
     * Replaces a session already running, so calling it again re-advertises with the new values.
     * Devices already listed on the same network stay listed until the new session confirms them
     * or the probe finds them gone, so a rename or a visibility change does not empty the list.
     */
    @Synchronized
    fun start(self: PeerInfo, port: Int, visible: Boolean, wifi: Network) {
        val old = session
        val carried = if (old != null && old.wifi == wifi) old.known() else Known(emptyMap(), emptyMap())
        old?.end()
        val s = Session(advertisement(self, port, visible), wifi, carried)
        session = s
        s.begin()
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
        setAttribute(TXT_VERSION, PROTOCOL_VERSION_TXT)
        setAttribute(TXT_VISIBLE, if (visible) "1" else "0")
    }

    /** IPv4 prefixes of the Wi-Fi network [wifi]. */
    private fun wifiPrefixes(wifi: Network): List<Ipv4Prefix> {
        val links = connectivity.getLinkProperties(wifi)?.linkAddresses ?: return emptyList()
        return links.mapNotNull { la -> (la.address as? Inet4Address)?.let { Ipv4Prefix(it, la.prefixLength) } }
    }

    /** Resolved services by instance name with their resolution's sequence number, and probe misses. */
    private class Known(val resolved: Map<String, Pair<Long, NearbyDevice>>, val misses: Map<String, Int>)

    /** One registration plus one browse, with its own listeners so stale callbacks can be told apart. */
    private inner class Session(private val advert: NsdServiceInfo, val wifi: Network, carried: Known) {
        private var active = true

        /** Resolved services by service instance name, with the sequence number of their resolution. */
        private val resolved = HashMap(carried.resolved)

        /** Consecutive failed probes per service instance name. */
        private val misses = HashMap(carried.misses)

        /**
         * Carried over from the previous session and not yet seen by this one: removed outright,
         * not just hidden, once the probe finds them gone.
         */
        private val unconfirmed = HashSet(carried.resolved.keys)

        /** This phone's instance name as registered; NSD renames it on a conflict. */
        private var ownName = advert.serviceName

        /** API 34+: services the browse currently reports, and one info callback per service. */
        private val present = HashMap<String, NsdServiceInfo>()
        private val infoCallbacks = HashMap<String, NsdManager.ServiceInfoCallback>()

        /** API 29–33: NSD resolves one service at a time there. */
        private val resolves = ResolveQueue<NsdServiceInfo>()

        /** Services tracked (found, resolving or resolved), oldest first; at most [MAX_TRACKED_SERVICES]. */
        private val tracked = LinkedHashSet<String>(carried.resolved.keys)

        /** Probe ticks since the last probe; touched only on [prober]. */
        private var ticksSinceProbe = 0

        private val prober = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "SeamDiscoveryProbe").apply { isDaemon = true }
        }

        private val registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                synchronized(this@Discovery) { info.serviceName?.let { ownName = it } }
            }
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

        /** Called with the [Discovery] lock held. */
        fun known() = Known(HashMap(resolved), HashMap(misses))

        /** Called with the [Discovery] lock held, after this session became [session]. */
        fun begin() {
            // SecurityException: no local network access (Android 17+). Then nothing is found.
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    nsd.registerService(advert, NsdManager.PROTOCOL_DNS_SD, nsdThread, registration)
                } else {
                    nsd.registerService(advert, NsdManager.PROTOCOL_DNS_SD, registration)
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "NSD refused to advertise", e)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, wifi, nsdThread, browse)
                } else {
                    nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, browse)
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "NSD refused to browse", e)
            }
            prober.scheduleWithFixedDelay(::probeTick, PROBE_TICK_MS, PROBE_TICK_MS, TimeUnit.MILLISECONDS)
            publish()
        }

        /** Called with the [Discovery] lock held. */
        fun end() {
            active = false
            prober.shutdownNow()
            quietly { nsd.unregisterService(registration) }
            quietly { nsd.stopServiceDiscovery(browse) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                infoCallbacks.values.forEach { cb -> quietly { nsd.unregisterServiceInfoCallback(cb) } }
            }
            infoCallbacks.clear()
            present.clear()
            resolved.clear()
            misses.clear()
            unconfirmed.clear()
            tracked.clear()
        }

        private fun found(info: NsdServiceInfo) {
            synchronized(this@Discovery) {
                val name = info.serviceName ?: return
                if (!active || name == ownName || name == advert.serviceName) return // never watch ourselves
                if (name !in tracked) {
                    val ids = trustedIds
                    when (val admission = admitService(name, tracked.toList(), { it in ids })) {
                        Admission.Reject -> return // the list is full: the newest is dropped
                        is Admission.Evict -> drop(admission.victim)
                        Admission.Admit -> {}
                    }
                    tracked += name
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    present[name] = info
                    watch(info)
                } else {
                    resolves.found(name, info)
                    resolveNext()
                }
            }
        }

        /** The browse lost [name]. */
        private fun lost(name: String) {
            synchronized(this@Discovery) {
                if (!active) return
                drop(name)
            }
        }

        /** Stops tracking [name] altogether. Called with the lock held. */
        private fun drop(name: String) {
            tracked.remove(name)
            present.remove(name)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                infoCallbacks.remove(name)?.let { cb -> quietly { nsd.unregisterServiceInfoCallback(cb) } }
            }
            resolves.lost(name) // a resolve already under way for it is discarded
            forget(name)
        }

        /** Called with the lock held. */
        private fun forget(name: String) {
            misses.remove(name)
            unconfirmed.remove(name)
            if (resolved.remove(name) != null) publish()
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
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                    synchronized(this@Discovery) {
                        if (infoCallbacks[name] === this) resolvedAs(name, serviceInfo.hostAddresses, serviceInfo)
                    }
                }
                override fun onServiceLost() = infoLost(name, this)
                override fun onServiceInfoCallbackUnregistered() {}
            }
            try {
                nsd.registerServiceInfoCallback(info, nsdThread, cb)
                infoCallbacks[name] = cb
            } catch (e: RuntimeException) {
                Log.w(TAG, "info callback refused", e)
            }
        }

        /**
         * API 34+: [cb] lost [name]. If the browse reports the service again by now (it
         * re-registered while the old callback was still watching), follow it with a new callback.
         */
        private fun infoLost(name: String, cb: NsdManager.ServiceInfoCallback) {
            synchronized(this@Discovery) {
                if (!active || infoCallbacks[name] !== cb) return
                infoCallbacks.remove(name)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    quietly { nsd.unregisterServiceInfoCallback(cb) }
                }
                forget(name)
                present[name]?.let(::watch) ?: tracked.remove(name)
            }
        }

        /**
         * API 29–33: start queued resolves, one at a time. A failure frees the slot and the queue
         * keeps draining; failed and timed-out resolves are retried as [ResolveQueue] decides.
         * Called with the lock held.
         */
        @Suppress("DEPRECATION") // resolveService and getHost are the only way below API 34
        private fun resolveNext() {
            while (active) {
                val attempt = resolves.next() ?: return
                val listener = object : NsdManager.ResolveListener {
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        synchronized(this@Discovery) {
                            if (!active) return
                            if (resolves.succeeded(attempt)) {
                                resolvedAs(attempt.name, listOfNotNull(serviceInfo.host), serviceInfo)
                            }
                            resolveNext()
                        }
                    }

                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        synchronized(this@Discovery) {
                            if (!active) return
                            val why = if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) ResolveQueue.Failure.ALREADY_ACTIVE else ResolveQueue.Failure.ERROR
                            retryLater(resolves.failed(attempt, why))
                            resolveNext()
                        }
                    }
                }
                try {
                    nsd.resolveService(attempt.payload, listener)
                    nsdThread.schedule(Runnable { timedOut(attempt) }, RESOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    return
                } catch (e: RuntimeException) {
                    Log.w(TAG, "resolve refused", e)
                    retryLater(resolves.failed(attempt, ResolveQueue.Failure.ERROR))
                }
            }
        }

        /** A resolve that never called back: free the slot and try it again later (always, with back-off). */
        private fun timedOut(attempt: ResolveQueue.Attempt<NsdServiceInfo>) {
            synchronized(this@Discovery) {
                if (!active || resolves.active !== attempt) return
                Log.w(TAG, "resolve timed out")
                retryLater(resolves.failed(attempt, ResolveQueue.Failure.TIMEOUT))
                resolveNext()
            }
        }

        /** Called with the lock held. */
        private fun retryLater(retry: ResolveQueue.Retry<NsdServiceInfo>?) {
            retry ?: return
            nsdThread.schedule(Runnable {
                synchronized(this@Discovery) {
                    if (!active) return@Runnable
                    resolves.retry(retry)
                    resolveNext()
                }
            }, retry.delayMs, TimeUnit.MILLISECONDS)
        }

        /** Called with the lock held. */
        private fun resolvedAs(name: String, addresses: List<InetAddress>, info: NsdServiceInfo) {
            if (!active) return
            val device = nearbyDeviceOf(info.attributes, addresses, info.port, selfId, wifiPrefixes(wifi))
            misses.remove(name)
            unconfirmed.remove(name)
            if (device == null) {
                if (resolved.remove(name) != null) publish()
            } else {
                resolved[name] = ++seq to device
                publish()
            }
        }

        /** Runs on [prober] every [PROBE_TICK_MS]: probes when due ([probeDue]). Never throws. */
        private fun probeTick() {
            ticksSinceProbe++
            val screenOn = try {
                power.isInteractive
            } catch (_: RuntimeException) {
                true
            }
            if (!probeDue(ticksSinceProbe, screenOn)) return
            ticksSinceProbe = 0
            probeAll()
        }

        /** Runs on [prober]: connects to every resolved device and hides those that stop answering. */
        private fun probeAll() {
            val targets = synchronized(this@Discovery) {
                if (!active) return
                resolved.map { (name, entry) -> Triple(name, entry.first, entry.second.endpoint) }
            }
            for ((name, seqAtStart, endpoint) in targets) {
                val ok = answers(wifi, endpoint)
                synchronized(this@Discovery) {
                    if (active && resolved[name]?.first == seqAtStart) {
                        val before = misses[name] ?: 0
                        val after = if (ok) 0 else before + 1
                        if (after >= MAX_MISSES && name in unconfirmed) {
                            forget(name) // carried over and gone: nothing will report it again
                            if (name !in present) tracked.remove(name)
                        } else {
                            misses[name] = after
                            if ((before >= MAX_MISSES) != (after >= MAX_MISSES)) publish()
                        }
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
     * True if a TCP connection to [endpoint] over [wifi] succeeds within [PROBE_TIMEOUT_MS]. The
     * socket is bound to the Wi-Fi network, so it never goes out over mobile data. Never throws: an
     * exception escaping a scheduled task would silently end the probing.
     */
    private fun answers(wifi: Network, endpoint: Endpoint): Boolean =
        try {
            wifi.socketFactory.createSocket().use { it.connect(InetSocketAddress(endpoint.host, endpoint.port), PROBE_TIMEOUT_MS) }
            true
        } catch (_: IOException) {
            false
        } catch (_: RuntimeException) { // e.g. SecurityException when local network access is refused
            false
        }

    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (_: RuntimeException) {
            // The listener was never registered (its start failed) or is already gone.
        }
    }

    private companion object {
        const val TAG = "SeamDiscovery"

        /** With these, a device that went away is hidden within about 26 s while the screen is on. */
        const val PROBE_TIMEOUT_MS = 3_000
        const val MAX_MISSES = 2

        /** A legacy resolve that has not called back by then is given up and retried. */
        const val RESOLVE_TIMEOUT_MS = 10_000L
    }
}

private val PROTOCOL_VERSION_TXT = PROTOCOL_VERSION.toString()
private const val TXT_ID = TxtKeys.ID
private const val TXT_NAME = TxtKeys.NAME
private const val TXT_VERSION = TxtKeys.VERSION
private const val TXT_VISIBLE = TxtKeys.VISIBLE

/** DNS labels are at most 63 bytes; the instance name is the (ASCII) device id. */
private const val MAX_INSTANCE_NAME = 63

/** A DNS-SD TXT entry `key=value` is at most 255 bytes. */
private const val MAX_TXT_ENTRY = 255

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
 * phone never advertises one), bad port, or no IPv4 address on the Wi-Fi network (the server
 * listens on the Wi-Fi IPv4 address only, and an address elsewhere is not a phone on this Wi-Fi).
 */
internal fun nearbyDeviceOf(
    attributes: Map<String, ByteArray?>,
    addresses: List<InetAddress>,
    port: Int,
    selfId: String,
    wifiPrefixes: List<Ipv4Prefix>,
): NearbyDevice? {
    fun text(key: String) = attributes[key]?.toString(Charsets.UTF_8)
    if (text(TXT_VERSION) != PROTOCOL_VERSION_TXT) return null
    val id = text(TXT_ID)?.takeIf(::isValidPeerField) ?: return null
    if (id == selfId) return null
    val name = text(TXT_NAME)?.takeIf(::isValidPeerField) ?: return null
    if (port !in 1..65535) return null
    val host = pickAddress(addresses, wifiPrefixes) ?: return null
    return NearbyDevice(id, name, Endpoint(host.hostAddress!!, port), visible = text(TXT_VISIBLE) == "1")
}

/**
 * The first IPv4 address inside one of the Wi-Fi network's own prefixes ([wifiPrefixes], from its
 * link addresses), else null: an advertised address anywhere else (another network, the internet,
 * this phone's mobile data) is never connected to.
 */
internal fun pickAddress(addresses: List<InetAddress>, wifiPrefixes: List<Ipv4Prefix>): Inet4Address? =
    addresses.filterIsInstance<Inet4Address>().firstOrNull { a -> wifiPrefixes.any { a in it } }

/** What [admitService] decides for a service the browse reports. */
internal sealed interface Admission {
    /** Track it. */
    object Admit : Admission

    /** Ignore it: the list is full. */
    object Reject : Admission

    /** Track it in place of [victim], which is dropped. */
    data class Evict(val victim: String) : Admission
}

/** Most services one discovery session tracks (found, resolving or resolved). */
internal const val MAX_TRACKED_SERVICES = 32

/**
 * Whether a newly reported service [name] is tracked, given those already [tracked] (oldest
 * first) and which names belong to trusted devices ([trusted]; a service's name is its device's
 * id). Below [cap] every service is; at the cap the newest is dropped: the newcomer, unless it is
 * trusted and some tracked service is not, in which case the newest untrusted one makes room.
 */
internal fun admitService(name: String, tracked: List<String>, trusted: (String) -> Boolean, cap: Int = MAX_TRACKED_SERVICES): Admission {
    if (name in tracked || tracked.size < cap) return Admission.Admit
    if (!trusted(name)) return Admission.Reject
    val victim = tracked.lastOrNull { !trusted(it) } ?: return Admission.Reject
    return Admission.Evict(victim)
}

/** Probe ticks come every [PROBE_TICK_MS]; with the screen off only every [SCREEN_OFF_PROBE_TICKS]th probes. */
internal const val PROBE_TICK_MS = 10_000L
internal const val SCREEN_OFF_PROBE_TICKS = 6

/**
 * Whether this tick probes the devices: every tick (10 s) while the screen is on, every sixth
 * (60 s) while it is off; [ticksSinceProbe] counts the ticks since the last probe, this one included.
 */
internal fun probeDue(ticksSinceProbe: Int, screenOn: Boolean): Boolean =
    screenOn || ticksSinceProbe >= SCREEN_OFF_PROBE_TICKS

/** One device per id: the one from the latest resolution. Sorted by name, then id. */
internal fun latestPerId(entries: Collection<Pair<Long, NearbyDevice>>): List<NearbyDevice> =
    entries.groupBy { it.second.id }
        .map { (_, same) -> same.maxBy { it.first }.second }
        .sortedWith(compareBy({ it.name }, { it.id }))

