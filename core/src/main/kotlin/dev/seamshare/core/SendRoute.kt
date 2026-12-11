package dev.seamshare.core

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.discard
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Base64
import java.util.IdentityHashMap

/** Buffer used to stream files, both when sending and receiving. */
internal const val TRANSFER_CHUNK_BYTES = 64 * 1024

internal val Kind.isText: Boolean get() = this == Kind.TEXT || this == Kind.LINK

/** The parsed, not yet authenticated, headers of a `/send` request. */
internal class SendHeaders(
    val id: String,
    val ts: Long,
    val nonce: String,
    val metaB64: String,
    val sig: String,
    val meta: ItemMeta,
)

/**
 * Parses `/send` headers from [header] (a case-insensitive lookup); null when anything is missing
 * or malformed. Looks at no secrets, so it runs before any lookup. For file kinds a
 * `Content-Length` that is present must equal `meta.size`.
 */
internal fun parseSendHeaders(header: (String) -> String?): SendHeaders? {
    val id = header(SeamHeaders.ID)?.takeIf(::isValidHeaderToken) ?: return null
    val ts = header(SeamHeaders.TS)?.toLongOrNull() ?: return null
    val nonce = header(SeamHeaders.NONCE)?.takeIf(::isValidHeaderToken) ?: return null
    val metaB64 = header(SeamHeaders.META)?.takeIf { it.length <= MAX_META_HEADER } ?: return null
    val sig = header(SeamHeaders.SIG) ?: return null
    val meta = decodeMeta(metaB64) ?: return null
    if (meta.size < 0) return null
    if (!meta.kind.isText) {
        val declared = header(HttpHeaders.ContentLength)
        if (declared != null && declared.toLongOrNull() != meta.size) return null
    }
    return SendHeaders(id, ts, nonce, metaB64, sig, meta)
}

/** Fields that go into the signed string, which joins them with `\n`. */
private fun isValidHeaderToken(s: String): Boolean =
    s.isNotEmpty() && s.length <= MAX_HEADER_TOKEN && '\n' !in s && '\r' !in s

private fun decodeMeta(metaB64: String): ItemMeta? {
    val json = try {
        Base64.getUrlDecoder().decode(metaB64)
    } catch (_: IllegalArgumentException) {
        return null
    }
    return decodeOrNull(json, ItemMeta.serializer())
}

/** Nonces of authenticated requests, per sender id, each remembered for [WINDOW_MS]. Thread-safe. */
internal class NonceMemory(private val clock: Clock) {
    private val seen = HashMap<String, HashMap<String, Long>>()

    /** Records [nonce] for [id]; false if it was already recorded within the window. */
    @Synchronized
    fun firstUse(id: String, nonce: String): Boolean {
        val now = clock.nowMs()
        seen.values.forEach { nonces -> nonces.values.removeIf { now - it > WINDOW_MS } }
        seen.values.removeIf { it.isEmpty() }
        val mine = seen.getOrPut(id) { HashMap() }
        if (nonce in mine) return false
        mine[nonce] = now
        return true
    }

    companion object {
        const val WINDOW_MS = NONCE_WINDOW_MS
    }
}

/**
 * Names given at `/pair` by senders granted "just this once", keyed by id. An entry lives no
 * longer than the grant it came with ([OnceGrants.TTL_MS]). Thread-safe.
 */
internal class OnceNames(private val clock: Clock) {
    /** One remembered name; compared by identity, so a newer entry for the same id is distinct. */
    class Entry(val name: String, val at: Long)

    private val names = HashMap<String, Entry>()

    /** Entries a send in progress uses ([hold]), with their hold counts: never pruned by age. */
    private val held = IdentityHashMap<Entry, Int>()

    @Synchronized
    fun put(id: String, name: String) {
        prune()
        names[id] = Entry(name, clock.nowMs())
    }

    @Synchronized
    fun get(id: String): Entry? {
        prune()
        return names[id]
    }

    /**
     * [get], and keeps the entry from aging out until [release]: a send under a once-grant holds
     * its name for as long as it takes, as the grant's taken entry is kept.
     */
    @Synchronized
    fun hold(id: String): Entry? {
        prune()
        return names[id]?.also { held[it] = (held[it] ?: 0) + 1 }
    }

    @Synchronized
    fun release(entry: Entry) {
        val n = held[entry] ?: return
        if (n <= 1) held.remove(entry) else held[entry] = n - 1
    }

    /**
     * Keeps [entry]'s name for another [OnceGrants.TTL_MS], as its grant was renewed; only while
     * [entry] is still [id]'s entry (not replaced by a newer one, nor dropped).
     */
    @Synchronized
    fun renew(id: String, entry: Entry) {
        if (names[id] === entry) names[id] = Entry(entry.name, clock.nowMs())
    }

    /** Drops [id]'s entry, but only if it is still [entry]. */
    @Synchronized
    fun drop(id: String, entry: Entry) {
        if (names[id] === entry) names.remove(id)
    }

    @Synchronized
    fun drop(id: String) {
        names.remove(id)
    }

    private fun prune() {
        val now = clock.nowMs()
        names.values.removeIf { now - it.at > OnceGrants.TTL_MS && it !in held }
    }
}

/** `POST /send`: authenticates a signed item and streams it into the [Inbox]. */
internal class SendRoute(
    private val trust: TrustStore,
    private val once: OnceGrants,
    private val onceNames: OnceNames,
    private val inbox: Inbox,
    private val clock: Clock,
    /** How long to wait for the next body bytes; a sender silent for longer is cut off (400). */
    private val idleTimeoutMs: () -> Long,
) {
    private val nonces = NonceMemory(clock)

    suspend fun handle(call: ApplicationCall) {
        val body = call.receiveChannel() // only a handle: nothing is read until receive()
        val status = try {
            process(call, body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The inbox or a sink failed unexpectedly. receiveFile has already settled the sink.
            HttpStatusCode.InternalServerError
        }
        if (status == HttpStatusCode.OK) return call.respond(status)
        val why = if (status == HttpStatusCode.UpgradeRequired) unsupportedVersionText(call.request.headers[SeamHeaders.VERSION]) else null
        refuseAndClose(call, body, status, why)
    }

    private suspend fun process(call: ApplicationCall, body: ByteReadChannel): HttpStatusCode {
        // Everything up to receive() is decided from headers alone; the body is not touched.
        versionStatus(call.request.headers[SeamHeaders.VERSION])?.let { return it }
        val req = parseSendHeaders { call.request.headers[it] } ?: return HttpStatusCode.BadRequest
        val known = trust.get(req.id)
        if (known?.status == PeerStatus.BLOCKED) return HttpStatusCode.Forbidden
        val trustedSecret = known?.secret?.takeIf { known.status == PeerStatus.TRUSTED }
        // A once-grant is only peeked at here: unauthenticated requests never touch it. A TRUSTED
        // peer may also hold one (its user answered "just this once" to a later /pair).
        val onceSecret = once.peek(req.id)
        if (trustedSecret == null && onceSecret == null) return HttpStatusCode.Unauthorized
        if (!isFresh(req.ts)) return HttpStatusCode.Unauthorized
        fun signedWith(secret: ByteArray?) =
            secret != null && Signer.verify(secret, req.id, req.ts, req.nonce, req.metaB64, req.sig)
        val viaOnce = when {
            signedWith(trustedSecret) -> false // the trusted secret first: it never uses up a grant
            signedWith(onceSecret) -> true
            else -> return HttpStatusCode.Unauthorized
        }
        if (!nonces.firstUse(req.id, req.nonce)) return HttpStatusCode.Unauthorized
        if (!viaOnce) return receive(call, body, PeerInfo(req.id, known?.name ?: req.id), req.meta)

        // Signed with the once secret: the sender is whoever answered that /pair, so it gets the
        // name given there, even if the id also belongs to a trusted device.
        // Held, like the taken grant, until this send ends, however long it takes.
        val onceName = onceNames.hold(req.id)
        try {
            val from = PeerInfo(req.id, onceName?.name ?: req.id)
            // Atomic: of concurrent sends under one grant only one gets past here.
            val taken = once.take(req.id)
            if (taken == null || !taken.contentEquals(onceSecret)) {
                taken?.let { once.restore(req.id, it) } // a newer grant than the one this request used
                return HttpStatusCode.Unauthorized
            }
            var delivered = false
            try {
                return receive(call, body, from, req.meta)
                    .also { delivered = it == HttpStatusCode.OK }
            } finally {
                if (delivered && req.meta.more && once.renew(req.id, taken)) {
                    // More of the same card follows: the grant lives on for 120 s, under the same name.
                    onceName?.let { onceNames.renew(req.id, it) }
                } else if (delivered) {
                    once.settle(req.id, taken) // used up: do not keep its secret until it expires
                    onceName?.let { onceNames.drop(req.id, it) }
                } else {
                    once.restore(req.id, taken) // failed or cancelled: the grant is not used up
                }
            }
        } finally {
            onceName?.let(onceNames::release)
        }
    }

    private fun isFresh(ts: Long): Boolean {
        val now = clock.nowMs()
        return ts >= now - MAX_CLOCK_SKEW_MS && ts <= now + MAX_CLOCK_SKEW_MS
    }

    private suspend fun receive(call: ApplicationCall, body: ByteReadChannel, from: PeerInfo, meta: ItemMeta) =
        if (meta.kind.isText) receiveText(call, body, from, meta) else receiveFile(body, from, meta)

    private suspend fun receiveText(call: ApplicationCall, body: ByteReadChannel, from: PeerInfo, meta: ItemMeta): HttpStatusCode {
        // The limit is on the text, as the sender measures it ([classifyClipboardText]); its JSON
        // may be up to six times bigger (escapes), so the body has a bound of its own.
        val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declared != null && declared > MAX_TEXT_BODY_BYTES) return HttpStatusCode.PayloadTooLarge
        val bytes = readAtMost(body, MAX_TEXT_BODY_BYTES + 1) ?: return HttpStatusCode.BadRequest
        if (bytes.size > MAX_TEXT_BODY_BYTES) return HttpStatusCode.PayloadTooLarge
        val text = decodeOrNull(bytes, TextBody.serializer())?.text ?: return HttpStatusCode.BadRequest
        if (utf8Length(text) > MAX_TEXT_BYTES) return HttpStatusCode.PayloadTooLarge
        return try {
            inbox.text(from, meta, text)
            HttpStatusCode.OK
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            HttpStatusCode.InternalServerError
        }
    }

    /**
     * Streams exactly `meta.size` bytes into a sink from [Inbox.openFile]. The sink is committed
     * only on success and aborted on every other path, including cancellation, disconnects, a
     * silent sender and a failed commit; [Inbox.failed] is called whenever the file was not
     * delivered. Unexpected (non-I/O) exceptions propagate once the sink is settled.
     */
    private suspend fun receiveFile(body: ByteReadChannel, from: PeerInfo, meta: ItemMeta): HttpStatusCode =
        withContext(Dispatchers.IO) {
            val sink = try {
                inbox.openFile(from, meta)
            } catch (e: Exception) {
                inbox.failed(from, meta)
                if (e is IOException) return@withContext HttpStatusCode.InsufficientStorage
                throw e
            }
            var delivered = false
            try {
                copyBody(body, sink.out, meta.size)?.let { return@withContext it }
                try {
                    sink.commit()
                } catch (_: IOException) {
                    return@withContext HttpStatusCode.InsufficientStorage // the finally aborts it
                }
                delivered = true
                HttpStatusCode.OK
            } finally {
                if (!delivered) {
                    abortQuietly(sink) // also after a failed commit, so no partial file is left
                    inbox.failed(from, meta)
                }
            }
        }

    /** Reads until the end of [body] or [limit] bytes; null if the sender stalls or goes away. */
    private suspend fun readAtMost(body: ByteReadChannel, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(TRANSFER_CHUNK_BYTES)
        while (out.size() < limit) {
            val n = readIdleBounded(body, buf, minOf(buf.size, limit - out.size())) ?: return null
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /**
     * One read of up to [len] bytes; -1 at the end of the body, null if nothing arrived within
     * the idle timeout or the sender went away. Cancellation of the handler propagates.
     */
    private suspend fun readIdleBounded(from: ByteReadChannel, buf: ByteArray, len: Int): Int? =
        try {
            withTimeoutOrNull(idleTimeoutMs()) { from.readAvailable(buf, 0, len) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    /**
     * Copies [from] to [to], expecting exactly [size] bytes. Returns null on success (flushed),
     * 400 if the body is shorter or longer or the sender stalled or went away, 507 if writing failed.
     */
    private suspend fun copyBody(from: ByteReadChannel, to: OutputStream, size: Long): HttpStatusCode? {
        val buf = ByteArray(TRANSFER_CHUNK_BYTES)
        var total = 0L
        while (true) {
            val n = readIdleBounded(from, buf, buf.size) ?: return HttpStatusCode.BadRequest
            if (n < 0) break
            if (n > size - total) return HttpStatusCode.BadRequest
            try {
                to.write(buf, 0, n)
            } catch (_: IOException) {
                return HttpStatusCode.InsufficientStorage
            }
            total += n
        }
        if (total < size) return HttpStatusCode.BadRequest
        try {
            to.flush()
        } catch (_: IOException) {
            return HttpStatusCode.InsufficientStorage
        }
        return null
    }

    private fun abortQuietly(sink: FileSink) {
        try {
            sink.abort()
        } catch (_: Exception) {
            // Nothing more can be done; the inbox still hears about the failure.
        }
    }
}

/** After a refusal, at most this much of the rest of the body is discarded, ... */
private const val LINGER_BYTES = 16L * 1024 * 1024

/** ... for at most this long (normally the binding limit), before the connection is dropped. */
private const val LINGER_MS = 1_000L

/**
 * Answers [status] and drops the connection. A refusal may leave body bytes unread, and the
 * engine would drain them all (a multi-GB upload from anyone); instead this answers, discards a
 * little so the sender can read the answer before the connection resets, then closes it.
 */
internal suspend fun refuseAndClose(call: ApplicationCall, body: ByteReadChannel, status: HttpStatusCode, text: String? = null) {
    call.response.headers.append(HttpHeaders.Connection, "close")
    try {
        if (text != null) call.respondText(text, status = status) else call.respond(status)
        withTimeoutOrNull(LINGER_MS) { body.discard(LINGER_BYTES) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // The sender is gone already.
    } finally {
        body.cancel()
    }
}

/**
 * The status for a request whose `X-Seam-V` header is [header]: null to go on (absent means 1;
 * 1 is this version), 426 for a higher major version, 400 for anything that is not a version.
 */
internal fun versionStatus(header: String?): HttpStatusCode? {
    if (header == null) return null
    val v = header.trim().toIntOrNull() ?: return HttpStatusCode.BadRequest
    return when {
        v < 1 -> HttpStatusCode.BadRequest
        v > PROTOCOL_VERSION -> HttpStatusCode.UpgradeRequired
        else -> null
    }
}

/** The body of a 426 answer. */
internal fun unsupportedVersionText(header: String?): String =
    "SeamShare protocol version ${header?.trim()} is not supported; this phone speaks version $PROTOCOL_VERSION"
