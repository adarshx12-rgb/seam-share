package dev.seamshare.core

enum class PeerStatus { TRUSTED, BLOCKED }

/** A known device. [secret] is null when [status] is [PeerStatus.BLOCKED]. */
data class Peer(val id: String, val name: String, val status: PeerStatus, val secret: ByteArray?)

/** Remembered "Always" and "Block" decisions, keyed by device id (never by name). */
interface TrustStore {
    fun get(id: String): Peer?
    fun trust(id: String, name: String, secret: ByteArray)

    /** Records the device as blocked and drops any secret it had. */
    fun block(id: String, name: String)

    /** Changes the display name only; no-op if [id] is unknown. */
    fun rename(id: String, name: String)
    fun forget(id: String)
    fun all(): List<Peer>
}

/** "Just this once" grants: each allows one send, within [TTL_MS] of being granted. Thread-safe. */
class OnceGrants(private val clock: Clock) {
    private class Grant(val secret: ByteArray, val at: Long)

    private val grants = HashMap<String, Grant>()

    @Synchronized
    fun grant(id: String, secret: ByteArray) {
        grants[id] = Grant(secret, clock.nowMs())
    }

    /** The grant's secret, or null if absent or expired. Does not use up the grant. */
    @Synchronized
    fun peek(id: String): ByteArray? {
        val g = grants[id] ?: return null
        if (clock.nowMs() - g.at > TTL_MS) {
            grants.remove(id)
            return null
        }
        return g.secret
    }

    /** Uses up the grant; call after a successful send. */
    @Synchronized
    fun consume(id: String) {
        grants.remove(id)
    }

    companion object {
        const val TTL_MS = 120_000L
    }
}

/**
 * Throttles pairing prompts: at most one per device id per [WINDOW_MS], and only one open at a
 * time overall. A denied [tryAcquire] does not reset the device's window. Thread-safe.
 */
class PromptLimiter(private val clock: Clock) {
    private val lastPrompt = HashMap<String, Long>()
    private var open = false

    @Synchronized
    fun tryAcquire(id: String): Boolean {
        if (open) return false
        val now = clock.nowMs()
        lastPrompt.values.removeIf { now - it >= WINDOW_MS }
        if (id in lastPrompt) return false
        lastPrompt[id] = now
        open = true
        return true
    }

    /** The prompt was closed. */
    @Synchronized
    fun release() {
        open = false
    }

    companion object {
        const val WINDOW_MS = 60_000L
    }
}
