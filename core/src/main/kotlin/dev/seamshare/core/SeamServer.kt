package dev.seamshare.core

import io.ktor.http.ContentType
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
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.runBlocking
import kotlinx.io.readByteArray
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import java.nio.charset.CharacterCodingException
import java.security.GeneralSecurityException

/** Largest `/pair` request body accepted, in bytes. */
internal const val MAX_PAIR_BODY = 8 * 1024

/** Longest device id or name accepted on the wire, in chars. */
internal const val MAX_PEER_FIELD = 64

/** The phone's HTTP endpoint for other phones: `POST /pair` and `POST /send`. */
class SeamServer(private val self: PeerInfo, private val trust: TrustStore, private val once: OnceGrants,
    private val limiter: PromptLimiter, private val prompter: PairPrompter, inbox: Inbox,
    private val visibleToNew: () -> Boolean, clock: Clock) {

    private var server: EmbeddedServer<*, *>? = null

    /** Names given at `/pair` by senders granted "just this once", keyed by id. */
    private val onceNames = OnceNames(clock)

    /** How long `/send` waits for the next body bytes before giving up on a silent sender. */
    @Volatile internal var receiveIdleTimeoutMs: Long = RECEIVE_IDLE_TIMEOUT_MS

    private val sendRoute = SendRoute(trust, once, onceNames, inbox, clock) { receiveIdleTimeoutMs }

    /** Binds an ephemeral port on [host] and returns it. Throws if already started. */
    @Synchronized
    fun start(host: String = "0.0.0.0"): Int {
        check(server == null) { "SeamServer already started" }
        val s = embeddedServer(CIO, port = 0, host = host) {
            routing {
                post("/pair") { handlePair(call) }
                post("/send") { sendRoute.handle(call) }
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

    private suspend fun handlePair(call: ApplicationCall) {
        val body = call.receiveChannel().readBuffer(MAX_PAIR_BODY + 1L).readByteArray()
        val req = parsePairRequest(body)
        val keys = KeyAgreement()
        val secret = req?.let { keys.secretWithOrNull(it.pub) }
        if (req == null || secret == null) return call.respond(HttpStatusCode.BadRequest)

        // Ids are public, so a request claiming a TRUSTED id proves nothing: it is prompted and
        // rate-limited like any other, and the stored entry changes only on the user's answer.
        if (trust.get(req.id)?.status == PeerStatus.BLOCKED) return call.respond(HttpStatusCode.Forbidden)
        if (!visibleToNew()) return call.respond(HttpStatusCode.Forbidden)
        if (!limiter.tryAcquire(req.id)) return call.respond(HttpStatusCode.TooManyRequests)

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
internal fun isValidPeerField(s: String): Boolean =
    s.isNotBlank() && s.length <= MAX_PEER_FIELD && '\n' !in s && '\r' !in s

/** [KeyAgreement.secretWith], or null when the peer's key is malformed or not a P-256 key. */
internal fun KeyAgreement.secretWithOrNull(peerPublicKeyB64: String): ByteArray? =
    try {
        secretWith(peerPublicKeyB64)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: GeneralSecurityException) { // InvalidKeySpecException, InvalidKeyException
        null
    }
