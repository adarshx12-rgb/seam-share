package dev.seamshare.core

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.discard
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import java.io.IOException
import java.io.OutputStream
import java.util.Base64

/** Header names of `POST /send`. */
internal object SeamHeaders {
    const val ID = "X-Seam-Id"
    const val TS = "X-Seam-Ts"
    const val NONCE = "X-Seam-Nonce"
    const val META = "X-Seam-Meta"
    const val SIG = "X-Seam-Sig"
}

/** Longest `X-Seam-Meta` value accepted, in chars. */
internal const val MAX_META_HEADER = 4 * 1024

/** Longest `X-Seam-Id` or `X-Seam-Nonce` value accepted, in chars. */
internal const val MAX_HEADER_TOKEN = 64

/** Largest accepted difference between the sender's timestamp and this phone's clock. */
internal const val MAX_CLOCK_SKEW_MS = 300_000L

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
        const val WINDOW_MS = 600_000L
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
        names.values.removeIf { now - it.at > OnceGrants.TTL_MS }
    }
}

/** `POST /send`: authenticates a signed item and streams it into the [Inbox]. */
internal class SendRoute(
    private val trust: TrustStore,
    private val once: OnceGrants,
    private val onceNames: OnceNames,
    private val inbox: Inbox,
    private val clock: Clock,
) {
    private val nonces = NonceMemory(clock)

    private companion object {
        /** After a refusal, at most this much of the rest of the body is discarded, ... */
        const val LINGER_BYTES = 1024L * 1024
        /** ... for at most this long, before the connection is dropped. */
        const val LINGER_MS = 1_000L
    }

    suspend fun handle(call: ApplicationCall) {
        val body = call.receiveChannel() // only a handle: nothing is read until receive()
        val status = process(call, body)
        if (status == HttpStatusCode.OK) return call.respond(status)

        // A refusal may leave body bytes unread. The engine would drain them all (a multi-GB
        // upload from anyone); instead answer, discard a little so the sender can read the answer
        // before the connection resets, then drop the connection.
        call.response.headers.append(HttpHeaders.Connection, "close")
        try {
            call.respond(status)
            withTimeoutOrNull(LINGER_MS) { body.discard(LINGER_BYTES) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The sender is gone already.
        } finally {
            body.cancel()
        }
    }

    private suspend fun process(call: ApplicationCall, body: ByteReadChannel): HttpStatusCode {
        // Everything up to receive() is decided from headers alone; the body is not touched.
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
        val onceName = onceNames.get(req.id)
        val from = PeerInfo(req.id, known?.name ?: onceName?.name ?: req.id)
        if (!viaOnce) return receive(call, body, from, req.meta)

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
            if (delivered) {
                onceName?.let { onceNames.drop(req.id, it) }
            } else {
                once.restore(req.id, taken) // failed or cancelled: the grant is not used up
            }
        }
    }

    private fun isFresh(ts: Long): Boolean {
        val now = clock.nowMs()
        return ts >= now - MAX_CLOCK_SKEW_MS && ts <= now + MAX_CLOCK_SKEW_MS
    }

    private suspend fun receive(call: ApplicationCall, body: ByteReadChannel, from: PeerInfo, meta: ItemMeta) =
        if (meta.kind.isText) receiveText(call, body, from, meta) else receiveFile(body, from, meta)

    private suspend fun receiveText(call: ApplicationCall, body: ByteReadChannel, from: PeerInfo, meta: ItemMeta): HttpStatusCode {
        val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declared != null && declared > MAX_TEXT_BYTES) return HttpStatusCode.PayloadTooLarge
        val bytes = try {
            body.readBuffer(MAX_TEXT_BYTES + 1L).readByteArray()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { // the sender went away mid-body
            return HttpStatusCode.BadRequest
        }
        if (bytes.size > MAX_TEXT_BYTES) return HttpStatusCode.PayloadTooLarge
        val text = decodeOrNull(bytes, TextBody.serializer())?.text ?: return HttpStatusCode.BadRequest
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
     * only on success and aborted on every other path, including cancellation and disconnects;
     * [Inbox.failed] is called whenever the file was not delivered.
     */
    private suspend fun receiveFile(body: ByteReadChannel, from: PeerInfo, meta: ItemMeta): HttpStatusCode =
        withContext(Dispatchers.IO) {
            val sink = try {
                inbox.openFile(from, meta)
            } catch (_: IOException) {
                inbox.failed(from, meta)
                return@withContext HttpStatusCode.InsufficientStorage
            }
            var commitCalled = false
            var committed = false
            try {
                val problem = copyBody(body, sink.out, meta.size)
                if (problem != null) return@withContext problem
                commitCalled = true
                sink.commit()
                committed = true
                HttpStatusCode.OK
            } catch (_: IOException) { // only commit() gets here; copyBody maps its own I/O errors
                HttpStatusCode.InsufficientStorage
            } finally {
                if (!committed) {
                    if (!commitCalled) abortQuietly(sink)
                    inbox.failed(from, meta)
                }
            }
        }

    /**
     * Copies [from] to [to], expecting exactly [size] bytes. Returns null on success (flushed),
     * 400 if the body is shorter or longer or the sender went away, 507 if writing failed.
     */
    private suspend fun copyBody(from: ByteReadChannel, to: OutputStream, size: Long): HttpStatusCode? {
        val buf = ByteArray(TRANSFER_CHUNK_BYTES)
        var total = 0L
        while (true) {
            val n = try {
                from.readAvailable(buf, 0, buf.size)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return HttpStatusCode.BadRequest
            }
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
