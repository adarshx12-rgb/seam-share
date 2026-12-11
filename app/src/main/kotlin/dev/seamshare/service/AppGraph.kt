package dev.seamshare.service

import android.app.Application
import android.content.Context
import android.util.Log
import dev.seamshare.core.Clock
import dev.seamshare.core.OnceGrants
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.PromptLimiter
import dev.seamshare.core.SeamClient
import dev.seamshare.data.Prefs
import dev.seamshare.data.RoomTrustStore
import dev.seamshare.data.SeamDb
import dev.seamshare.data.ShelfRepository
import dev.seamshare.data.openSeamDb
import dev.seamshare.inbox.MediaStoreInbox
import dev.seamshare.net.Discovery
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The app's shared objects, created once per process. Members that read this phone's id
 * ([discovery]) do disk I/O on first use: touch them off the main thread first.
 */
class AppGraph(app: Application) {
    val clock = Clock { System.currentTimeMillis() }
    val prefs = Prefs(app)
    val db: SeamDb = openSeamDb(app)
    val trust = RoomTrustStore(db)
    val shelf = ShelfRepository(db, clock)
    val once = OnceGrants(clock)
    val limiter = PromptLimiter(clock)
    val discovery: Discovery by lazy { Discovery(app, prefs.deviceId) }

    /** Saves what other phones send; its `arrivals` feed the notifications and the overlay. */
    val inbox: MediaStoreInbox by lazy { MediaStoreInbox(app, shelf, clock) }

    /** Lives as long as the process: work that must outlast any screen, such as a send under way. */
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e(TAG, "background work failed", e) },
    )

    /**
     * True while the Stage is on screen: the service hides the orb meanwhile. Per process, so a
     * Stage that dies with its process cannot leave the orb hidden.
     */
    val stageShown = MutableStateFlow(false)

    /** This phone as other phones see it, kept current from [prefs]; null until first read from disk. */
    private val self = MutableStateFlow<PeerInfo?>(null)

    init {
        scope.launch {
            val id = prefs.deviceId // disk I/O, here on the IO dispatcher
            prefs.deviceName.collect { name -> self.value = PeerInfo(id, name) }
        }
    }

    private val clients = SharedByKey<PeerInfo, SeamClient>(create = { SeamClient(it, clock) }, close = SeamClient::close)

    /**
     * Runs [block] with a client that talks to other phones under this phone's current name. Never
     * blocks the calling thread: it suspends only until the name has first been read. After a rename
     * the next call gets a new client; the old one is closed when the last block using it returns.
     */
    suspend fun <T> withClient(block: suspend (SeamClient) -> T): T {
        self.filterNotNull().first()
        return clients.use({ self.value!! }, block)
    }

    private companion object {
        const val TAG = "SeamGraph"
    }
}

/**
 * One shared resource for the current key: a new key replaces it, and a replaced resource is
 * closed once no [use] holds it any more. Thread-safe.
 */
internal class SharedByKey<K, R>(private val create: (K) -> R, private val close: (R) -> Unit) {
    private class Held<K, R>(val key: K, val resource: R) {
        var users = 0
        var retired = false
    }

    private var held: Held<K, R>? = null

    /** Runs [block] with the resource for [key], which is read under the lock (so it is never stale). */
    suspend fun <T> use(key: () -> K, block: suspend (R) -> T): T {
        val h = synchronized(this) {
            val k = key()
            val current = held?.takeIf { it.key == k } ?: Held(k, create(k)).also { fresh ->
                held?.let { old ->
                    old.retired = true
                    if (old.users == 0) close(old.resource)
                }
                held = fresh
            }
            current.users++
            current
        }
        try {
            return block(h.resource)
        } finally {
            synchronized(this) {
                h.users--
                if (h.retired && h.users == 0) close(h.resource)
            }
        }
    }
}

/** Holds the [AppGraph]. */
class SeamApp : Application() {
    val graph: AppGraph by lazy { AppGraph(this) }
}

val Context.graph: AppGraph get() = (applicationContext as SeamApp).graph
