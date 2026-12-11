package dev.seamshare.core

import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.random.Random

class SendTest {
    private val clock = FakeClock(1_700_000_000_000)
    private val trust = InMemoryTrustStore()
    private val once = OnceGrants(clock)
    private val limiter = PromptLimiter(clock)
    private val prompter = ScriptedPrompter(PairDecision.ALWAYS)

    @TempDir lateinit var dir: File
    private lateinit var inboxDir: File
    private lateinit var inbox: RecordingInbox

    private val serverInfo = PeerInfo("server-id", "Server Phone")
    private val clientInfo = PeerInfo("client-id", "Client Phone")
    private val secret = ByteArray(32) { (it * 7).toByte() }

    private val servers = mutableListOf<SeamServer>()
    private val clients = mutableListOf<SeamClient>()
    private val rawServers = mutableListOf<EmbeddedServer<*, *>>()

    @BeforeEach
    fun setUp() {
        inboxDir = File(dir, "inbox").apply { mkdirs() }
        inbox = RecordingInbox(inboxDir)
    }

    @AfterEach
    fun tearDown() {
        // Every close/stop runs even if an earlier one throws; the first failure is rethrown.
        val steps = clients.map { { it.close() } } + servers.map { { it.stop() } } + rawServers.map { { it.stop(0, 0) } }
        val errors = steps.mapNotNull { runCatching(it).exceptionOrNull() }
        errors.firstOrNull()?.let { first ->
            errors.drop(1).forEach(first::addSuppressed)
            throw first
        }
        // Whatever happened in the test, no sink may be left neither committed nor aborted.
        eventually { inbox.unsettledSinks == 0 }
    }

    // ---- set-up helpers -------------------------------------------------------------------

    private fun startServer(receiveIdleMs: Long? = null): Endpoint {
        val server = SeamServer(serverInfo, trust, once, limiter, prompter, inbox, { true }, clock)
        receiveIdleMs?.let { server.receiveIdleTimeoutMs = it }
        servers += server
        return Endpoint("127.0.0.1", server.start("127.0.0.1"))
    }

    private fun client(info: PeerInfo = clientInfo, c: Clock = clock) = SeamClient(info, c).also { clients += it }

    private fun trustClient(name: String = clientInfo.name) = trust.trust(clientInfo.id, name, secret)

    private fun send(
        target: Endpoint,
        meta: ItemMeta,
        body: ItemBody,
        key: ByteArray = secret,
        sender: SeamClient = client(),
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): SendResult = runBlocking { sender.send(target, key, meta, body, onProgress) }

    private fun sendText(target: Endpoint, text: String, key: ByteArray = secret, sender: SeamClient = client()) =
        send(target, textMeta(text), ItemBody.Text(text), key, sender)

    private fun textMeta(text: String, kind: Kind = Kind.TEXT) =
        ItemMeta(kind, "clipboard", text.toByteArray(Charsets.UTF_8).size.toLong(), "text/plain")

    private fun fileMeta(size: Long, name: String = "photo.jpg") =
        ItemMeta(Kind.FILE, name, size, "application/octet-stream")

    private fun bytesBody(bytes: ByteArray) = ItemBody.Stream { ByteArrayInputStream(bytes) }

    private fun encodeMeta(meta: ItemMeta): String =
        b64url(Json.encodeToString(ItemMeta.serializer(), meta).toByteArray(Charsets.UTF_8))

    private fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun newNonce(): String = b64url(ByteArray(16).also { SecureRandom().nextBytes(it) })

    private fun textJson(text: String): ByteArray =
        Json.encodeToString(TextBody.serializer(), TextBody(text)).toByteArray(Charsets.UTF_8)

    /** The headers [SeamClient.send] would send, signed with [key]. */
    private fun signedHeaders(
        meta: ItemMeta,
        id: String = clientInfo.id,
        key: ByteArray = secret,
        ts: Long = clock.now,
        nonce: String = newNonce(),
        metaB64: String = encodeMeta(meta),
    ): MutableMap<String, String> = linkedMapOf(
        "X-Seam-Id" to id,
        "X-Seam-Ts" to ts.toString(),
        "X-Seam-Nonce" to nonce,
        "X-Seam-Meta" to metaB64,
        "X-Seam-Sig" to Signer.sign(key, id, ts, nonce, metaB64),
    )

    /**
     * POSTs to /send over a plain socket and returns the response status. The body is written on
     * another thread (write errors ignored), so a server that answers without reading it is fine.
     * [contentLength] null sends the body chunked; [endEarly] half-closes after the body.
     */
    private fun rawSend(
        target: Endpoint,
        headers: Map<String, String>,
        body: ByteArray = ByteArray(0),
        contentType: String = "application/octet-stream",
        contentLength: Long? = body.size.toLong(),
        endEarly: Boolean = false,
    ): Int = Socket(target.host, target.port).use { s ->
        s.soTimeout = 5_000
        val head = buildString {
            append("POST /send HTTP/1.1\r\nHost: ${target.host}:${target.port}\r\nConnection: close\r\n")
            headers.forEach { (k, v) -> append("$k: $v\r\n") }
            append("Content-Type: $contentType\r\n")
            if (contentLength != null) append("Content-Length: $contentLength\r\n") else append("Transfer-Encoding: chunked\r\n")
            append("\r\n")
        }
        val writer = thread {
            try {
                val out = s.getOutputStream()
                out.write(head.toByteArray(Charsets.ISO_8859_1))
                if (contentLength != null) {
                    out.write(body)
                } else {
                    if (body.isNotEmpty()) out.write("${body.size.toString(16)}\r\n".toByteArray() + body + "\r\n".toByteArray())
                    if (!endEarly) out.write("0\r\n\r\n".toByteArray())
                }
                out.flush()
                if (endEarly) s.shutdownOutput()
            } catch (_: IOException) {
                // The server may answer and close before reading everything.
            }
        }
        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
        val statusLine = reader.readLine()
        assertNotNull(statusLine, "no response")
        lastResponseHeaders = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        writer.join(5_000)
        statusLine.split(' ')[1].toInt()
    }

    /** Header lines of the last [rawSend] response. */
    private var lastResponseHeaders: List<String> = emptyList()

    private fun assertConnectionClosed() =
        assertTrue(lastResponseHeaders.any { it.equals("Connection: close", ignoreCase = true) }, "$lastResponseHeaders")

    /** Waits until the server has opened [count] sinks (and so is reading the last body). */
    private fun awaitSinkOpened(count: Int = 1) = eventually { inbox.metas.size >= count }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun eventually(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (!cond()) {
            if (System.nanoTime() > end) {
                fail<Unit>(
                    "condition not met within $timeoutMs ms (opened ${inbox.metas.size}, aborted ${inbox.aborted}, " +
                        "failed ${inbox.failedCount}, unsettled ${inbox.unsettledSinks})",
                )
            }
            Thread.sleep(10)
        }
    }

    /**
     * Wraps [inner]; records closing; returns at most [maxRead] per read; after [failAfter] bytes
     * runs [beforeFail] and then throws.
     */
    private class TrackedStream(
        private val inner: InputStream,
        private val failAfter: Long = Long.MAX_VALUE,
        private val maxRead: Int = Int.MAX_VALUE,
        private val beforeFail: () -> Unit = {},
    ) : InputStream() {
        @Volatile var closed = false
        private var read = 0L

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (read >= failAfter) {
                beforeFail()
                throw IOException("source vanished")
            }
            val allowed = minOf(len.toLong(), maxRead.toLong(), failAfter - read).toInt()
            val n = inner.read(b, off, allowed)
            if (n > 0) read += n
            return n
        }

        override fun close() {
            closed = true
            inner.close()
        }
    }

    @Volatile private var captured: Pair<Map<String, String>, ByteArray>? = null

    /** A /send endpoint that answers every request with [status], capturing the last request. */
    private fun fakeServer(status: Int): Endpoint {
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                post("/send") {
                    val body = call.receiveChannel().readBuffer().readByteArray()
                    val headers = call.request.headers.entries()
                        .filter { it.key.startsWith("X-Seam-", ignoreCase = true) || it.key.equals("Content-Type", true) }
                        .associate { it.key to it.value.single() }
                    captured = headers to body
                    call.respond(HttpStatusCode.fromValue(status))
                }
            }
        }
        rawServers += server
        server.start(wait = false)
        val port = runBlocking { server.engine.resolvedConnectors().first().port }
        return Endpoint("127.0.0.1", port)
    }

    // ---- the brief's tests -----------------------------------------------------------------

    @Test
    fun trustedTextArrives() {
        trustClient()
        val target = startServer()

        assertEquals(SendResult.OK, sendText(target, "meet at 6, gate 2"))

        assertEquals(listOf("meet at 6, gate 2"), inbox.texts)
        assertEquals(listOf(clientInfo), inbox.senders)
        assertEquals(Kind.TEXT, inbox.metas.single().kind)
    }

    @Test
    fun linkArrivesAsLinkKind() {
        trustClient()
        val target = startServer()
        val url = "https://example.com/a?b=c"
        val meta = textMeta(url, Kind.LINK)

        assertEquals(SendResult.OK, send(target, meta, ItemBody.Text(url)))

        assertEquals(listOf(meta), inbox.metas)
        assertEquals(listOf(url), inbox.texts)
    }

    @Test
    fun fileArrivesByteForByte() {
        trustClient()
        val target = startServer()
        val bytes = Random(42).nextBytes(5 * 1024 * 1024)

        assertEquals(SendResult.OK, send(target, fileMeta(bytes.size.toLong()), bytesBody(bytes)))

        val file = inbox.committed.single()
        assertArrayEquals(sha256(bytes), sha256(file.readBytes()))
        assertEquals(0, inbox.aborted)
        assertEquals(0, inbox.failedCount)
    }

    @Test
    fun progressReachesTotalAndIsMonotonic() {
        trustClient()
        val target = startServer()
        val size = 1024 * 1024 + 123
        val bytes = Random(7).nextBytes(size)
        val calls = CopyOnWriteArrayList<Pair<Long, Long>>()
        // A source that hands out at most 1000 bytes per read must still not cause a callback per read.
        val body = ItemBody.Stream { TrackedStream(ByteArrayInputStream(bytes), maxRead = 1000) }

        assertEquals(SendResult.OK, send(target, fileMeta(size.toLong()), body, onProgress = { s, t -> calls += s to t }))

        assertEquals(size.toLong() to size.toLong(), calls.last())
        assertTrue(calls.all { it.second == size.toLong() })
        assertTrue(calls.zipWithNext().all { (a, b) -> b.first >= a.first }, "progress went backwards: $calls")
        assertTrue(calls.size <= (size + 65_535) / 65_536, "too many callbacks: ${calls.size}")
    }

    @Test
    fun unknownSenderRejectedAndBodyNeverRead() {
        val target = startServer()

        assertEquals(SendResult.REJECTED, sendText(target, "hello"))
        // Headers announce a 10-byte body that never comes: the answer must not wait for it.
        assertEquals(401, rawSend(target, signedHeaders(fileMeta(10)), contentLength = 10))

        assertEquals(0, inbox.callCount)
    }

    @Test
    @Timeout(15) // a server that drained the body would make the writes below block, not fail
    fun refusedUploadIsNotDrained() {
        val target = startServer()
        val size = 64L * 1024 * 1024

        Socket(target.host, target.port).use { s ->
            s.soTimeout = 5_000
            val out = s.getOutputStream()
            val head = StringBuilder("POST /send HTTP/1.1\r\nHost: x\r\n")
            signedHeaders(fileMeta(size)).forEach { (k, v) -> head.append("$k: $v\r\n") }
            out.write("${head}Content-Length: $size\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
            val status = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1)).readLine()
            assertEquals("HTTP/1.1 401 Unauthorized", status)
            // After refusing, the server must drop the connection rather than read the 64 MiB.
            var written = 0L
            val chunk = ByteArray(1024 * 1024)
            val e = runCatching { while (written < size) out.write(chunk).also { written += chunk.size } }.exceptionOrNull()
            assertInstanceOf(IOException::class.java, e, "server read all $written bytes")
        }

        // The real client still learns it was refused, without uploading everything.
        var sent = 0L
        val r = send(target, fileMeta(size), ItemBody.Stream { ByteArrayInputStream(ByteArray(size.toInt())) }, onProgress = { n, _ -> sent = n })
        assertEquals(SendResult.REJECTED, r)
        assertTrue(sent < size, "uploaded everything")
        assertEquals(0, inbox.callCount)
    }

    @Test
    fun wrongSecretRejected() {
        trustClient()
        val target = startServer()

        assertEquals(SendResult.REJECTED, sendText(target, "hello", key = ByteArray(32) { 9 }))
        assertEquals(401, rawSend(target, signedHeaders(fileMeta(10), key = ByteArray(32) { 9 }), contentLength = 10))

        assertEquals(0, inbox.callCount)
    }

    @Test
    fun blockedSenderRejected() {
        trust.block(clientInfo.id, clientInfo.name)
        val target = startServer()

        assertEquals(SendResult.REJECTED, sendText(target, "hello"))
        assertEquals(403, rawSend(target, signedHeaders(fileMeta(10)), contentLength = 10))

        assertEquals(0, inbox.callCount)
    }

    @Test
    fun replayedRequestRejected() {
        trustClient()
        val target = startServer()
        // Capture exactly what the real client puts on the wire.
        assertEquals(SendResult.OK, sendText(fakeServer(200), "pay 100 to Bob"))
        val (headers, body) = captured!!
        val contentType = headers.entries.first { it.key.equals("Content-Type", true) }.value
        val seamHeaders = headers.filterKeys { !it.equals("Content-Type", true) }

        assertEquals(200, rawSend(target, seamHeaders, body, contentType))
        assertEquals(401, rawSend(target, seamHeaders, body, contentType))

        assertEquals(listOf("pay 100 to Bob"), inbox.texts)
    }

    @Test
    fun staleTimestampRejected() {
        trustClient()
        val target = startServer()

        val behind = client(c = FakeClock(clock.now - 360_000))
        assertEquals(SendResult.REJECTED, sendText(target, "late", sender = behind))
        val ahead = client(c = FakeClock(clock.now + 360_000))
        assertEquals(SendResult.REJECTED, sendText(target, "early", sender = ahead))
        val edge = client(c = FakeClock(clock.now - 300_000))
        assertEquals(SendResult.OK, sendText(target, "just in time", sender = edge))

        assertEquals(listOf("just in time"), inbox.texts)
    }

    @Test
    fun onceGrantAllowsExactlyOneSend() {
        prompter.answer = PairDecision.ONCE
        val target = startServer()
        val r = runBlocking { client().pair(target) }
        assertInstanceOf(PairResult.Allowed::class.java, r)
        r as PairResult.Allowed

        assertEquals(SendResult.OK, sendText(target, "first", key = r.secret))
        assertEquals(SendResult.REJECTED, sendText(target, "second", key = r.secret))

        assertEquals(listOf("first"), inbox.texts)
        assertEquals(listOf(clientInfo), inbox.senders) // name as given at /pair
        assertNull(trust.get(clientInfo.id))
    }

    @Test
    fun truncatedUploadLeavesNoFile() {
        trustClient()
        val target = startServer()
        val size = 1024 * 1024
        // Fails only once the server is receiving (a body failing earlier may never leave the client).
        val stream = TrackedStream(ByteArrayInputStream(ByteArray(size)), failAfter = size / 2L, beforeFail = { awaitSinkOpened() })

        assertEquals(SendResult.FAILED, send(target, fileMeta(size.toLong()), ItemBody.Stream { stream }))

        eventually { inbox.aborted == 1 && inbox.failedCount == 1 }
        assertTrue(inbox.committed.isEmpty())
        assertEquals(fileMeta(size.toLong()), inbox.failures.single().second)
        assertEquals(clientInfo, inbox.failures.single().first)
        assertTrue(stream.closed)
        assertEquals(0, inboxDir.listFiles()!!.size)
    }

    @Test
    fun fullDiskFailsCleanly() {
        trustClient()
        inbox.failWrites = true
        val target = startServer()
        val size = 1024 * 1024

        assertEquals(SendResult.FAILED, send(target, fileMeta(size.toLong()), bytesBody(ByteArray(size))))

        eventually { inbox.aborted == 1 && inbox.failedCount == 1 }
        assertTrue(inbox.committed.isEmpty())
        assertEquals(507, rawSend(target, signedHeaders(fileMeta(10)), ByteArray(10)))
    }

    @Test
    fun sizeBeyondIntIsCarriedAsLong() {
        trustClient()
        val target = startServer()
        val meta = fileMeta(5_000_000_000)
        assertEquals(meta, Json.decodeFromString(ItemMeta.serializer(), Json.encodeToString(ItemMeta.serializer(), meta)))

        // Content-Length matches meta.size, but only 1 KiB follows before the sender stops.
        val status = rawSend(target, signedHeaders(meta), ByteArray(1024), contentLength = 5_000_000_000, endEarly = true)

        assertEquals(400, status)
        assertEquals(5_000_000_000, inbox.metas.single().size)
        eventually { inbox.aborted == 1 && inbox.failedCount == 1 }
        assertTrue(inbox.committed.isEmpty())
    }

    @Test
    fun unreachablePeerFailsWithinSixSeconds() {
        val closedPort = ServerSocket(0).use { it.localPort }
        val start = System.nanoTime()

        val r = sendText(Endpoint("127.0.0.1", closedPort), "anyone there?")

        assertEquals(SendResult.FAILED, r)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 6_000)
    }

    @Test
    fun hostileNameReachesInboxUnmodified() {
        trustClient(name = "../../x")
        val target = startServer()
        val bytes = "payload".toByteArray()

        assertEquals(SendResult.OK, send(target, fileMeta(bytes.size.toLong(), name = "../../x"), bytesBody(bytes)))

        assertEquals("../../x", inbox.metas.single().name)
        assertEquals(PeerInfo(clientInfo.id, "../../x"), inbox.senders.single())
    }

    // ---- once-grants: atomic, not burnt by failures, beaten by blocks ----------------------

    @Test
    fun twoSimultaneousSendsUnderOneOnceGrant() = runBlocking {
        once.grant(clientInfo.id, secret)
        val gate = CompletableDeferred<Unit>()
        inbox.textGate = gate
        val target = startServer()
        val c = client()

        val a = async(Dispatchers.Default) { c.send(target, secret, textMeta("one"), ItemBody.Text("one")) }
        val b = async(Dispatchers.Default) { c.send(target, secret, textMeta("two"), ItemBody.Text("two")) }
        // One send is held at the inbox gate holding the grant; the other must already be refused.
        val firstDone = withTimeoutOrNull(5_000) { select { a.onAwait { it }; b.onAwait { it } } }
        gate.complete(Unit)
        val results = listOf(a.await(), b.await()).sorted()

        assertEquals(SendResult.REJECTED, firstDone)
        assertEquals(listOf(SendResult.OK, SendResult.REJECTED), results)
        assertEquals(1, inbox.texts.size)
        assertNull(once.peek(clientInfo.id))
    }

    @Test
    fun rejectedAndFailedSendsDoNotBurnTheOnceGrant() {
        once.grant(clientInfo.id, secret)
        val target = startServer()
        val meta = fileMeta(10)

        // Only someone who knows the id: bad signature, stale time, malformed meta.
        assertEquals(401, rawSend(target, signedHeaders(meta, key = ByteArray(32)), ByteArray(10)))
        assertEquals(401, rawSend(target, signedHeaders(meta, ts = clock.now - 400_000), ByteArray(10)))
        assertEquals(400, rawSend(target, signedHeaders(meta, metaB64 = "!!"), ByteArray(10)))
        // The real sender, failing: short body, then a full inbox.
        assertEquals(400, rawSend(target, signedHeaders(meta), ByteArray(4), contentLength = null))
        inbox.failOpen = true
        assertEquals(507, rawSend(target, signedHeaders(meta), ByteArray(10)))
        inbox.failOpen = false
        val source = { TrackedStream(ByteArrayInputStream(ByteArray(200_000)), failAfter = 100_000, beforeFail = { awaitSinkOpened(2) }) }
        assertEquals(SendResult.FAILED, send(target, fileMeta(200_000), ItemBody.Stream(source)))
        eventually { inbox.failedCount == 3 }
        eventually { once.peek(clientInfo.id) != null } // restored just after the inbox heard of the failure

        assertEquals(SendResult.OK, sendText(target, "finally"))
        assertEquals(SendResult.REJECTED, sendText(target, "again"))
    }

    @Test
    fun blockBeatsOnceGrant() {
        once.grant(clientInfo.id, secret)
        trust.block(clientInfo.id, clientInfo.name)
        val target = startServer()

        assertEquals(SendResult.REJECTED, sendText(target, "hello"))
        assertEquals(403, rawSend(target, signedHeaders(textMeta("x")), textJson("x"), "application/json"))

        assertEquals(0, inbox.callCount)
    }

    @Test
    fun blockAtPairDiscardsOnceGrantAndName() {
        prompter.answer = PairDecision.ONCE
        val target = startServer()
        val r = runBlocking { client().pair(target) } as PairResult.Allowed
        clock.now += PromptLimiter.WINDOW_MS
        prompter.answer = PairDecision.BLOCK

        assertEquals(PairResult.Blocked, runBlocking { client().pair(target) })

        assertNull(once.peek(clientInfo.id))
        assertEquals(SendResult.REJECTED, sendText(target, "hi", key = r.secret))
        // The user later unblocks; a grant without a /pair name shows the id, not the old name.
        trust.forget(clientInfo.id)
        once.grant(clientInfo.id, r.secret)
        assertEquals(SendResult.OK, sendText(target, "hi", key = r.secret))
        assertEquals(PeerInfo(clientInfo.id, clientInfo.id), inbox.senders.single())
    }

    @Test
    fun onceNameIsDroppedWhenItsGrantIsUsedOrExpires() {
        prompter.answer = PairDecision.ONCE
        val target = startServer()
        val r = runBlocking { client().pair(target) } as PairResult.Allowed
        assertEquals(SendResult.OK, sendText(target, "used", key = r.secret))

        once.grant(clientInfo.id, r.secret)
        assertEquals(SendResult.OK, sendText(target, "after use", key = r.secret))

        clock.now += PromptLimiter.WINDOW_MS
        val r2 = runBlocking { client().pair(target) } as PairResult.Allowed
        clock.now += OnceGrants.TTL_MS + 1
        assertEquals(SendResult.REJECTED, sendText(target, "expired", key = r2.secret))
        once.grant(clientInfo.id, r2.secret)
        assertEquals(SendResult.OK, sendText(target, "after expiry", key = r2.secret))

        assertEquals(
            listOf(clientInfo, PeerInfo(clientInfo.id, clientInfo.id), PeerInfo(clientInfo.id, clientInfo.id)),
            inbox.senders,
        )
    }

    // ---- once-grants: one card of several items ----------------------------------------------

    /** Sends [text] as one item of a card; [more] says another item of the same card follows. */
    private fun sendCardItem(target: Endpoint, text: String, more: Boolean, key: ByteArray = secret, sender: SeamClient = client()) =
        send(target, textMeta(text).copy(more = more), ItemBody.Text(text), key, sender)

    private fun pairOnce(target: Endpoint): PairResult.Allowed {
        prompter.answer = PairDecision.ONCE
        return runBlocking { client().pair(target) } as PairResult.Allowed
    }

    @Test
    fun onceGrantCoversEveryItemOfACard() {
        val target = startServer()
        val r = pairOnce(target)

        assertEquals(SendResult.OK, sendCardItem(target, "one", more = true, key = r.secret))
        assertEquals(SendResult.OK, sendCardItem(target, "two", more = true, key = r.secret))
        assertEquals(SendResult.OK, sendCardItem(target, "three", more = false, key = r.secret))
        assertEquals(SendResult.REJECTED, sendCardItem(target, "four", more = false, key = r.secret))

        assertEquals(listOf("one", "two", "three"), inbox.texts)
        assertEquals(List(3) { clientInfo }, inbox.senders) // every item keeps the name given at /pair
        assertNull(once.peek(clientInfo.id))
        assertNull(trust.get(clientInfo.id))
    }

    @Test
    fun moreFromATrustedSenderChangesNothing() {
        trustClient()
        val onceSecret = ByteArray(32) { 5 }
        once.grant(clientInfo.id, onceSecret)
        val target = startServer()

        assertEquals(SendResult.OK, sendCardItem(target, "a", more = true))
        assertEquals(SendResult.OK, sendCardItem(target, "b", more = true))
        assertArrayEquals(onceSecret, once.peek(clientInfo.id)) // the grant is untouched
        assertEquals(SendResult.OK, sendCardItem(target, "c", more = false, key = onceSecret))
        assertEquals(SendResult.REJECTED, sendCardItem(target, "d", more = false, key = onceSecret))

        assertEquals(listOf("a", "b", "c"), inbox.texts)
    }

    @Test
    fun aRenewedGrantExpires120sAfterTheLastItem() {
        val target = startServer()
        val r = pairOnce(target)
        clock.now += 100_000

        assertEquals(SendResult.OK, sendCardItem(target, "one", more = true, key = r.secret))
        clock.now += OnceGrants.TTL_MS // past the original expiry, within the renewed one
        assertEquals(SendResult.OK, sendCardItem(target, "two", more = true, key = r.secret))
        clock.now += OnceGrants.TTL_MS + 1
        assertEquals(SendResult.REJECTED, sendCardItem(target, "three", more = false, key = r.secret))

        assertEquals(listOf("one", "two"), inbox.texts)
        assertEquals(List(2) { clientInfo }, inbox.senders) // the name was kept past its first 120 s
    }

    @Test
    fun aFailedMiddleItemRestoresTheGrantWithItsExpiry() {
        val target = startServer()
        val r = pairOnce(target)

        assertEquals(SendResult.OK, sendCardItem(target, "one", more = true, key = r.secret))
        clock.now += 50_000
        inbox.failText = true
        assertEquals(SendResult.FAILED, sendCardItem(target, "two", more = true, key = r.secret))
        inbox.failText = false
        clock.now += 69_000 // 119 s after the last successful item
        assertEquals(SendResult.OK, sendCardItem(target, "three", more = false, key = r.secret))

        assertEquals(listOf("one", "three"), inbox.texts)
        assertEquals(List(2) { clientInfo }, inbox.senders)
    }

    @Test
    fun aFailedItemDoesNotGiveTheGrantAFreshExpiry() {
        val target = startServer()
        val r = pairOnce(target)

        assertEquals(SendResult.OK, sendCardItem(target, "one", more = true, key = r.secret))
        clock.now += 50_000
        inbox.failText = true
        assertEquals(SendResult.FAILED, sendCardItem(target, "two", more = true, key = r.secret))
        inbox.failText = false
        clock.now += 70_001 // 120 s after the last successful item, though only 70 s after the failure

        assertEquals(SendResult.REJECTED, sendCardItem(target, "three", more = false, key = r.secret))
        assertEquals(listOf("one"), inbox.texts)
    }

    @Test
    fun aOnceGrantCoversAtMostOneHundredItems() {
        val target = startServer()
        val r = pairOnce(target)
        val c = client()

        repeat(OnceGrants.MAX_ITEMS) { i ->
            assertEquals(SendResult.OK, sendCardItem(target, "item $i", more = true, key = r.secret, sender = c), "item $i")
        }
        assertEquals(SendResult.REJECTED, sendCardItem(target, "item 100", more = true, key = r.secret, sender = c))

        assertEquals(OnceGrants.MAX_ITEMS, inbox.texts.size)
        assertNull(once.peek(clientInfo.id))
    }

    @Test
    fun twoSimultaneousCardItemsUnderOneOnceGrant() = runBlocking {
        once.grant(clientInfo.id, secret)
        val gate = CompletableDeferred<Unit>()
        inbox.textGate = gate
        val target = startServer()
        val c = client()
        val more = textMeta("one").copy(more = true)

        val a = async(Dispatchers.Default) { c.send(target, secret, more, ItemBody.Text("one")) }
        val b = async(Dispatchers.Default) { c.send(target, secret, more, ItemBody.Text("one")) }
        val firstDone = withTimeoutOrNull(5_000) { select { a.onAwait { it }; b.onAwait { it } } }
        gate.complete(Unit)
        val results = listOf(a.await(), b.await()).sorted()

        assertEquals(SendResult.REJECTED, firstDone)
        assertEquals(listOf(SendResult.OK, SendResult.REJECTED), results)
        assertEquals(1, inbox.texts.size)
        assertArrayEquals(secret, once.peek(clientInfo.id)) // renewed for the card's next item
    }

    @Test
    fun itemMetaWithoutMoreDecodesAndMoreRoundTrips() {
        val old = decodeOrNull("""{"kind":"FILE","name":"a","size":1,"mime":"x"}""".toByteArray(), ItemMeta.serializer())
        assertEquals(ItemMeta(Kind.FILE, "a", 1, "x"), old)
        assertEquals(false, old!!.more)

        val withMore = ItemMeta(Kind.TEXT, "clipboard", 2, "text/plain", more = true)
        val json = WireJson.encodeToString(ItemMeta.serializer(), withMore)
        assertEquals(withMore, decodeOrNull(json.toByteArray(), ItemMeta.serializer()))
        assertTrue("\"more\":true" in json, json)
        // Senders that have no more to say put nothing new on the wire.
        assertTrue("more" !in WireJson.encodeToString(ItemMeta.serializer(), withMore.copy(more = false)))
    }

    // ---- a /pair claiming a trusted id -------------------------------------------------------

    @Test
    fun unansweredPairClaimingTrustedIdLeavesTheRealPeerWorking() {
        trustClient()
        prompter.answer = null
        val target = startServer()

        assertEquals(PairResult.NoAnswer, runBlocking { client().pair(target) }) // same id, attacker's key

        assertArrayEquals(secret, trust.get(clientInfo.id)!!.secret)
        assertEquals(SendResult.OK, sendText(target, "still me"))
        assertEquals(listOf(clientInfo), inbox.senders)
    }

    @Test
    fun trustedPeerAnsweredOnceSendsWithEitherSecret() {
        trustClient(name = "Trusted Name")
        prompter.answer = PairDecision.ONCE
        val target = startServer()
        val r = runBlocking { client().pair(target) } as PairResult.Allowed

        assertEquals(SendResult.OK, sendText(target, "old key", key = secret))
        assertNotNull(once.peek(clientInfo.id)) // the trusted secret did not use up the grant
        assertEquals(SendResult.OK, sendText(target, "once key", key = r.secret))
        assertEquals(SendResult.REJECTED, sendText(target, "once key again", key = r.secret))
        assertEquals(SendResult.OK, sendText(target, "old key again", key = secret))

        assertEquals(listOf("old key", "once key", "old key again"), inbox.texts)
        // Sent with the once secret: attributed to the name given at that /pair, not the trusted one.
        val trusted = PeerInfo(clientInfo.id, "Trusted Name")
        assertEquals(listOf(trusted, clientInfo, trusted), inbox.senders)
    }

    // ---- stalled senders and unexpected inbox errors -----------------------------------------

    @Test
    fun stalledFileSenderIsCutOffAfterIdleTimeout() {
        once.grant(clientInfo.id, secret)
        val target = startServer(receiveIdleMs = 300)

        // Half the body, then silence (no FIN, no RST): the server must give up on its own.
        val status = rawSend(target, signedHeaders(fileMeta(10)), ByteArray(5), contentLength = 10)

        assertEquals(400, status)
        eventually { inbox.aborted == 1 && inbox.failedCount == 1 }
        assertTrue(inbox.committed.isEmpty())
        assertEquals(0, inbox.unsettledSinks)
        eventually { once.peek(clientInfo.id) != null } // the grant was not used up
    }

    @Test
    fun stalledTextSenderIsCutOffAfterIdleTimeout() {
        trustClient()
        val target = startServer(receiveIdleMs = 300)
        val json = textJson("hello there")

        val status = rawSend(target, signedHeaders(textMeta("hello there")), json.copyOf(5), "application/json", contentLength = json.size.toLong())

        assertEquals(400, status)
        assertEquals(0, inbox.callCount)
    }

    @Test
    fun failedCommitAbortsAndIs507() {
        trustClient()
        inbox.failCommit = true
        val target = startServer()
        val meta = fileMeta(10)

        assertEquals(SendResult.FAILED, send(target, meta, bytesBody(ByteArray(10))))
        assertEquals(507, rawSend(target, signedHeaders(meta), ByteArray(10)))

        eventually { inbox.aborted == 2 && inbox.failedCount == 2 }
        assertTrue(inbox.committed.isEmpty())
        assertEquals(0, inboxDir.listFiles()!!.size)
    }

    @Test
    fun unexpectedOpenFileErrorIs500AndClosesConnection() {
        trustClient()
        inbox.crashOpen = true
        val target = startServer()
        val meta = fileMeta(10)

        assertEquals(500, rawSend(target, signedHeaders(meta), ByteArray(10)))

        assertConnectionClosed()
        assertEquals(listOf(clientInfo to meta), inbox.failures)
    }

    @Test
    fun throwingFailedCallbackStillSettlesTheSink() {
        once.grant(clientInfo.id, secret)
        inbox.crashFailed = true
        val target = startServer()

        assertEquals(500, rawSend(target, signedHeaders(fileMeta(10)), ByteArray(4), contentLength = null))

        assertConnectionClosed()
        assertEquals(1, inbox.aborted)
        assertEquals(0, inbox.unsettledSinks)
        assertNotNull(once.peek(clientInfo.id))
    }

    // ---- header hygiene ----------------------------------------------------------------------

    @Test
    fun malformedHeadersAre400BeforeAnySecretLookup() {
        // The id is blocked: any request that got as far as the secret lookup would be 403.
        trust.block(clientInfo.id, clientInfo.name)
        val target = startServer()
        val meta = fileMeta(10)
        val body = ByteArray(10)
        fun without(name: String) = signedHeaders(meta).apply { remove(name) }
        fun replaced(name: String, value: String) = signedHeaders(meta).apply { put(name, value) }
        val badMeta = { json: String -> b64url(json.toByteArray()) }

        val cases = listOf(
            without("X-Seam-Id"), without("X-Seam-Ts"), without("X-Seam-Nonce"), without("X-Seam-Meta"), without("X-Seam-Sig"),
            replaced("X-Seam-Id", ""), replaced("X-Seam-Id", "x".repeat(65)),
            replaced("X-Seam-Nonce", ""), replaced("X-Seam-Nonce", "n".repeat(65)),
            replaced("X-Seam-Ts", "soon"), replaced("X-Seam-Ts", "12.5"), replaced("X-Seam-Ts", ""),
            replaced("X-Seam-Meta", "A".repeat(4097)), replaced("X-Seam-Meta", "not*base64"),
            replaced("X-Seam-Meta", badMeta("{")),
            replaced("X-Seam-Meta", badMeta("""{"kind":"SCRIPT","name":"a","size":1,"mime":"x"}""")),
            replaced("X-Seam-Meta", badMeta("""{"kind":"FILE","name":"a","mime":"x"}""")),
            signedHeaders(meta, metaB64 = encodeMeta(meta.copy(size = -1))),
        )
        cases.forEachIndexed { i, headers -> assertEquals(400, rawSend(target, headers, body), "case $i: $headers") }
        // A file whose Content-Length disagrees with meta.size.
        assertEquals(400, rawSend(target, signedHeaders(fileMeta(11)), body))
        assertEquals(400, rawSend(target, signedHeaders(fileMeta(9)), body))

        assertEquals(403, rawSend(target, signedHeaders(meta), body)) // control: well-formed reaches the block
        assertEquals(0, inbox.callCount)
    }

    @Test
    fun headerFieldsWithLineBreaksAreRejected() {
        val meta = fileMeta(10)
        val ok = signedHeaders(meta)
        assertNotNull(parseSendHeaders(ok::get))
        for ((name, value) in listOf("X-Seam-Id" to "a\nb", "X-Seam-Id" to "a\rb", "X-Seam-Nonce" to "n\nn", "X-Seam-Nonce" to "n\rn")) {
            val headers = HashMap(ok).apply { put(name, value) }
            assertNull(parseSendHeaders(headers::get), "$name=$value")
        }
        val atLimit = HashMap(ok).apply { put("X-Seam-Id", "i".repeat(64)); put("X-Seam-Nonce", "n".repeat(64)) }
        assertNotNull(parseSendHeaders(atLimit::get))
    }

    // ---- nonces ------------------------------------------------------------------------------

    @Test
    fun nonceIsRememberedOnlyForVerifiedRequests() {
        trustClient()
        val target = startServer()
        val meta = textMeta("hi")

        assertEquals(401, rawSend(target, signedHeaders(meta, key = ByteArray(32), nonce = "N1"), textJson("hi"), "application/json"))
        assertEquals(200, rawSend(target, signedHeaders(meta, nonce = "N1"), textJson("hi"), "application/json"))
    }

    @Test
    fun noncesArePerSender() {
        trustClient()
        trust.trust("other-id", "Other", secret)
        val target = startServer()
        val meta = textMeta("hi")

        assertEquals(200, rawSend(target, signedHeaders(meta, nonce = "same"), textJson("hi"), "application/json"))
        assertEquals(200, rawSend(target, signedHeaders(meta, id = "other-id", nonce = "same"), textJson("hi"), "application/json"))
        assertEquals(401, rawSend(target, signedHeaders(meta, nonce = "same"), textJson("hi"), "application/json"))
    }

    @Test
    fun nonceIsForgottenAfterTenMinutes() {
        trustClient()
        val target = startServer()
        val meta = textMeta("hi")

        assertEquals(200, rawSend(target, signedHeaders(meta, nonce = "N"), textJson("hi"), "application/json"))
        clock.now += 600_000
        assertEquals(401, rawSend(target, signedHeaders(meta, nonce = "N"), textJson("hi"), "application/json"))
        clock.now += 1
        assertEquals(200, rawSend(target, signedHeaders(meta, nonce = "N"), textJson("hi"), "application/json"))
    }

    // ---- text bodies -------------------------------------------------------------------------

    @Test
    fun oversizedTextIs413AndNeverReachesInbox() {
        trustClient()
        val target = startServer()
        val big = textJson("a".repeat(MAX_TEXT_BYTES + 1)) // one byte of text too many
        val meta = textMeta("a")

        assertEquals(413, rawSend(target, signedHeaders(meta), big, "application/json"))
        assertEquals(413, rawSend(target, signedHeaders(meta), big, "application/json", contentLength = null))
        // A body over its own bound is refused before it is decoded, declared or not.
        val huge = ByteArray(MAX_TEXT_BODY_BYTES + 1) { ' '.code.toByte() }
        assertEquals(413, rawSend(target, signedHeaders(meta), huge, "application/json"))
        assertEquals(413, rawSend(target, signedHeaders(meta), huge, "application/json", contentLength = null))
        assertConnectionClosed()

        assertEquals(0, inbox.callCount)
    }

    @Test
    fun aTextAtTheSendersLimitArrivesWhateverItsJsonCosts() {
        trustClient()
        val target = startServer()
        // Exactly MAX_TEXT_BYTES of UTF-8, as the sender measures it, made of characters JSON
        // escapes: the body is far bigger than the text.
        val unit = "\"\n\u0001é" // 1 + 1 + 1 + 2 bytes of text
        val text = unit.repeat(MAX_TEXT_BYTES / 5) + "a".repeat(MAX_TEXT_BYTES % 5)
        assertEquals(MAX_TEXT_BYTES.toLong(), text.toByteArray(Charsets.UTF_8).size.toLong())
        assertTrue(classifyClipboardText(text) is ClipClass.Text) // the sender sends it as text
        assertTrue(textJson(text).size > MAX_TEXT_BYTES)

        assertEquals(SendResult.OK, sendText(target, text))
        assertEquals(listOf(text), inbox.texts)

        // One byte more is a file to the sender, and 413 to a receiver that gets it as text.
        val over = text + "a"
        assertTrue(classifyClipboardText(over) is ClipClass.AsFile)
        assertEquals(413, rawSend(target, signedHeaders(textMeta("a")), textJson(over), "application/json"))
        assertEquals(1, inbox.texts.size)
    }

    @Test
    fun malformedTextBodyIs400() {
        trustClient()
        val target = startServer()
        val meta = textMeta("a")

        assertEquals(400, rawSend(target, signedHeaders(meta), "{".toByteArray(), "application/json"))
        assertEquals(400, rawSend(target, signedHeaders(meta), """{"txt":"a"}""".toByteArray(), "application/json"))
        assertEquals(400, rawSend(target, signedHeaders(meta), byteArrayOf('"'.code.toByte(), 0xC3.toByte()), "application/json"))

        assertEquals(0, inbox.callCount)
    }

    // ---- the protocol version header ----------------------------------------------------------

    @Test
    fun aHigherProtocolVersionIs426AndNothingArrives() {
        trustClient()
        val target = startServer()
        val headers = signedHeaders(textMeta("hi")).apply { put("X-Seam-V", "2") }

        assertEquals(426, rawSend(target, headers, textJson("hi"), "application/json"))
        assertConnectionClosed()
        assertEquals(400, rawSend(target, signedHeaders(textMeta("hi")).apply { put("X-Seam-V", "x") }, textJson("hi"), "application/json"))
        assertEquals(0, inbox.callCount)
        assertEquals(200, rawSend(target, signedHeaders(textMeta("hi")).apply { put("X-Seam-V", "1") }, textJson("hi"), "application/json"))
    }

    @Test
    fun theClientSendsItsVersion() {
        sendText(fakeServer(200), "x")
        assertEquals("1", captured!!.first.entries.single { it.key.equals("X-Seam-V", ignoreCase = true) }.value)
    }

    // ---- inbox failures ----------------------------------------------------------------------

    @Test
    fun openFileFailureIs507AndReported() {
        trustClient()
        inbox.failOpen = true
        val target = startServer()
        val meta = fileMeta(10)

        assertEquals(SendResult.FAILED, send(target, meta, bytesBody(ByteArray(10))))
        assertEquals(507, rawSend(target, signedHeaders(meta), ByteArray(10)))

        assertEquals(listOf(clientInfo to meta, clientInfo to meta), inbox.failures)
    }

    @Test
    fun inboxTextFailureIs500() {
        trustClient()
        inbox.failText = true
        val target = startServer()

        assertEquals(SendResult.FAILED, sendText(target, "hi"))
        assertEquals(500, rawSend(target, signedHeaders(textMeta("hi")), textJson("hi"), "application/json"))
    }

    // ---- client behaviour --------------------------------------------------------------------

    @Test
    fun streamIsClosedAfterEveryOutcome() {
        val target = startServer()
        val bytes = ByteArray(100_000)
        val meta = fileMeta(bytes.size.toLong())
        val streams = CopyOnWriteArrayList<TrackedStream>()
        fun body(failAfter: Long = Long.MAX_VALUE) =
            ItemBody.Stream { TrackedStream(ByteArrayInputStream(bytes), failAfter).also { streams += it } }

        assertEquals(SendResult.REJECTED, send(target, meta, body()))
        trustClient()
        assertEquals(SendResult.OK, send(target, meta, body()))
        assertEquals(SendResult.FAILED, send(target, meta, body(failAfter = 50_000)))
        assertEquals(SendResult.FAILED, send(target, meta.copy(size = 200_000), body()))  // source too short
        assertEquals(SendResult.FAILED, send(target, meta.copy(size = 50_000), body()))   // source too long

        assertTrue(streams.isNotEmpty())
        // A refused upload's writer may still be winding down when send() returns.
        eventually { streams.all { it.closed } }
        assertEquals(1, inbox.committed.size)
    }

    @Test
    fun streamThatCannotBeOpenedFails() {
        trustClient()
        val target = startServer()

        val r = send(target, fileMeta(10), ItemBody.Stream { throw IOException("permission revoked") })

        assertEquals(SendResult.FAILED, r)
        assertTrue(inbox.committed.isEmpty())
    }

    @Test
    fun statusCodesMapToResults() {
        val expected = mapOf(
            200 to SendResult.OK, 401 to SendResult.REJECTED, 403 to SendResult.REJECTED,
            400 to SendResult.FAILED, 404 to SendResult.FAILED, 413 to SendResult.FAILED,
            500 to SendResult.FAILED, 507 to SendResult.FAILED,
        )
        for ((status, result) in expected) {
            assertEquals(result, sendText(fakeServer(status), "x"), "status $status")
        }
    }

    @Test
    fun cancellingStopsTheUploadAndPropagates() {
        trustClient()
        val target = startServer()
        val release = CountDownLatch(1)
        val half = 1024 * 1024
        val reachedHalf = CompletableDeferred<Unit>()
        // Delivers 1 MiB, then blocks until released (never, unless cancelling fails to interrupt).
        val source = object : InputStream() {
            var given = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (given >= half) {
                    release.await()
                    return -1
                }
                val n = minOf(len, half - given)
                given += n
                return n
            }
        }
        val stream = TrackedStream(source)

        runBlocking {
            val job = launch(Dispatchers.Default) {
                client().send(target, secret, fileMeta(100L * half), ItemBody.Stream { stream }) { sent, _ ->
                    if (sent >= half) reachedHalf.complete(Unit)
                }
                fail<Unit>("send returned instead of being cancelled")
            }
            withTimeout(5_000) { reachedHalf.await() }
            awaitSinkOpened()
            withTimeout(5_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
        }
        release.countDown()

        // The engine tears the upload down just after the caller's job ends.
        eventually { stream.closed }
        eventually { inbox.aborted == 1 && inbox.failedCount == 1 }
        assertTrue(inbox.committed.isEmpty())
    }
}
