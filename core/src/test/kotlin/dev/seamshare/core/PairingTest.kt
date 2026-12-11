package dev.seamshare.core

import io.ktor.http.ContentType
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class PairingTest {
    private val clock = FakeClock(1_000_000)
    private val trust = InMemoryTrustStore()
    private val once = OnceGrants(clock)
    private val limiter = PromptLimiter(clock)
    private val prompter = ScriptedPrompter(PairDecision.ALWAYS)

    @Volatile private var visible = true

    @TempDir lateinit var dir: File

    private val serverInfo = PeerInfo("server-id", "Server Phone")
    private val clientInfo = PeerInfo("client-id", "Client Phone")

    private val servers = mutableListOf<SeamServer>()
    private val clients = mutableListOf<SeamClient>()
    private val rawServers = mutableListOf<EmbeddedServer<*, *>>()

    @AfterEach
    fun tearDown() {
        // Every close/stop runs even if an earlier one throws; the first failure is rethrown.
        val steps = clients.map { { it.close() } } + servers.map { { it.stop() } } + rawServers.map { { it.stop(0, 0) } }
        val errors = steps.mapNotNull { runCatching(it).exceptionOrNull() }
        errors.firstOrNull()?.let { first ->
            errors.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    private fun startServer(p: PairPrompter = prompter): Endpoint {
        val server = SeamServer(serverInfo, trust, once, limiter, p, RecordingInbox(dir), { visible }, clock)
        servers += server
        return Endpoint("127.0.0.1", server.start("127.0.0.1"))
    }

    private fun client(info: PeerInfo = clientInfo) = SeamClient(info, clock).also { clients += it }

    private fun pair(target: Endpoint, info: PeerInfo = clientInfo): PairResult =
        runBlocking { client(info).pair(target) }

    /** POSTs [body] to /pair with a plain JDK connection and returns the status code. */
    private fun rawPost(target: Endpoint, body: String): Int {
        val conn = URI("http://${target.host}:${target.port}/pair").toURL().openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            return conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    private fun requestJson(id: String, name: String, pub: String = KeyAgreement().publicKeyB64): String =
        Json.encodeToString(PairRequest.serializer(), PairRequest(id, name, pub))

    private fun publicKeyB64(algorithm: String, init: KeyPairGenerator.() -> Unit): String =
        Base64.getEncoder().encodeToString(
            KeyPairGenerator.getInstance(algorithm).apply(init).generateKeyPair().public.encoded,
        )

    @Test
    fun alwaysGivesBothSidesTheSameSecretAndStoresSender() {
        val target = startServer()

        val r = pair(target)

        assertInstanceOf(PairResult.Allowed::class.java, r)
        r as PairResult.Allowed
        assertTrue(r.always)
        assertEquals(serverInfo, r.peer)
        assertEquals(32, r.secret.size)
        val stored = trust.get(clientInfo.id)!!
        assertEquals(PeerStatus.TRUSTED, stored.status)
        assertEquals(clientInfo.name, stored.name)
        assertTrue(stored.secret!! contentEquals r.secret)
        assertEquals(1, prompter.askCount)
    }

    @Test
    fun onceGrantsButDoesNotStore() {
        prompter.answer = PairDecision.ONCE
        val target = startServer()

        val r = pair(target)

        assertInstanceOf(PairResult.Allowed::class.java, r)
        r as PairResult.Allowed
        assertFalse(r.always)
        assertEquals(serverInfo, r.peer)
        assertNull(trust.get(clientInfo.id))
        assertTrue(once.peek(clientInfo.id)!! contentEquals r.secret)
        assertEquals(1, prompter.askCount)
    }

    @Test
    fun blockIsRememberedAndSecondAttemptNeverPrompts() {
        prompter.answer = PairDecision.BLOCK
        val target = startServer()

        assertSame(PairResult.Blocked, pair(target))
        assertEquals(PeerStatus.BLOCKED, trust.get(clientInfo.id)!!.status)

        // Past the prompt window, so only the block can be what refuses the second attempt.
        clock.now += PromptLimiter.WINDOW_MS
        prompter.answer = PairDecision.ALWAYS
        assertSame(PairResult.Refused, pair(target))
        assertEquals(1, prompter.askCount)
        assertEquals(PeerStatus.BLOCKED, trust.get(clientInfo.id)!!.status)
    }

    @Test
    fun hiddenPhoneRefusesStrangersWithoutPrompt() {
        visible = false
        val target = startServer()

        assertSame(PairResult.Refused, pair(target))
        assertEquals(0, prompter.askCount)
        assertNull(trust.get(clientInfo.id))
    }

    private val oldSecret = ByteArray(32) { 7 }

    /** Asserts the stored entry for the client is still the original trusted one. */
    private fun assertTrustedEntryUnchanged() {
        val stored = trust.get(clientInfo.id)!!
        assertEquals(PeerStatus.TRUSTED, stored.status)
        assertArrayEquals(oldSecret, stored.secret)
        assertEquals("Old Name", stored.name)
    }

    @Test
    fun hiddenPhoneRefusesRequestClaimingTrustedId() {
        trust.trust(clientInfo.id, "Old Name", oldSecret)
        visible = false
        val target = startServer()

        assertSame(PairResult.Refused, pair(target))

        assertEquals(0, prompter.askCount)
        assertTrustedEntryUnchanged()
    }

    @Test
    fun requestClaimingTrustedIdIsPromptedAndUnansweredChangesNothing() {
        trust.trust(clientInfo.id, "Old Name", oldSecret)
        prompter.answer = null
        val target = startServer()

        assertSame(PairResult.NoAnswer, pair(target))
        assertEquals(1, prompter.askCount)
        assertTrustedEntryUnchanged()

        // Rate-limited like any device: a second claim within the window is refused unprompted.
        prompter.answer = PairDecision.ALWAYS
        assertSame(PairResult.Refused, pair(target))
        assertEquals(1, prompter.askCount)
        assertTrustedEntryUnchanged()
    }

    @Test
    fun alwaysForTrustedIdReplacesSecretAndName() {
        trust.trust(clientInfo.id, "Old Name", oldSecret)
        val target = startServer()

        val r = pair(target)

        assertInstanceOf(PairResult.Allowed::class.java, r)
        r as PairResult.Allowed
        assertTrue(r.always)
        assertEquals(1, prompter.askCount)
        val stored = trust.get(clientInfo.id)!!
        assertEquals(PeerStatus.TRUSTED, stored.status)
        assertArrayEquals(r.secret, stored.secret)
        assertFalse(r.secret contentEquals oldSecret)
        assertEquals(clientInfo.name, stored.name)
    }

    @Test
    fun onceForTrustedIdLeavesTrustedEntryAlone() {
        trust.trust(clientInfo.id, "Old Name", oldSecret)
        prompter.answer = PairDecision.ONCE
        val target = startServer()

        val r = pair(target)

        assertInstanceOf(PairResult.Allowed::class.java, r)
        r as PairResult.Allowed
        assertFalse(r.always)
        assertTrustedEntryUnchanged()
        assertArrayEquals(r.secret, once.peek(clientInfo.id))
    }

    @Test
    fun blockClaimingTrustedIdLeavesTrustedEntryAlone() {
        // An impostor using a trusted id must not be able to get the real device blocked or renamed.
        trust.trust(clientInfo.id, "Old Name", oldSecret)
        once.grant(clientInfo.id, ByteArray(32) { 3 }) // an earlier "just this once" under that id
        prompter.answer = PairDecision.BLOCK
        val target = startServer()

        assertSame(PairResult.Blocked, pair(target))

        assertTrustedEntryUnchanged()
        assertNull(once.peek(clientInfo.id))
        val sent = runBlocking {
            client().send(target, oldSecret, ItemMeta(Kind.TEXT, "clip", 2, "text/plain"), ItemBody.Text("hi"))
        }
        assertSame(SendResult.OK, sent)
    }

    @Test
    fun unusableReplyIsRefusedEvenIfValidationThrows() {
        val reply = """{"decision":"ALWAYS","id":"s","name":"S","pub":"${KeyAgreement().publicKeyB64}"}""".toByteArray()

        val r = pairResultOf(reply) { throw java.security.ProviderException("provider failure") }

        assertSame(PairResult.Refused, r)
    }

    @Test
    fun secondRequestWithinAMinuteIsRefused() {
        prompter.answer = null
        val target = startServer()

        assertSame(PairResult.NoAnswer, pair(target))
        assertSame(PairResult.Refused, pair(target))
        assertEquals(1, prompter.askCount)
        assertNull(trust.get(clientInfo.id))
        assertNull(once.peek(clientInfo.id))
    }

    @Test
    fun limiterIsReleasedAfterEachPrompt() {
        prompter.answer = PairDecision.ONCE
        val target = startServer()

        assertInstanceOf(PairResult.Allowed::class.java, pair(target))
        assertInstanceOf(PairResult.Allowed::class.java, pair(target, PeerInfo("other-id", "Other Phone")))
        assertEquals(2, prompter.askCount)
    }

    @Test
    fun limiterIsReleasedWhenThePrompterFails() {
        val calls = AtomicInteger()
        val failingOnce = object : PairPrompter {
            override suspend fun ask(from: PeerInfo): PairDecision? {
                if (calls.incrementAndGet() == 1) throw IllegalStateException("overlay could not be shown")
                return PairDecision.ALWAYS
            }
        }
        val target = startServer(failingOnce)

        assertSame(PairResult.Refused, pair(target))
        assertInstanceOf(PairResult.Allowed::class.java, pair(target, PeerInfo("other-id", "Other Phone")))
        assertEquals(2, calls.get())
    }

    @Test
    fun unreachableTarget() {
        val closedPort = ServerSocket(0).use { it.localPort }

        assertSame(PairResult.Unreachable, pair(Endpoint("127.0.0.1", closedPort)))
    }

    @Test
    fun malformedBodyIs400() {
        val target = startServer()

        assertEquals(400, rawPost(target, "{"))
        assertEquals(0, prompter.askCount)
    }

    @Test
    fun badPublicKeyIs400WithoutPrompt() {
        val target = startServer()
        val rsa = publicKeyB64("RSA") { initialize(2048) }
        val p384 = publicKeyB64("EC") { initialize(ECGenParameterSpec("secp384r1")) }

        assertEquals(400, rawPost(target, requestJson("a", "A", pub = "not base64!")))
        assertEquals(400, rawPost(target, requestJson("b", "B", pub = "")))
        assertEquals(400, rawPost(target, requestJson("c", "C", pub = "AAAA")))
        assertEquals(400, rawPost(target, requestJson("d", "D", pub = rsa)))
        assertEquals(400, rawPost(target, requestJson("e", "E", pub = p384)))
        assertEquals(0, prompter.askCount)
        assertTrue(trust.all().isEmpty())
    }

    @Test
    fun invalidIdOrNameIs400WithoutPrompt() {
        val target = startServer()

        assertEquals(400, rawPost(target, requestJson("", "A")))
        assertEquals(400, rawPost(target, requestJson("   ", "A")))
        assertEquals(400, rawPost(target, requestJson("a", "")))
        assertEquals(400, rawPost(target, requestJson("a", " \t ")))
        assertEquals(400, rawPost(target, requestJson("a\nb", "A")))
        assertEquals(400, rawPost(target, requestJson("a\rb", "A")))
        assertEquals(400, rawPost(target, requestJson("a", "A\nB")))
        assertEquals(400, rawPost(target, requestJson("a", "A\rB")))
        assertEquals(400, rawPost(target, requestJson("x".repeat(65), "A")))
        assertEquals(400, rawPost(target, requestJson("a", "n".repeat(65))))
        assertEquals(400, rawPost(target, """{"id":"a","name":"A"}"""))
        assertEquals(0, prompter.askCount)

        assertEquals(200, rawPost(target, requestJson("x".repeat(64), "n".repeat(64))))
        assertEquals(1, prompter.askCount)
    }

    @Test
    fun bodyOver8KiBIs400() {
        val target = startServer()
        val json = requestJson("a", "A")
        val padded = json + " ".repeat(8 * 1024 + 1 - json.length)

        assertEquals(400, rawPost(target, padded))
        assertEquals(0, prompter.askCount)
    }

    @Test
    fun clientTreatsMalformedResponseAsRefused() {
        assertSame(PairResult.Refused, pair(fakeServer("{")))
        assertSame(PairResult.Refused, pair(fakeServer("""{"decision":"ALWAYS","id":"s","name":"S","pub":"AAAA"}""")))
        assertSame(PairResult.Refused, pair(fakeServer("""{"decision":"ALWAYS","id":"","name":"S","pub":"${KeyAgreement().publicKeyB64}"}""")))
    }

    @Test
    fun clientSecretMatchesForAFakeServerThatAgreesProperly() {
        // Guards clientTreatsMalformedResponseAsRefused: a well-formed reply from the same fake is accepted.
        val serverKey = KeyAgreement()
        val target = fakeServer("""{"decision":"ONCE","id":"s","name":"S","pub":"${serverKey.publicKeyB64}"}""")

        val r = pair(target)

        assertInstanceOf(PairResult.Allowed::class.java, r)
        r as PairResult.Allowed
        assertEquals(PeerInfo("s", "S"), r.peer)
        assertFalse(r.always)
        assertArrayEquals(serverKey.secretWith(lastRequestPub!!), r.secret)
    }

    @Volatile private var lastRequestPub: String? = null

    /** A server that answers every /pair with 200 and [body], recording the sender's public key. */
    private fun fakeServer(body: String): Endpoint {
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                post("/pair") {
                    val text = call.receiveText()
                    lastRequestPub = Json.decodeFromString(PairRequest.serializer(), text).pub
                    call.respondText(body, ContentType.Application.Json)
                }
            }
        }
        rawServers += server
        server.start(wait = false)
        val port = runBlocking { server.engine.resolvedConnectors().first().port }
        return Endpoint("127.0.0.1", port)
    }
}
