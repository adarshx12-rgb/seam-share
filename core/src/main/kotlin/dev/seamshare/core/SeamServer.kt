package dev.seamshare.core

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import java.nio.charset.CharacterCodingException
import java.security.GeneralSecurityException
import java.security.PublicKey

/** The phone's HTTP endpoint for other phones: `POST /pair` and `POST /send`. */
class SeamServer(private val self: PeerInfo, private val trust: TrustStore, private val once: OnceGrants,
    private val limiter: PromptLimiter, private val prompter: PairPrompter, inbox: Inbox,
    private val visibleToNew: () -> Boolean, clock: Clock) {

    private var server: EmbeddedServer<*, *>? = null

    /** Names given at `/pair` by senders granted "just this once", keyed by id. */
    private val onceNames = OnceNames(clock)

    /** How long `/send` waits for the next body bytes before giving up on a silent sender. */
    @Volatile internal var receiveIdleTimeoutMs: Long = RECEIVE_IDLE_TIMEOUT_MS

    /** How long `/pair` waits for its whole request body. */
    @Volatile internal var pairBodyTimeoutMs: Long = PAIR_BODY_TIMEOUT_MS

    /** Makes this side's key pair for an answered request; counted in tests. */
    @Volatile internal var newKeyAgreement: () -> KeyAgreement = ::KeyAgreement

    private val sendRoute = SendRoute(trust, once, onceNames, inbox, clock) { receiveIdleTimeoutMs }

    /** Binds an ephemeral port on [host] and returns it. Throws if already started. */
    @Synchronized
    fun start(host: String = "0.0.0.0"): Int {
        check(server == null) { "SeamServer already started" }
        val s = embeddedServer(CIO, port = 0, host = host) {
            routing {
                post(Routes.PAIR) { handlePair(call) }
                post(Routes.SEND) { sendRoute.handle(call) }
            }
        }
        s.start(wait = false)
        server = s
        return try {
            runBlocking { s.engine.resolvedConnectors().first().port }
        } catch (e: Throwable) {
            stop()
            throw e
        }
    }

    /** Stops the server; does nothing if it is not running. */
    @Synchronized
    fun stop() {
        server?.stop(gracePeriodMillis = 100, timeoutMillis = 500)
        server = null
    }

    /**
     * `POST /pair`. The body is read within [pairBodyTimeoutMs] and at most [MAX_PAIR_BODY] of it
     * (more is refused, the connection dropped); every cheap check (version, fields, blocked,
     * hidden, the peer's key, the prompt limiter) runs before this side makes a key pair.
     */
    private suspend fun handlePair(call: ApplicationCall) {
        val channel = call.receiveChannel()
        val version = call.request.headers[SeamHeaders.VERSION]
        versionStatus(version)?.let { status ->
            val why = if (status == HttpStatusCode.UpgradeRequired) unsupportedVersionText(version) else null
            return refuseAndClose(call, channel, status, why)
        }
        val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declared != null && declared > MAX_PAIR_BODY) return refuseAndClose(call, channel, HttpStatusCode.PayloadTooLarge)
        val body = readPairBody(channel) ?: return refuseAndClose(call, channel, HttpStatusCode.BadRequest)
        if (body.size > MAX_PAIR_BODY) return refuseAndClose(call, channel, HttpStatusCode.PayloadTooLarge)
        val req = parsePairRequest(body) ?: return call.respond(HttpStatusCode.BadRequest)

        // Ids are public, so a request claiming a TRUSTED id proves nothing: it is prompted and
        // rate-limited like any other, and the stored entry changes only on the user's answer.
        if (trust.get(req.id)?.status == PeerStatus.BLOCKED) return call.respond(HttpStatusCode.Forbidden)
        if (!visibleToNew()) return call.respond(HttpStatusCode.Forbidden)
        val peerKey = decodePeerPublicKeyOrNull(req.pub) ?: return call.respond(HttpStatusCode.BadRequest)
        if (!limiter.tryAcquire(req.id)) return call.respond(HttpStatusCode.TooManyRequests)

        val keys: KeyAgreement
        val secret: ByteArray
        try {
            keys = newKeyAgreement()
            secret = keys.secretWith(peerKey)
        } catch (e: CancellationException) {
            limiter.release()
            throw e
        } catch (_: Exception) { // the key decoded but the agreement still failed
            limiter.release()
            return call.respond(HttpStatusCode.BadRequest)
        }

        val decision = try {
            prompter.ask(PeerInfo(req.id, req.name))
        } finally {
            limiter.release()
        }
        when (decision) {
            null -> call.respond(HttpStatusCode.RequestTimeout)
            PairDecision.BLOCK -> {
                // The id is not authenticated here: a request claiming a TRUSTED id may be an
                // impostor, who must not get the real device blocked or renamed.
                if (trust.get(req.id)?.status != PeerStatus.TRUSTED) trust.block(req.id, req.name)
                once.consume(req.id) // a block beats any "just this once" given earlier
                onceNames.drop(req.id)
                call.answer(PairDecision.BLOCK, "")
            }
            PairDecision.ONCE -> {
                once.grant(req.id, secret)
                onceNames.put(req.id, req.name)
                call.answer(PairDecision.ONCE, keys.publicKeyB64)
            }
            PairDecision.ALWAYS -> {
                trust.trust(req.id, req.name, secret)
                call.answer(PairDecision.ALWAYS, keys.publicKeyB64)
            }
        }
    }

    private suspend fun ApplicationCall.answer(decision: PairDecision, pub: String) =
        respondText(
            WireJson.encodeToString(PairResponse.serializer(), PairResponse(decision, self.id, self.name, pub)),
            ContentType.Application.Json,
        )

    /** The whole body, at most [MAX_PAIR_BODY] + 1 bytes of it; null if it does not come in time. */
    private suspend fun readPairBody(channel: ByteReadChannel): ByteArray? =
        try {
            withTimeoutOrNull(pairBodyTimeoutMs) { channel.readBuffer(MAX_PAIR_BODY + 1L).readByteArray() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { // the sender went away
            null
        }

    private fun parsePairRequest(body: ByteArray): PairRequest? {
        if (body.size > MAX_PAIR_BODY) return null
        val req = decodeOrNull(body, PairRequest.serializer()) ?: return null
        return req.takeIf { isValidPeerField(it.id) && isValidPeerField(it.name) }
    }
}

/** JSON for `/pair` bodies; unknown keys are ignored so later versions can add fields. */
internal val WireJson = Json { ignoreUnknownKeys = true }

/** Strict UTF-8 then JSON; null for anything malformed. */
internal fun <T> decodeOrNull(bytes: ByteArray, serializer: DeserializationStrategy<T>): T? =
    try {
        WireJson.decodeFromString(serializer, bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: CharacterCodingException) {
        null
    } catch (_: IllegalArgumentException) { // includes SerializationException
        null
    }

/** A device id or name: 1..[MAX_PEER_FIELD] chars, not blank, no line breaks. */
fun isValidPeerField(s: String): Boolean =
    s.isNotBlank() && s.length <= MAX_PEER_FIELD && '\n' !in s && '\r' !in s

/** [decodePeerPublicKey], or null when the key is malformed or not a P-256 key. */
internal fun decodePeerPublicKeyOrNull(b64: String): PublicKey? =
    try {
        decodePeerPublicKey(b64)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: GeneralSecurityException) {
        null
    }

/** [KeyAgreement.secretWith], or null when the peer's key is malformed or not a P-256 key. */
internal fun KeyAgreement.secretWithOrNull(peerPublicKeyB64: String): ByteArray? =
    try {
        secretWith(peerPublicKeyB64)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: GeneralSecurityException) { // InvalidKeySpecException, InvalidKeyException
        null
    }
