package dev.seamshare.core

import java.io.OutputStream

/** Wall-clock time source, injectable for tests. */
fun interface Clock { fun nowMs(): Long }

/** Asks the user whether to accept a pairing request. */
interface PairPrompter {
    /** Returns null when there is no answer within 60 s. */
    suspend fun ask(from: PeerInfo): PairDecision?
}

/**
 * Destination for one incoming file. The server calls [commit] when the whole file arrived and
 * [abort] otherwise. After a failed [commit] (one that throws) the server also calls [abort], best
 * effort, so no partial file is left.
 */
interface FileSink {
    val out: OutputStream

    /** Finalises the file and returns its content uri. */
    fun commit(): String

    fun abort()
}

/** Where received items go. */
interface Inbox {
    suspend fun text(from: PeerInfo, meta: ItemMeta, text: String)

    /** Throws [java.io.IOException] when storage is full. */
    fun openFile(from: PeerInfo, meta: ItemMeta): FileSink

    fun failed(from: PeerInfo, meta: ItemMeta)
}
