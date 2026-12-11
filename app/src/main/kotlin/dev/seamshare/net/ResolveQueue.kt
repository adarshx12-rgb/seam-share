package dev.seamshare.net

/**
 * Bookkeeping for resolving services one at a time, as legacy NSD (API 29–33) requires: it
 * answers a second concurrent resolve with `FAILURE_ALREADY_ACTIVE`, and a resolve may never call
 * back. Pure and not thread-safe: the caller holds its own lock and owns the timers.
 *
 * The caller starts a resolve for each [Attempt] from [next], reports it with [succeeded] or
 * [failed] (also on its timeout), schedules any [Retry] it gets back and hands it to [retry]
 * when due, and calls [next] again after every report.
 */
internal class ResolveQueue<T>(private val maxErrors: Int = 3) {
    /** Why a resolve did not succeed. */
    enum class Failure {
        /** NSD was busy with another resolve: never counts toward the limit. */
        ALREADY_ACTIVE,

        /** No callback in time: always retried, never counts toward the limit. */
        TIMEOUT,

        /** Any other failure: retried until [maxErrors] of them. */
        ERROR,
    }

    /**
     * One resolve in flight. [tries] is how many earlier attempts failed for any reason (it sets
     * the back-off); [errors] how many of them were [Failure.ERROR]. Reports for an attempt that
     * is no longer [active] are ignored.
     */
    class Attempt<T>(val name: String, val payload: T, val tries: Int, val errors: Int, internal val lossesAtStart: Int)

    /** Queue [name] again after [delayMs]. */
    class Retry<T>(val name: String, val payload: T, val tries: Int, val errors: Int, val delayMs: Long, internal val lossesAtStart: Int)

    private class Waiting<T>(val name: String, val payload: T, val tries: Int, val errors: Int)

    private val waiting = ArrayDeque<Waiting<T>>()

    /** How often each service was reported lost; an attempt or retry that saw fewer is stale. */
    private val losses = HashMap<String, Int>()

    var active: Attempt<T>? = null
        private set

    /** The browse reported [name]: (re)queue it with a fresh attempt count. */
    fun found(name: String, payload: T) {
        waiting.removeAll { it.name == name }
        waiting.addLast(Waiting(name, payload, 0, 0))
    }

    /** The browse lost [name]: drop it from the queue; a result or retry already under way is discarded. */
    fun lost(name: String) {
        waiting.removeAll { it.name == name }
        losses[name] = lossesOf(name) + 1
    }

    /** The next resolve to start, or null while one is in flight or nothing waits. */
    fun next(): Attempt<T>? {
        if (active != null) return null
        val w = waiting.removeFirstOrNull() ?: return null
        return Attempt(w.name, w.payload, w.tries, w.errors, lossesOf(w.name)).also { active = it }
    }

    /** [attempt] resolved. Frees the slot; true if the result may be used (current, and not lost meanwhile). */
    fun succeeded(attempt: Attempt<T>): Boolean {
        if (active !== attempt) return false
        active = null
        return lossesOf(attempt.name) == attempt.lossesAtStart
    }

    /**
     * [attempt] failed or timed out. Frees the slot. Returns when to try again: always after
     * [Failure.ALREADY_ACTIVE] or [Failure.TIMEOUT], and after [Failure.ERROR] until [maxErrors]
     * of those were seen. Null to give up (a later browse event queues it again), for a stale
     * attempt, or when the service was lost meanwhile.
     */
    fun failed(attempt: Attempt<T>, why: Failure): Retry<T>? {
        if (active !== attempt) return null
        active = null
        if (lossesOf(attempt.name) != attempt.lossesAtStart) return null
        val tries = attempt.tries + 1
        val errors = attempt.errors + if (why == Failure.ERROR) 1 else 0
        if (errors >= maxErrors) return null
        return Retry(attempt.name, attempt.payload, tries, errors, backoffMs(tries), attempt.lossesAtStart)
    }

    /** A retry is due: queue it, unless the service was lost since or is already queued or resolving. */
    fun retry(r: Retry<T>) {
        if (lossesOf(r.name) != r.lossesAtStart) return
        if (active?.name == r.name || waiting.any { it.name == r.name }) return
        waiting.addLast(Waiting(r.name, r.payload, r.tries, r.errors))
    }

    private fun lossesOf(name: String) = losses[name] ?: 0

    companion object {
        const val MAX_BACKOFF_MS = 8_000L

        /** 1 s, 2 s, 4 s, then 8 s. */
        fun backoffMs(tries: Int): Long = minOf(1_000L shl (tries - 1).coerceIn(0, 3), MAX_BACKOFF_MS)
    }
}
