package dev.seamshare.service

import android.app.Application
import android.content.Context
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * The app's shared objects, created once per process. Members that read this phone's id
 * ([discovery], [client]) do disk I/O on first use: touch them off the main thread first.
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

    private var currentClient: SeamClient? = null
    private var currentClientName: String? = null

    /**
     * Talks to other phones under this phone's current name: after a rename the next use builds a
     * new client and closes the old one. Blocks to read the name, so never use it on the main thread.
     */
    val client: SeamClient
        get() {
            val name = runBlocking { prefs.deviceName.first() }
            synchronized(this) {
                currentClient?.takeIf { currentClientName == name }?.let { return it }
                currentClient?.close()
                return SeamClient(PeerInfo(prefs.deviceId, name), clock).also {
                    currentClient = it
                    currentClientName = name
                }
            }
        }
}

/** Holds the [AppGraph]. */
class SeamApp : Application() {
    val graph: AppGraph by lazy { AppGraph(this) }
}

val Context.graph: AppGraph get() = (applicationContext as SeamApp).graph
