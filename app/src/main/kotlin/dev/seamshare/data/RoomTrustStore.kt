package dev.seamshare.data

import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.core.TrustStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking

/**
 * [TrustStore] backed by Room. The [TrustStore] methods block until the database answers: they
 * are meant for the server's request handlers and other background threads, and must never be
 * called on the main thread. UI code uses [observe].
 */
class RoomTrustStore(db: SeamDb) : TrustStore {
    private val dao = db.peers()

    override fun get(id: String): Peer? = runBlocking { dao.get(id)?.toPeer() }

    override fun trust(id: String, name: String, secret: ByteArray) = runBlocking {
        dao.put(PeerEntity(id, name, PeerStatus.TRUSTED, secret.copyOf()))
    }

    override fun block(id: String, name: String) = runBlocking {
        dao.put(PeerEntity(id, name, PeerStatus.BLOCKED, null))
    }

    override fun rename(id: String, name: String) = runBlocking { dao.rename(id, name) }

    override fun forget(id: String) = runBlocking { dao.delete(id) }

    override fun all(): List<Peer> = runBlocking { dao.all().map { it.toPeer() } }

    /** Every known device, sorted by name, re-emitted on each change. */
    fun observe(): Flow<List<Peer>> = dao.observe().map { list -> list.map { it.toPeer() } }

    private fun PeerEntity.toPeer() = Peer(id, name, status, secret?.takeIf { status == PeerStatus.TRUSTED })
}
