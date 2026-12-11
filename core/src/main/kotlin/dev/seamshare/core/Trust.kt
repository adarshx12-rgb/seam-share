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

/**
 * "Just this once" grants: each allows one send, within [TTL_MS] of being granted, or one card of
 * up to [MAX_ITEMS] items when each item but the last is followed by [renew]. Thread-safe.
 */
class OnceGrants(private val clock: Clock) {
    /** [items]: items already received under this grant. */
    private class Grant(val secret: ByteArray, val at: Long, val items: Int = 0)

    private val grants = HashMap<String, Grant>()

    /**
     * Grants removed by [take], keyed by id, until their send ends with [restore], [settle] or
     * [renew]. Never pruned by age: however long the send takes, its end finds its entry.
     */
    private val taken = HashMap<String, Grant>()

    /** Replaces any earlier grant for [id], including one currently taken. */
    @Synchronized
    fun grant(id: String, secret: ByteArray) {
        grants[id] = Grant(secret, clock.nowMs())
        taken.remove(id)
    }

    /** The grant's secret, or null if absent or expired. Does not use up the grant. */
    @Synchronized
    fun peek(id: String): ByteArray? {
        val g = grants[id] ?: return null
        if (isExpired(g)) {
            grants.remove(id)
            return null
        }
        return g.secret
    }

    /**
     * Atomically removes and returns the live grant's secret, or null if absent or expired. Of
     * several concurrent callers at most one gets it. Give it back with [restore] if it went unused.
     */
    @Synchronized
    fun take(id: String): ByteArray? {
        val g = grants.remove(id) ?: return null
        if (isExpired(g)) return null
        taken[id] = g
        return g.secret
    }

    /**
     * Puts back a grant removed by [take], with its original expiry. Does nothing if [id] was
     * granted again (or [consume]d) since the take, if [secret] is not the taken grant's, if it
     * was already restored, or if it has expired meanwhile.
     */
    @Synchronized
    fun restore(id: String, secret: ByteArray) {
        val g = taken[id] ?: return
        if (!g.secret.contentEquals(secret)) return
        taken.remove(id)
        if (id !in grants && !isExpired(g)) grants[id] = g
    }

    /**
     * Forgets a grant removed by [take] once it has been used, so its secret is not kept until it
     * expires. Does nothing if [secret] is not the taken grant's; never touches a live grant.
     */
    @Synchronized
    fun settle(id: String, secret: ByteArray) {
        if (taken[id]?.secret?.contentEquals(secret) == true) taken.remove(id)
    }

    /**
     * After an item of a card was received under a grant removed by [take], makes the same grant
     * usable for the card's next item: put back with a fresh [TTL_MS]. True if renewed. A grant
     * covers at most [MAX_ITEMS] items: the last one settles it instead (false). A long item does
     * not matter: the taken grant's own age is not checked. Like [settle],
     * does nothing (false) if [secret] is not the taken grant's or [id] was granted or consumed
     * since the take; never touches a live grant.
     */
    @Synchronized
    fun renew(id: String, secret: ByteArray): Boolean {
        val g = taken[id] ?: return false
        if (!g.secret.contentEquals(secret)) return false
        taken.remove(id)
        if (g.items + 1 >= MAX_ITEMS || id in grants) return false
        grants[id] = Grant(g.secret, clock.nowMs(), g.items + 1)
        return true
    }

    /** Uses up the grant, including one currently taken (so it cannot be restored). */
    @Synchronized
    fun consume(id: String) {
        grants.remove(id)
        taken.remove(id)
    }

    private fun isExpired(g: Grant): Boolean = clock.nowMs() - g.at > TTL_MS

    companion object {
        const val TTL_MS = ONCE_GRANT_TTL_MS

        /** Items one grant covers: it can be renewed at most `MAX_ITEMS - 1` times. */
        const val MAX_ITEMS = ONCE_GRANT_MAX_ITEMS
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
        const val WINDOW_MS = PAIR_PROMPT_WINDOW_MS
    }
}
