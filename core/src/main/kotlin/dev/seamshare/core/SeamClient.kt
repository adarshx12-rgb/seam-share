package dev.seamshare.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.path
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.readByteArray

sealed interface PairResult {
    data class Allowed(val peer: PeerInfo, val secret: ByteArray, val always: Boolean) : PairResult
    object Blocked : PairResult; object Refused : PairResult      // Refused covers 403/429
    object NoAnswer : PairResult; object Unreachable : PairResult
}

/** Talks to other phones' [SeamServer]s. */
class SeamClient(private val self: PeerInfo, private val clock: Clock) {
    private val http = HttpClient(CIO) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) { connectTimeoutMillis = CONNECT_TIMEOUT_MS }
    }

    /**
     * Asks [target] to pair; returns once its user has answered. Never throws for network or
     * protocol errors. On [PairResult.Allowed] with `always`, storing the peer is the caller's job.
     */
    suspend fun pair(target: Endpoint): PairResult {
        val keys = KeyAgreement()
        val request = WireJson.encodeToString(PairRequest.serializer(), PairRequest(self.id, self.name, keys.publicKeyB64))
        return try {
            val response = http.post {
                url {
                    protocol = io.ktor.http.URLProtocol.HTTP
                    host = target.host
                    port = target.port
                    path("pair")
                }
                timeout { requestTimeoutMillis = PAIR_RESPONSE_TIMEOUT_MS }
                contentType(ContentType.Application.Json)
                setBody(request)
            }
            when (response.status) {
                HttpStatusCode.OK -> {
                    val body = response.bodyAsChannel().readBuffer(MAX_PAIR_BODY + 1L).readByteArray()
                    allowedOrRefused(keys, body)
                }
                HttpStatusCode.RequestTimeout -> PairResult.NoAnswer
                else -> PairResult.Refused
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is HttpRequestTimeoutException) PairResult.NoAnswer else PairResult.Unreachable
        }
    }

    fun close() {
        http.close()
    }

    private fun allowedOrRefused(keys: KeyAgreement, body: ByteArray): PairResult {
        if (body.size > MAX_PAIR_BODY) return PairResult.Refused
        val res = decodeOrNull(body, PairResponse.serializer()) ?: return PairResult.Refused
        if (!isValidPeerField(res.id) || !isValidPeerField(res.name)) return PairResult.Refused
        if (res.decision == PairDecision.BLOCK) return PairResult.Blocked
        val secret = keys.secretWithOrNull(res.pub) ?: return PairResult.Refused
        return PairResult.Allowed(PeerInfo(res.id, res.name), secret, always = res.decision == PairDecision.ALWAYS)
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000L
        const val PAIR_RESPONSE_TIMEOUT_MS = 70_000L
    }
}
