package dev.seamshare.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.http.path
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.io.readByteArray
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.Base64

sealed interface PairResult {
    data class Allowed(val peer: PeerInfo, val secret: ByteArray, val always: Boolean) : PairResult
    object Blocked : PairResult; object Refused : PairResult      // Refused covers 403 and other refusals
    /** 429: the other phone is asking about another device, or was asked about this one within the last minute. */
    object Busy : PairResult
    object NoAnswer : PairResult; object Unreachable : PairResult
}

/** What to send: [Text] for kinds `TEXT`/`LINK`, [Stream] (exactly `meta.size` bytes) for the others. */
sealed interface ItemBody {
    data class Text(val text: String) : ItemBody

    /** [open] is called at most once per send, when the upload starts; the stream is always closed. */
    class Stream(val open: () -> InputStream) : ItemBody
}

enum class SendResult { OK, REJECTED, FAILED }     // REJECTED = 401/403, FAILED = network, timeout, 5xx

/**
 * Turns a received 200 `/pair` reply into a result. [secretWith] derives the shared secret from
 * the server's public key (null if the key is unusable). A reply that was received but cannot be
 * used is [PairResult.Refused], even if checking it throws unexpectedly (e.g. a crypto provider's
 * [java.security.ProviderException]).
 */
internal fun pairResultOf(body: ByteArray, secretWith: (String) -> ByteArray?): PairResult {
    if (body.size > MAX_PAIR_BODY) return PairResult.Refused
    val res = decodeOrNull(body, PairResponse.serializer()) ?: return PairResult.Refused
    if (!isValidPeerField(res.id) || !isValidPeerField(res.name)) return PairResult.Refused
    if (res.decision == PairDecision.BLOCK) return PairResult.Blocked
    val secret = try {
        secretWith(res.pub)
    } catch (_: RuntimeException) {
        null
    } ?: return PairResult.Refused
    return PairResult.Allowed(PeerInfo(res.id, res.name), secret, always = res.decision == PairDecision.ALWAYS)
}

/** Talks to other phones' [SeamServer]s. */
class SeamClient(private val self: PeerInfo, private val clock: Clock) {
    private val http = HttpClient(CIO) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) { connectTimeoutMillis = CONNECT_TIMEOUT_MS }
    }

    private val random = SecureRandom()

    /**
     * Asks [target] to pair; returns once its user has answered. Never throws for network or
     * protocol errors. On [PairResult.Allowed] with `always`, storing the peer is the caller's job.
     */
    suspend fun pair(target: Endpoint): PairResult {
        val keys = KeyAgreement()
        val request = WireJson.encodeToString(PairRequest.serializer(), PairRequest(self.id, self.name, keys.publicKeyB64))
        return try {
            http.preparePost {
                seamUrl(target, Routes.PAIR)
                timeout { requestTimeoutMillis = PAIR_RESPONSE_TIMEOUT_MS }
                header(SeamHeaders.VERSION, PROTOCOL_VERSION.toString())
                contentType(ContentType.Application.Json)
                setBody(request)
            }.execute { response -> // streams the reply: at most MAX_PAIR_BODY + 1 bytes are read
                when (response.status) {
                    HttpStatusCode.OK -> {
                        val body = response.bodyAsChannel().readBuffer(MAX_PAIR_BODY + 1L).readByteArray()
                        pairResultOf(body, keys::secretWithOrNull)
                    }
                    HttpStatusCode.RequestTimeout -> PairResult.NoAnswer
                    HttpStatusCode.TooManyRequests -> PairResult.Busy
                    else -> PairResult.Refused
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is HttpRequestTimeoutException) PairResult.NoAnswer else PairResult.Unreachable
        }
    }

    /**
     * Sends one item to [target], signed with the pairing [secret]. The body is streamed, never
     * held in memory whole. [onProgress] gets the running byte total (monotonic, at most once per
     * 64 KiB chunk, last `(total, total)`); it runs on Ktor's request-writer coroutine, not in the
     * caller's context, so UI code must switch to the main thread itself. It should return quickly.
     * Never throws for network or protocol errors;
     * cancelling the caller stops the upload. [body] must match `meta.kind` (see [ItemBody]).
     */
    suspend fun send(
        target: Endpoint,
        secret: ByteArray,
        meta: ItemMeta,
        body: ItemBody,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ): SendResult {
        require((body is ItemBody.Text) == meta.kind.isText) { "${body::class.simpleName} body for kind ${meta.kind}" }
        return try {
            val metaB64 = b64url(WireJson.encodeToString(ItemMeta.serializer(), meta).toByteArray(Charsets.UTF_8))
            val ts = clock.nowMs()
            val nonce = b64url(ByteArray(NONCE_BYTES).also(random::nextBytes))
            val sig = Signer.sign(secret, self.id, ts, nonce, metaB64)
            val content = when (body) {
                is ItemBody.Text -> {
                    val json = WireJson.encodeToString(TextBody.serializer(), TextBody(body.text)).toByteArray(Charsets.UTF_8)
                    Upload(ContentType.Application.Json, json.size.toLong(), { ByteArrayInputStream(json) }, onProgress)
                }
                is ItemBody.Stream -> Upload(ContentType.Application.OctetStream, meta.size, body.open, onProgress)
            }
            http.preparePost {
                seamUrl(target, Routes.SEND)
                timeout {
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS // big files take long
                    socketTimeoutMillis = SEND_IDLE_TIMEOUT_MS
                }
                header(SeamHeaders.VERSION, PROTOCOL_VERSION.toString())
                header(SeamHeaders.ID, self.id)
                header(SeamHeaders.TS, ts.toString())
                header(SeamHeaders.NONCE, nonce)
                header(SeamHeaders.META, metaB64)
                header(SeamHeaders.SIG, sig)
                setBody(content)
            }.execute { response -> // streams the response: its body is never buffered
                when (response.status.value) {
                    200 -> SendResult.OK
                    401, 403 -> SendResult.REJECTED
                    else -> SendResult.FAILED
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            SendResult.FAILED
        }
    }

    fun close() {
        http.close()
    }

    private fun HttpRequestBuilder.seamUrl(target: Endpoint, route: String) {
        url {
            protocol = URLProtocol.HTTP
            host = target.host
            port = target.port
            path(route.removePrefix("/"))
        }
    }

    /**
     * A request body of exactly [contentLength] bytes read from [open] in chunks of up to 64 KiB.
     * A source that ends early or runs long fails the upload rather than sending a wrong length.
     */
    private class Upload(
        override val contentType: ContentType,
        override val contentLength: Long,
        private val open: () -> InputStream,
        private val onProgress: (sent: Long, total: Long) -> Unit,
    ) : OutgoingContent.WriteChannelContent() {
        override suspend fun writeTo(channel: ByteWriteChannel) {
            open().use { input ->
                val buf = ByteArray(TRANSFER_CHUNK_BYTES)
                var sent = 0L
                while (true) {
                    // Interruptible, so cancelling the send also stops a read that blocks.
                    val n = runInterruptible(Dispatchers.IO) { input.readChunk(buf) }
                    if (n == 0) break
                    if (n > contentLength - sent) throw IOException("source is longer than meta.size")
                    channel.writeFully(buf, 0, n)
                    sent += n
                    onProgress(sent, contentLength)
                }
                if (sent < contentLength) throw IOException("source is shorter than meta.size")
                if (contentLength == 0L) onProgress(0, 0)
            }
        }

        /** Fills [buf] unless the stream ends first; returns the count, 0 only at the end. */
        private fun InputStream.readChunk(buf: ByteArray): Int {
            var n = 0
            while (n < buf.size) {
                val r = read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            return n
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000L
        const val PAIR_RESPONSE_TIMEOUT_MS = 70_000L
        const val SEND_IDLE_TIMEOUT_MS = 30_000L
        const val NONCE_BYTES = 16

        fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
