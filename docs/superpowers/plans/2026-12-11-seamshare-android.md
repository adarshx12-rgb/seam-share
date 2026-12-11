# SeamShare Android v1 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An Android app where a floating orb opens a see-through Stage, an upward fling sends the clipboard or picked files to a trusted phone on the same Wi-Fi, and the item arrives there through a portal overlay.

**Architecture:** Two Gradle modules. `:core` is plain Kotlin/JVM with no Android imports: wire protocol, signing, trust rules, HTTP server and client, fling targeting. It is fully unit-tested by running two endpoints against each other on loopback. `:app` is the Android shell: Room storage, NSD discovery, a foreground service that owns the server, orb and arrival overlay, and Compose screens (Onboarding, Stage). `:app` implements the small interfaces `:core` defines (`TrustStore`, `PairPrompter`, `Inbox`).

**Tech Stack:** Kotlin, Jetpack Compose, Ktor (server CIO + client CIO), kotlinx.serialization, Room, DataStore, Android NSD, JUnit 5 + kotlinx-coroutines-test in `:core`, Robolectric for `:app` storage tests. Use the latest stable version of each at build time, declared in `gradle/libs.versions.toml`; do not copy version numbers from memory.

**Spec:** `docs/superpowers/specs/2026-12-11-seamshare-android-design.md`

## Global Constraints

- Application id and root package: `dev.seamshare`. App name shown to users: `SeamShare`.
- `minSdk = 29` (Android 10). `targetSdk`/`compileSdk` = the current stable API level at build time.
- JDK 17 for the build.
- `:core` must not depend on any `android.*` or `androidx.*` artifact.
- mDNS service type: `_seamshare._tcp`. Protocol version: `1`.
- Devices are identified by `id` (random UUID generated at install), never by name.
- Nothing about an item (not name, size or kind) reaches a receiver before it is trusted or has allowed the request.
- No per-transfer prompt between trusted phones.
- Shelf holds the last 50 items. Arrival card leaves after 6 seconds. Unknown device: at most one prompt per 60 seconds.
- Save locations: `Pictures/SeamShare`, `Movies/SeamShare`, `Download/SeamShare`.
- User-facing copy fixed by the spec: `Share with <name>?`, `Allow <name> to share with this phone?`, buttons `Just this once`, `Always trust`, `Block`, switch `Visible to new devices`, notification action `Turn off`, Stage buttons `+ Files`, `Shelf`, node `New device`.
- Content is not encrypted in transit (accepted in the spec). Do not add TLS in v1.
- Commit after every task with the message given; never commit build outputs or `local.properties`.

## Review Focus

1. **Hostile or awkward file names** (`../../x`, empty, 300 characters, same name twice): saved under a sanitised unique name inside the SeamShare folder, never outside it. Pinned in Task 5 (`sanitizeFileName`) and Task 8.
2. **Very large items** (a 4 GB video): streamed with constant memory, sizes as `Long`, progress correct past 2 GB; a full disk fails that item cleanly with no partial file left. Pinned in Task 5.
3. **Network changes under a live Stage** (peer leaves Wi-Fi, peer's address changes, Wi-Fi off): its portal disappears; a fling already in flight ends as a failed Shelf entry, not a crash or a hang (connect timeout 5 s). Pinned in Task 5 (client timeout) and Task 7 (discovery loss).
4. **Clipboard that is empty, unsupported, or huge**: the Stage opens with no card and still offers `+ Files`; text over 1 MB travels as a file named `clipboard.txt`. Pinned in Task 2 (`classifyClipboardText`) and Task 10.
5. **Identity drift**: two phones with the same name, or a trusted phone renamed later, are still told apart by `id`; the stored name follows the latest advertised one. Pinned in Task 3 and Task 7.

## File Structure

```
settings.gradle.kts, build.gradle.kts, gradle/libs.versions.toml, .gitignore
core/src/main/kotlin/dev/seamshare/core/
  Model.kt            Kind, ItemMeta, PeerInfo, Endpoint, PairDecision, wire DTOs
  Crypto.kt           KeyAgreement (ECDH P-256), Signer (HMAC-SHA256)
  Text.kt             classifyClipboardText, sanitizeFileName
  Trust.kt            TrustStore, Peer, PeerStatus, OnceGrants, PromptLimiter
  Ports.kt            PairPrompter, Inbox, FileSink, Clock
  SeamServer.kt       Ktor server: POST /pair, POST /send
  SeamClient.kt       Ktor client: pair(), send()
  FlingTargeting.kt   pickPortal()
  Tools.kt            Tool, availableTools, outputName, zipTo   (Task 14)
core/src/test/kotlin/dev/seamshare/core/   one test file per source file, plus Fakes.kt
app/src/main/AndroidManifest.xml
app/src/main/kotlin/dev/seamshare/
  data/   Db.kt (Room entities + DAOs), RoomTrustStore.kt, ShelfRepository.kt, Prefs.kt
  net/    Discovery.kt
  service/SeamService.kt, BootReceiver.kt, AppGraph.kt (manual dependency container)
  inbox/  MediaStoreInbox.kt, ArrivalNotifier.kt
  overlay/OrbController.kt, ArrivalOverlay.kt, PairPromptOverlay.kt
  stage/  StageActivity.kt, StageViewModel.kt, StageScreen.kt, BranchView.kt, ShelfSheet.kt, CardSource.kt
  tools/  ToolRunner.kt, ImageTools.kt, PdfTools.kt, VideoTools.kt   (Task 15; plus stage/ToolsBranch.kt)
  onboarding/MainActivity.kt, OnboardingScreen.kt
  ui/     Holo.kt (colours, portal ring, card frame)
app/src/test/kotlin/dev/seamshare/data/   RoomTrustStoreTest.kt, ShelfRepositoryTest.kt
docs/manual-checklist.md
```

---

### Task 1: Toolchain and empty project that installs on a phone

**Files:** Create the root Gradle files, `.gitignore`, `core/build.gradle.kts`, `app/build.gradle.kts`, `app/src/main/AndroidManifest.xml`, `onboarding/MainActivity.kt` (a Compose screen showing the text `SeamShare`), `core/src/test/kotlin/dev/seamshare/core/SmokeTest.kt`.

**Produces:** a repo where `./gradlew :core:test` and `./gradlew :app:assembleDebug` succeed.

- [ ] **Step 1:** `git init` in `D:\PROJECTS\seam-share`; add `.gitignore` covering `.gradle/`, `build/`, `local.properties`, `.idea/`, `*.iml`, `.kotlin/`.
- [ ] **Step 2:** Install JDK 17 (`winget install Microsoft.OpenJDK.17`) and the Android command-line tools into `C:\Android\Sdk`; with `sdkmanager` install `platform-tools`, the current stable `platforms;android-NN` and matching `build-tools`; accept licences. Set `ANDROID_HOME` for the user. Verify: `java -version` prints 17, `adb version` prints a version.
- [ ] **Step 3:** Create the two-module Gradle project with a wrapper and version catalog per Tech Stack. `:core` uses the `kotlin("jvm")` plugin with JUnit 5; `:app` uses the Android application + Compose plugins and depends on `:core`.
- [ ] **Step 4:** Write `SmokeTest` asserting `1 + 1 == 2`. Run `./gradlew :core:test`. Expected: BUILD SUCCESSFUL, 1 test passed.
- [ ] **Step 5:** Run `./gradlew :app:assembleDebug`. Expected: `app/build/outputs/apk/debug/app-debug.apk` exists.
- [ ] **Step 6:** With a phone connected over USB debugging, `adb install -r app/build/outputs/apk/debug/app-debug.apk`; open it. Expected: a screen reading `SeamShare`. If no phone is connected, record that this step is pending and continue.
- [ ] **Step 7:** Commit: `chore: project skeleton with core and app modules`.

### Task 2: Core models, crypto and text classification

**Files:** Create `Model.kt`, `Crypto.kt`, `Text.kt`; tests `CryptoTest.kt`, `TextTest.kt`.

**Produces:**
```kotlin
enum class Kind { TEXT, LINK, IMAGE, VIDEO, FILE }
@Serializable data class ItemMeta(val kind: Kind, val name: String, val size: Long, val mime: String)
data class PeerInfo(val id: String, val name: String)
data class Endpoint(val host: String, val port: Int)
enum class PairDecision { ONCE, ALWAYS, BLOCK }
@Serializable data class PairRequest(val id: String, val name: String, val pub: String)   // pub: base64 X.509 EC P-256 public key
@Serializable data class PairResponse(val decision: PairDecision, val id: String, val name: String, val pub: String)
@Serializable data class TextBody(val text: String)

class KeyAgreement {                       // one per pairing attempt
    val publicKeyB64: String
    fun secretWith(peerPublicKeyB64: String): ByteArray   // SHA-256(ECDH shared secret || "seamshare-v1"), 32 bytes
}
object Signer {
    fun sign(secret: ByteArray, id: String, ts: Long, nonce: String, metaB64: String): String  // base64 HMAC-SHA256 over "$id\n$ts\n$nonce\n$metaB64"
    fun verify(secret: ByteArray, id: String, ts: Long, nonce: String, metaB64: String, sig: String): Boolean  // constant-time compare
}
sealed interface ClipClass { object Empty; data class Text(val s: String); data class Link(val s: String); data class AsFile(val s: String) }
fun classifyClipboardText(s: String?): ClipClass
fun sanitizeFileName(raw: String): String
const val MAX_TEXT_BYTES = 1_048_576
```

- [ ] **Step 1: Write failing tests.**
```kotlin
// CryptoTest
@Test fun bothSidesDeriveSameSecret() { val a = KeyAgreement(); val b = KeyAgreement()
    assertArrayEquals(a.secretWith(b.publicKeyB64), b.secretWith(a.publicKeyB64)); assertEquals(32, a.secretWith(b.publicKeyB64).size) }
@Test fun signatureVerifies() { val s = ByteArray(32) { 7 }; val sig = Signer.sign(s, "id", 1000, "n", "m")
    assertTrue(Signer.verify(s, "id", 1000, "n", "m", sig)) }
@Test fun anyChangedFieldFails() { /* change id, ts, nonce, meta, secret one at a time: each verify == false */ }
@Test fun garbageSignatureFailsWithoutThrowing() { assertFalse(Signer.verify(ByteArray(32), "id", 1, "n", "m", "!!not base64")) }
// TextTest
@Test fun nullOrBlankIsEmpty() { assertEquals(ClipClass.Empty, classifyClipboardText(null)); assertEquals(ClipClass.Empty, classifyClipboardText("  \n")) }
@Test fun wholeUrlIsLink() { assertEquals(ClipClass.Link("https://a.com/x?y=1"), classifyClipboardText(" https://a.com/x?y=1 ")) }
@Test fun urlInsideSentenceIsText() { assertTrue(classifyClipboardText("see https://a.com now") is ClipClass.Text) }
@Test fun nonHttpSchemeIsText() { assertTrue(classifyClipboardText("ftp://a.com") is ClipClass.Text) }
@Test fun over1MbBecomesFile() { assertTrue(classifyClipboardText("x".repeat(MAX_TEXT_BYTES + 1)) is ClipClass.AsFile) }
@Test fun sanitize() {
    assertEquals("x", sanitizeFileName("../../x")); assertEquals("b.txt", sanitizeFileName("a/b.txt")); assertEquals("a_b.txt", sanitizeFileName("a:b.txt"))
    assertEquals("file", sanitizeFileName("")); assertEquals("file", sanitizeFileName(".."))
    assertTrue(sanitizeFileName("a".repeat(300) + ".mp4").length <= 120); assertTrue(sanitizeFileName("a".repeat(300) + ".mp4").endsWith(".mp4")) }
```
- [ ] **Step 2:** Run `./gradlew :core:test`. Expected: compilation fails (types not defined).
- [ ] **Step 3:** Implement the three files. `sanitizeFileName`: take the part after the last `/` or `\`, replace characters outside `[A-Za-z0-9._ ()-]` and non-ASCII control characters with `_` (keep other Unicode letters), strip leading dots, cap at 120 characters preserving the extension, fall back to `file`. Link rule: trimmed text has no whitespace and matches `^https?://\S+$` case-insensitively. `Text` keeps the original untrimmed string; `Link` is trimmed.
- [ ] **Step 4:** Run `./gradlew :core:test`. Expected: all pass.
- [ ] **Step 5:** Commit: `feat(core): models, key agreement, signing, text classification`.

### Task 3: Trust rules

**Files:** Create `Trust.kt`, `Ports.kt`, test `TrustTest.kt`, `Fakes.kt`.

**Produces:**
```kotlin
fun interface Clock { fun nowMs(): Long }
enum class PeerStatus { TRUSTED, BLOCKED }
data class Peer(val id: String, val name: String, val status: PeerStatus, val secret: ByteArray?)  // secret null when BLOCKED
interface TrustStore {
    fun get(id: String): Peer?
    fun trust(id: String, name: String, secret: ByteArray)
    fun block(id: String, name: String)
    fun rename(id: String, name: String)       // no-op if unknown
    fun forget(id: String)
    fun all(): List<Peer>
}
class OnceGrants(private val clock: Clock) {   // "Just this once": one send, within 120_000 ms
    fun grant(id: String, secret: ByteArray)
    fun peek(id: String): ByteArray?           // null if absent or expired
    fun consume(id: String)                    // call after a successful send
}
class PromptLimiter(private val clock: Clock) {  // 60_000 ms per device id, and only one prompt open at a time overall
    fun tryAcquire(id: String): Boolean
    fun release()                               // prompt closed
}
interface PairPrompter { suspend fun ask(from: PeerInfo): PairDecision? }   // null = no answer within 60 s
interface FileSink { val out: java.io.OutputStream; fun commit(): String /* content uri */; fun abort() }
interface Inbox {
    suspend fun text(from: PeerInfo, meta: ItemMeta, text: String)
    fun openFile(from: PeerInfo, meta: ItemMeta): FileSink      // throws IOException when storage is full
    fun failed(from: PeerInfo, meta: ItemMeta)
}
// Fakes.kt (test): InMemoryTrustStore, FakeClock(var now), ScriptedPrompter(answer), RecordingInbox(dir: File)
```

- [ ] **Step 1: Write failing tests** in `TrustTest`:
```kotlin
@Test fun onceGrantWorksOnceThenGone() { g.grant("a", s); assertNotNull(g.peek("a")); g.consume("a"); assertNull(g.peek("a")) }
@Test fun onceGrantExpiresAfter120s() { g.grant("a", s); clock.now += 120_001; assertNull(g.peek("a")) }
@Test fun limiterAllowsOnePerMinutePerDevice() { assertTrue(l.tryAcquire("a")); l.release(); assertFalse(l.tryAcquire("a")); clock.now += 60_000; assertTrue(l.tryAcquire("a")) }
@Test fun limiterAllowsOnlyOneOpenPrompt() { assertTrue(l.tryAcquire("a")); assertFalse(l.tryAcquire("b")); l.release(); assertTrue(l.tryAcquire("b")) }
@Test fun sameNameDifferentIdsAreDistinct() { t.trust("1", "Pixel", s1); t.block("2", "Pixel"); assertEquals(PeerStatus.TRUSTED, t.get("1")!!.status); assertEquals(PeerStatus.BLOCKED, t.get("2")!!.status) }
@Test fun renameKeepsTrustAndSecret() { t.trust("1", "Old", s1); t.rename("1", "New"); assertEquals("New", t.get("1")!!.name); assertArrayEquals(s1, t.get("1")!!.secret) }
@Test fun blockClearsSecret() { t.trust("1", "P", s1); t.block("1", "P"); assertNull(t.get("1")!!.secret) }
```
- [ ] **Step 2:** Run `./gradlew :core:test`. Expected: compilation fails.
- [ ] **Step 3:** Implement `Trust.kt`, `Ports.kt`, `Fakes.kt`. A denied `tryAcquire` does not reset the device's 60 s window.
- [ ] **Step 4:** Run `./gradlew :core:test`. Expected: all pass.
- [ ] **Step 5:** Commit: `feat(core): trust store contract, once-grants, prompt limiter`.

### Task 4: Pairing over HTTP

**Files:** Create `SeamServer.kt`, `SeamClient.kt`, test `PairingTest.kt`.

**Consumes:** Task 2 and 3 types.

**Produces:**
```kotlin
class SeamServer(private val self: PeerInfo, private val trust: TrustStore, private val once: OnceGrants,
    private val limiter: PromptLimiter, private val prompter: PairPrompter, private val inbox: Inbox,
    private val visibleToNew: () -> Boolean, private val clock: Clock) {
    fun start(host: String = "0.0.0.0"): Int   // binds port 0, returns the actual port
    fun stop()
}
sealed interface PairResult {
    data class Allowed(val peer: PeerInfo, val secret: ByteArray, val always: Boolean) : PairResult
    object Blocked : PairResult; object Refused : PairResult      // Refused covers 403/429
    object NoAnswer : PairResult; object Unreachable : PairResult
}
class SeamClient(private val self: PeerInfo, private val clock: Clock) {
    suspend fun pair(target: Endpoint): PairResult     // connect timeout 5 s, response timeout 70 s
    fun close()
}
```
`POST /pair` rules, in order: malformed body → 400. Sender id BLOCKED → 403. Sender already TRUSTED → no special case (changed 2026-12-11 after review: ids are public over mDNS, so a silent re-pair let any device on the Wi-Fi take over a trusted identity); the request is handled like an unknown device and the stored secret changes only if the user answers `ALWAYS`. A reinstalled phone therefore has to be allowed again. `visibleToNew()` false → 403. `limiter.tryAcquire` false → 429. Otherwise `prompter.ask`; always `limiter.release()` afterwards. `null` → 408. `BLOCK` → `trust.block`, 200 with decision `BLOCK` and empty `pub`. `ONCE` → `once.grant`. `ALWAYS` → `trust.trust`. Client side: on `ALWAYS` the caller stores the peer (Task 11 does this through `TrustStore`); `pair()` itself only returns the result.

- [ ] **Step 1: Write failing tests** (each starts a server with fakes on `127.0.0.1` and a client):
```kotlin
@Test fun alwaysGivesBothSidesTheSameSecretAndStoresSender() { /* prompter=ALWAYS; r is Allowed(always=true); server trust.get(clientId)!!.secret contentEquals r.secret */ }
@Test fun onceGrantsButDoesNotStore() { /* prompter=ONCE; r.always==false; trust.get(clientId)==null; once.peek(clientId) contentEquals r.secret */ }
@Test fun blockIsRememberedAndSecondAttemptNeverPrompts() { /* first: Blocked; second: Refused; prompter.askCount == 1 */ }
@Test fun hiddenPhoneRefusesStrangersWithoutPrompt() { /* visibleToNew={false}; Refused; askCount == 0 */ }
@Test fun hiddenPhoneStillAnswersTrustedPeer() { /* pre-trusted client, visibleToNew={false}; Allowed(always=true); askCount == 0 */ }
@Test fun secondRequestWithinAMinuteIsRefused() { /* prompter returns null -> NoAnswer; immediate retry -> Refused; askCount == 1 */ }
@Test fun unreachableTarget() { /* Endpoint("127.0.0.1", closedPort) -> Unreachable */ }
@Test fun malformedBodyIs400() { /* raw POST of "{" -> status 400, askCount == 0 */ }
```
- [ ] **Step 2:** Run `./gradlew :core:test --tests "*PairingTest"`. Expected: compilation fails.
- [ ] **Step 3:** Implement the server route and `SeamClient.pair` per the rules above.
- [ ] **Step 4:** Run the same command. Expected: 8 tests pass.
- [ ] **Step 5:** Commit: `feat(core): pairing endpoint and client`.

### Task 5: Sending and receiving items

**Files:** Modify `SeamServer.kt`, `SeamClient.kt`; test `SendTest.kt`.

**Produces:**
```kotlin
sealed interface ItemBody { data class Text(val text: String) : ItemBody
    class Stream(val open: () -> java.io.InputStream) : ItemBody }
enum class SendResult { OK, REJECTED, FAILED }     // REJECTED = 401/403, FAILED = network, timeout, 5xx
// in SeamClient:
suspend fun send(target: Endpoint, secret: ByteArray, meta: ItemMeta, body: ItemBody, onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> }): SendResult
```
`POST /send` wire format: headers `X-Seam-Id`, `X-Seam-Ts` (epoch ms), `X-Seam-Nonce` (random 16 bytes, base64url), `X-Seam-Meta` (base64url of the `ItemMeta` JSON), `X-Seam-Sig`. Kinds `TEXT`/`LINK`: `Content-Type: application/json`, body `TextBody`, at most `MAX_TEXT_BYTES`. Other kinds: `application/octet-stream`, raw bytes, exactly `meta.size` long.

Server rules, in order: missing/unparseable headers → 400. Secret lookup: TRUSTED peer's secret, else `once.peek(id)`, else 401 (BLOCKED → 403). `|now - ts| > 300_000` → 401. Signature invalid → 401. Nonce already seen for this id (remember nonces for 10 minutes) → 401. All of that is decided before reading any body. Then: text → `inbox.text`; file → `inbox.openFile`, copy with an 64 KiB buffer, counting bytes as `Long`; if the stream ends early, exceeds `meta.size`, or any write throws → `sink.abort()`, `inbox.failed`, respond 400 (short/long) or 507 (write failure); else `sink.commit()`, 200. After a 200 that used a once-grant → `once.consume(id)`. The peer's name for `PeerInfo` comes from `trust.get(id)?.name`, else the name given at `/pair` (keep it alongside the once-grant).

- [ ] **Step 1: Write failing tests** (loopback, fakes; `RecordingInbox` writes into a temp dir and records calls):
```kotlin
@Test fun trustedTextArrives() { /* send TEXT "meet at 6, gate 2" -> OK; inbox.texts == listOf("meet at 6, gate 2") */ }
@Test fun linkArrivesAsLinkKind() { /* meta.kind == LINK reaches inbox unchanged */ }
@Test fun fileArrivesByteForByte() { /* 5 MiB random bytes -> OK; committed file SHA-256 equals source */ }
@Test fun progressReachesTotalAndIsMonotonic() { /* last callback == (size,size); never decreases */ }
@Test fun unknownSenderRejectedAndBodyNeverRead() { /* REJECTED; inbox has no calls */ }
@Test fun wrongSecretRejected() { /* REJECTED; inbox has no calls */ }
@Test fun blockedSenderRejected() { /* REJECTED */ }
@Test fun replayedRequestRejected() { /* capture headers+body of an OK send, POST them again raw -> 401 */ }
@Test fun staleTimestampRejected() { /* client clock 6 minutes behind -> REJECTED */ }
@Test fun onceGrantAllowsExactlyOneSend() { /* pair ONCE, send -> OK, send again -> REJECTED */ }
@Test fun truncatedUploadLeavesNoFile() { /* Stream that throws after half -> FAILED; inbox.committed empty; inbox.aborted == 1; inbox.failedCount == 1 */ }
@Test fun fullDiskFailsCleanly() { /* inbox sink throws IOException on write -> FAILED; aborted == 1 */ }
@Test fun sizeBeyondIntIsCarriedAsLong() { /* meta.size = 5_000_000_000 with a body that ends early: server reports 400, no overflow exception; ItemMeta round-trips the value */ }
@Test fun unreachablePeerFailsWithinSixSeconds() { /* closed port -> FAILED, elapsed < 6_000 ms */ }
@Test fun hostileNameReachesInboxUnmodified() { /* name "../../x": inbox sees the raw name; sanitising is the Inbox's job (Task 8) */ }
```
- [ ] **Step 2:** Run `./gradlew :core:test --tests "*SendTest"`. Expected: compilation fails.
- [ ] **Step 3:** Implement the route and `SeamClient.send` (streaming request body; connect timeout 5 s; no overall request timeout; socket idle timeout 30 s).
- [ ] **Step 4:** Run `./gradlew :core:test`. Expected: every core test passes.
- [ ] **Step 5:** Commit: `feat(core): signed item transfer with streaming`.

### Task 6: Fling targeting

**Files:** Create `FlingTargeting.kt`, test `FlingTargetingTest.kt`.

**Produces:**
```kotlin
data class PortalSpot(val id: String, val x: Float, val y: Float)
const val MIN_FLING_UP = 600f      // dp per second, upward
/** Coordinates in dp, y grows downward. Returns the id to send to, or null if this is not a send. */
fun pickPortal(portals: List<PortalSpot>, cardX: Float, cardY: Float, vx: Float, vy: Float): String?
```
Rule: null if `portals` is empty or `vy > -MIN_FLING_UP`. One portal → that portal. Several → project the card along its velocity to each portal's `y` (`xAt = cardX + vx * (portal.y - cardY) / vy`) and choose the smallest `|xAt - portal.x|`.

- [ ] **Step 1: Write failing tests:** `noPortalsIsNull`; `slowOrDownwardIsNull` (vy = -599f, vy = 900f); `singlePortalTakesAnyUpwardFling` (even with large vx); `straightUpPicksPortalAbove`; `leftwardFlingPicksLeftPortal` (portals at x = 60, 180, 300, y = 80; card at (180, 500); vx = -300, vy = -1000 → id at x = 60); `rightwardFlingPicksRightPortal`.
- [ ] **Step 2:** Run `./gradlew :core:test --tests "*FlingTargetingTest"`. Expected: fails to compile.
- [ ] **Step 3:** Implement `pickPortal`.
- [ ] **Step 4:** Run it again. Expected: 6 tests pass.
- [ ] **Step 5:** Commit: `feat(core): fling to portal targeting`.

### Task 7: Storage, discovery and the background service

**Files:** Create `data/Db.kt`, `data/RoomTrustStore.kt`, `data/ShelfRepository.kt`, `data/Prefs.kt`, `net/Discovery.kt`, `service/SeamService.kt`, `service/BootReceiver.kt`, `service/AppGraph.kt`, `onboarding/OnboardingScreen.kt`; modify `MainActivity.kt`, `AndroidManifest.xml`; tests `RoomTrustStoreTest.kt`, `ShelfRepositoryTest.kt`.

**Consumes:** `TrustStore`, `SeamServer`, `Clock` from core.

**Produces:**
```kotlin
class RoomTrustStore(db: SeamDb) : TrustStore        // plus fun observe(): Flow<List<Peer>>
enum class Direction { SENT, RECEIVED }
enum class ShelfState { OK, FAILED }
data class ShelfItem(val rowId: Long, val direction: Direction, val peerId: String, val peerName: String, val kind: Kind,
    val name: String, val size: Long, val mime: String, val text: String?, val uri: String?, val state: ShelfState, val atMs: Long)
class ShelfRepository(db: SeamDb, clock: Clock) {
    suspend fun add(item: ShelfItem): Long      // then deletes everything beyond the newest 50
    suspend fun delete(rowId: Long)             // row only; never touches the file at uri
    fun observe(): Flow<List<ShelfItem>>        // newest first
}
class Prefs(context: Context) {                  // DataStore
    val deviceId: String                         // UUID created on first read
    val deviceName: Flow<String>                 // default Build.MODEL
    val enabled: Flow<Boolean>                   // default false until onboarding finishes
    val visibleToNew: Flow<Boolean>              // default true
    val orbPosition: Flow<OrbPosition>           // data class OrbPosition(val onRight: Boolean, val yFraction: Float), default (true, 0.5f)
    suspend fun setDeviceName(s: String); suspend fun setEnabled(b: Boolean); suspend fun setVisibleToNew(b: Boolean); suspend fun setOrbPosition(p: OrbPosition)
}
data class NearbyDevice(val id: String, val name: String, val endpoint: Endpoint, val visible: Boolean)
class Discovery(context: Context, private val selfId: String) {
    val devices: StateFlow<List<NearbyDevice>>   // never contains selfId; an id appears once (latest resolution wins)
    fun start(self: PeerInfo, port: Int, visible: Boolean)   // registers and browses _seamshare._tcp with TXT id, name, v=1, vis=1|0
    fun stop()
}
class AppGraph(app: Application)    // prefs, db, trust, shelf, discovery, client, once, limiter; held by the Application class
// SeamService: startForegroundService(Intent(ctx, SeamService::class.java)); action ACTION_TURN_OFF = "dev.seamshare.TURN_OFF"
```
Service behaviour: on start, post the ongoing notification (channel `seamshare_running`, text `SeamShare is on`, action `Turn off`), start `SeamServer`, start `Discovery` with the returned port, and hold a `WifiManager.MulticastLock`. When a discovered device's id is in the trust store under a different name, call `trust.rename`. Restart discovery when `visibleToNew` or the device name changes, and when the default network changes (`ConnectivityManager.NetworkCallback`); with no Wi-Fi, `devices` is empty. `Turn off` sets `enabled=false` and stops the service. `BootReceiver` starts the service after boot when `enabled` is true. Choose the foreground-service type and the manifest permissions required by the target API (spec leaves this to the builder); record the choice in a comment in the manifest.

Onboarding: device-name field; three rows, each with a status tick and a button that opens the right system screen: draw over other apps, notifications, battery-optimisation exemption; a master switch `SeamShare is on` (enabled only when the overlay permission is granted); the `Visible to new devices` switch; a `Trusted devices` list with `Remove` per row, and blocked devices with `Unblock` (both call `trust.forget`); and, for this task's verification only, a `Nearby` list rendering `Discovery.devices`.

- [ ] **Step 1: Write failing Robolectric tests** using an in-memory Room database:
```kotlin
// RoomTrustStoreTest: rerun the Task 3 contract — trustThenGet, blockClearsSecret, renameKeepsTrustAndSecret, forgetRemoves, sameNameDifferentIdsAreDistinct
// ShelfRepositoryTest
@Test fun keepsOnlyNewest50() { repeat(55) { repo.add(item(atMs = it.toLong())) }; val all = repo.observe().first(); assertEquals(50, all.size); assertEquals(54L, all.first().atMs); assertEquals(5L, all.last().atMs) }
@Test fun deleteRemovesRowOnly() { val f = tempFile(); val id = repo.add(item(uri = f.toURI().toString())); repo.delete(id); assertTrue(f.exists()); assertTrue(repo.observe().first().isEmpty()) }
```
- [ ] **Step 2:** Run `./gradlew :app:testDebugUnitTest`. Expected: compilation fails.
- [ ] **Step 3:** Implement `data/*`. Run `./gradlew :app:testDebugUnitTest`. Expected: pass.
- [ ] **Step 4:** Implement `Discovery`, `AppGraph`, `SeamService`, `BootReceiver`, onboarding. For now pass the service a `PairPrompter` that returns `null` and an `Inbox` that only logs; Tasks 8 and 11 replace them.
- [ ] **Step 5: Verify on two phones** on the same Wi-Fi: install on both, finish onboarding on both. Expected: each phone's `Nearby` list shows the other within 10 seconds; turning Wi-Fi off on one removes it from the other's list within 30 seconds; the notification's `Turn off` stops the service and the other phone's list empties; after a reboot with the switch on, the notification returns without opening the app.
- [ ] **Step 6:** Commit: `feat(app): storage, discovery, foreground service, onboarding`.

### Task 8: Inbox — saving, Shelf entries, clipboard, notifications

**Files:** Create `inbox/MediaStoreInbox.kt`, `inbox/ArrivalNotifier.kt`; modify `SeamService.kt`, `AppGraph.kt`.

**Consumes:** `Inbox`, `FileSink`, `sanitizeFileName`, `ShelfRepository`.

**Produces:**
```kotlin
class MediaStoreInbox(context: Context, shelf: ShelfRepository, clock: Clock) : Inbox {
    val arrivals: SharedFlow<ShelfItem>      // one emission per item received OK; Task 12 and ArrivalNotifier collect it
}
class ArrivalNotifier(context: Context) { fun show(item: ShelfItem) }   // channel "seamshare_arrivals"
fun openIntentFor(item: ShelfItem): Intent?   // ACTION_VIEW for links (https uri) and files (content uri + mime, read grant); null for plain text
```
Rules: `openFile` inserts a pending MediaStore row (`IS_PENDING = 1`) in `Pictures/SeamShare` when `meta.mime` starts with `image/`, `Movies/SeamShare` for `video/`, otherwise `Download/SeamShare`, with display name `sanitizeFileName(meta.name)` (MediaStore makes duplicates unique). `commit` clears `IS_PENDING`; `abort` deletes the row. `text()` and a committed file each add a `RECEIVED`/`OK` Shelf item and emit on `arrivals`; for `TEXT` and `LINK` also set the system clipboard to the text. `failed()` adds a `RECEIVED`/`FAILED` Shelf item. The service shows `ArrivalNotifier.show` only when the screen is off or the keyguard is locked (Task 12 handles the unlocked case); tapping the notification fires `openIntentFor`, and for text opens the Stage's Shelf.

- [ ] **Step 1:** Implement the two classes and wire `MediaStoreInbox` into the service in place of the logging inbox.
- [ ] **Step 2:** Add a temporary debug-only button on onboarding, `Send test items`, that trusts nothing but, for the first `Nearby` device, runs `client.pair` then sends: the text `meet at 6, gate 2`, the link `https://example.com`, and a generated 2 MiB file named `../../evil name.bin`. On the receiving phone make the service's temporary `PairPrompter` return `ALWAYS`.
- [ ] **Step 3: Verify on two phones.** Expected with the receiver locked: three notifications; pasting anywhere gives `https://example.com` (the last text item); a file `evil name.bin` of exactly 2,097,152 bytes exists in `Download/SeamShare` and nowhere else; tapping the link notification opens the browser.
- [ ] **Step 4:** Run `./gradlew :core:test :app:testDebugUnitTest`. Expected: pass.
- [ ] **Step 5:** Commit: `feat(app): inbox saves to MediaStore, records shelf, copies text`.

### Task 9: The orb

**Files:** Create `overlay/OrbController.kt`, `ui/Holo.kt`; modify `SeamService.kt`.

**Consumes:** `Prefs.orbPosition`, `Discovery.devices`, `TrustStore`.

**Produces:**
```kotlin
class OrbController(context: Context, prefs: Prefs, private val onTap: () -> Unit) {
    fun show(); fun hide(); fun setDimmed(dimmed: Boolean)
}
object Holo { val Cyan = Color(0xFF39E6FF); val Glass = Color(0xCC050B12); val Dim = Color(0x6639E6FF) /* plus PortalRing() and HoloCard() composables added in Task 10 */ }
```
Rules: overlay window type `TYPE_APPLICATION_OVERLAY`, 48 dp circle, not focusable. A drag past touch slop moves it; on release it animates to the nearer horizontal edge and saves `OrbPosition`. A touch that never passes touch slop is a tap. The orb is shown while the service runs and the overlay permission is held; hidden while the Stage is open. Dimmed (40% alpha, no pulse) when no trusted device is nearby and no visible untrusted device is nearby. Handle rotation by re-clamping from `yFraction`.

- [ ] **Step 1:** Implement and wire it into the service with `onTap` logging `orb tap`.
- [ ] **Step 2: Verify on a phone.** Expected: orb floats over the home screen and over another app; dragging and releasing snaps to the nearer edge; position survives turning SeamShare off and on; rotating the phone keeps it on screen; with the second phone's SeamShare off the orb dims within 30 seconds; `adb logcat` shows `orb tap` on a tap and not on a drag.
- [ ] **Step 3:** Commit: `feat(app): floating orb`.

### Task 10: The Stage — card, portals, fling to send

**Files:** Create `stage/StageActivity.kt`, `stage/StageViewModel.kt`, `stage/StageScreen.kt`, `stage/CardSource.kt`; modify `ui/Holo.kt`, `AndroidManifest.xml`, `SeamService.kt` (orb tap starts the Stage).

**Consumes:** `classifyClipboardText`, `pickPortal`, `PortalSpot`, `SeamClient.send`, `ShelfRepository`, `Discovery`, `TrustStore`.

**Produces:**
```kotlin
data class OutItem(val meta: ItemMeta, val body: ItemBody, val text: String?, val uri: String?)
sealed interface Card { object None : Card; data class Ready(val items: List<OutItem>, val label: String, val thumbnail: Uri?) : Card }
object CardSource {
    fun fromClipboard(context: Context): Card            // call only after the window has focus
    fun fromUris(context: Context, uris: List<Uri>): Card
    fun fromShareIntent(context: Context, intent: Intent): Card   // ACTION_SEND text or stream, ACTION_SEND_MULTIPLE
}
data class Portal(val device: NearbyDevice, val progress: Float?)   // progress null when idle, 0f..1f while sending
class StageViewModel(graph: AppGraph) : ViewModel() {
    val card: StateFlow<Card>; val portals: StateFlow<List<Portal>>     // trusted ∩ nearby
    fun setCard(card: Card)
    fun sendTo(deviceId: String, onDone: () -> Unit)   // sends items one after another; adds one SENT Shelf item per item (OK or FAILED)
}
// StageActivity extras: EXTRA_OPEN_SHELF = "open_shelf" (Boolean)
```
Rules: `StageActivity` uses a translucent, no-animation theme, `launchMode="singleTask"`, excluded from recents, and has intent filters for `ACTION_SEND` and `ACTION_SEND_MULTIPLE` with `*/*` (label `SeamShare`), and for `android.intent.action.PROCESS_TEXT` with `text/plain` (added 2026-12-11: this puts `SeamShare` in the text-selection menu beside Copy / Select all in most apps; `CardSource.fromShareIntent` reads `Intent.EXTRA_PROCESS_TEXT` and classifies it with `classifyClipboardText`, so the Stage opens with the selected text as the card). Background scrim `Holo.Glass`. Clipboard is read in `onWindowFocusChanged(true)`, once per launch, unless a share intent supplied the card. Clipboard mapping: `ClipClass.Text` → `TEXT` named `Text`; `Link` → `LINK` named with the URL host; `AsFile` → `FILE` named `clipboard.txt`, mime `text/plain`; a clipboard image URI → `IMAGE`; `Empty` or anything else → `Card.None`. Kind for picked URIs by mime: `image/*` → `IMAGE`, `video/*` → `VIDEO`, else `FILE`; name and size from `OpenableColumns`. `+ Files` launches `OpenMultipleDocuments(arrayOf("*/*"))`. Layout as in the spec sketch: portals in a row at the top (evenly spaced, device name under each, plus the `New device` node at the right end, inert until Task 11), the card centred, `+ Files` and `Shelf` at the bottom. With `Card.None` show the hint `Copy something or add files`. With no portals show `No trusted phones nearby`. The card is draggable; on release compute velocity in dp/s and call `pickPortal` with the portal centres; null → spring back; an id → animate the card into that portal, call `sendTo`, show ring progress on the portal, and `finish()` when done (after a 600 ms failure flash in red if any item failed). Tap on the scrim or Back finishes without sending. The Stage keeps the screen's content URIs readable only for its own lifetime, so `sendTo` runs in a scope that outlives configuration change but is cancelled if the activity is destroyed before sending starts.

- [ ] **Step 1:** Implement `CardSource`, the view model, the screen, the manifest entries, and the orb's `onTap` → `startActivity(StageActivity)`.
- [ ] **Step 2: Verify on two phones** (trust still seeded by Task 8's temporary `ALWAYS` prompter; pair once with the debug button). Expected: copy a sentence in any app, tap orb, the sentence is on the card; fling up; Stage closes; the sentence can be pasted on the other phone. Copy a URL → received as a link. Nothing copied (clear clipboard) → hint text, `+ Files` still works. `+ Files` with three photos → three files arrive in `Pictures/SeamShare`. A 300 MB+ video shows progress on the portal and arrives with the same byte size. From the gallery, Share → SeamShare opens the Stage with that photo as the card. A slow or downward drag springs back. Back and scrim tap close without sending. Turn off Wi-Fi on the receiver mid-video: the Stage flashes red and closes within about 35 seconds, the sender's database has a FAILED row, and the receiver has no partial file.
- [ ] **Step 3:** Run `./gradlew :core:test :app:testDebugUnitTest`. Expected: pass.
- [ ] **Step 4:** Commit: `feat(app): stage with clipboard card, pickers, share target, fling send`.

### Task 11: New devices — branch view and Allow prompts

**Files:** Create `stage/BranchView.kt`, `overlay/PairPromptOverlay.kt`; modify `StageScreen.kt`, `StageViewModel.kt`, `SeamService.kt`, `OnboardingScreen.kt` (remove the `Send test items` button and the `Nearby` list).

**Consumes:** `SeamClient.pair`, `PairResult`, `PairPrompter`, `TrustStore`, `OnceGrants`.

**Produces:**
```kotlin
class PairPromptOverlay(context: Context) : PairPrompter    // overlay when unlocked, notification with 3 actions when locked; 60 s then null
// in StageViewModel:
val strangers: StateFlow<List<NearbyDevice>>     // nearby, visible == true, not trusted, not blocked
fun shareWithNew(device: NearbyDevice, onDone: (PairResult) -> Unit)   // pair, then on Allowed send the current card with the returned secret
```
Rules: tapping `New device` replaces the portal row with the branch view: lines growing from the node to one labelled end per stranger (Compose Canvas; fan them evenly across the width; scroll horizontally beyond 6). No strangers → `No new phones found`. Tapping an end with a card ready shows the dialog `Share with <name>?` (`Share` / `Cancel`); with `Card.None` the dialog still appears and pairing proceeds without sending. On `Share`: show `Waiting for <name>…` on that branch, call `pair`. `Allowed(always=true)` → `trust.trust(peer.id, peer.name, secret)` then send; `Allowed(always=false)` → send with the secret and do not store it; `Blocked`/`Refused` → `<name> declined`; `NoAnswer` → `No answer`; `Unreachable` → `Couldn't reach <name>`. Receiver prompt: card `Allow <name> to share with this phone?` with buttons `Just this once`, `Always trust`, `Block`, in a focusable-for-touch overlay at the top of the screen; dismissing it any other way counts as no answer. The service passes this prompter to `SeamServer` in place of the temporary one.

- [ ] **Step 1:** Implement and wire. Delete the temporary prompter and debug button.
- [ ] **Step 2: Verify on two phones**, after clearing app data on both. Expected: A's Stage shows `No trusted phones nearby`; `New device` shows B on a branch; tapping it shows `Share with <B>?`; on `Share`, B shows the Allow card and has received nothing yet (Shelf empty, no file); `Just this once` → the item arrives, and neither phone lists the other under `Trusted devices`; repeating and choosing `Always trust` → both phones list each other, B now appears as a portal on A and A on B, and flinging in either direction needs no prompt. On a third attempt from fresh data choose `Block` → A sees `<B> declined`, B lists A as blocked, further requests from A raise nothing on B. Turn `Visible to new devices` off on B (unpaired state) → B vanishes from A's branch view within 30 seconds. Ignoring a prompt for 60 s → A shows `No answer`, and an immediate retry shows `<B> declined` with no prompt on B. With B locked, the request arrives as a notification with the three actions.
- [ ] **Step 3:** Commit: `feat(app): branch view pairing with once/always/block`.

### Task 12: Arrival overlay

**Files:** Create `overlay/ArrivalOverlay.kt`; modify `SeamService.kt`, `ui/Holo.kt`.

**Consumes:** `MediaStoreInbox.arrivals`, `openIntentFor`, `ArrivalNotifier`.

**Produces:**
```kotlin
class ArrivalOverlay(context: Context) { fun show(item: ShelfItem); fun dismiss() }
```
Rules: the service collects `arrivals`; unlocked and screen on → `ArrivalOverlay.show`, otherwise `ArrivalNotifier.show`. The overlay is a top-anchored window sized to its content (so the app underneath stays usable): a portal ring opens (about 300 ms), the card drops out below it. Card content by kind: `TEXT` → first 4 lines and the caption `Copied`; `LINK` → host and URL, buttons `Open` and `Copy`, caption `Copied`; `IMAGE`/`VIDEO` → thumbnail (`ContentResolver.loadThumbnail`) and name; `FILE` → name and human-readable size. Header line: `From <peerName>`. Tap on an image, video or file card fires `openIntentFor`. The card leaves 6 seconds after the most recent arrival, or on a horizontal swipe. A new arrival while one is showing stacks on top with a count badge (`3 items`); tapping a stack opens the Stage with `EXTRA_OPEN_SHELF = true`.

- [ ] **Step 1:** Implement and wire.
- [ ] **Step 2: Verify on two phones.** Expected: with B unlocked inside another app, a text from A opens the portal over that app, the card reads the text with `Copied`, and it disappears after about 6 seconds while the app underneath stayed scrollable; a photo shows a thumbnail and opens in the gallery on tap; three photos sent together show one stack reading `3 items`; swiping removes it at once; with B locked, a notification appears instead and no overlay shows on unlock.
- [ ] **Step 3:** Commit: `feat(app): portal arrival overlay`.

### Task 13: Shelf

**Files:** Create `stage/ShelfSheet.kt`; modify `StageScreen.kt`, `StageViewModel.kt`, `StageActivity.kt`.

**Consumes:** `ShelfRepository`, `openIntentFor`, `CardSource`.

**Produces:** `StageViewModel.shelf: StateFlow<List<ShelfItem>>`, `fun resend(item: ShelfItem)` (sets the Stage card from the item's text or uri and closes the sheet), `fun deleteFromShelf(rowId: Long)`.

Rules: `Shelf` opens a bottom sheet listing items newest first: an arrow for direction (`↑` sent, `↓` received), the name or first line of text, `to <name>` / `from <name>`, relative time, and `Failed` in red for failed rows. Tap: text and links → copy and show `Copied`; links also offer `Open`; files → `openIntentFor`. Long-press → menu `Send again`, `Delete`. `Send again` on an item whose file no longer opens shows `File no longer available`. Empty state: `Nothing shared yet`. `EXTRA_OPEN_SHELF` opens the sheet on launch.

- [ ] **Step 1:** Implement.
- [ ] **Step 2: Verify on two phones.** Expected: after the earlier tasks' transfers both phones list sent and received items in order with correct names; tap on a received text then paste gives that text; long-press → `Send again` puts it back on the card and a fling delivers it; `Delete` removes the row and the photo is still in the gallery; a failed transfer shows `Failed`.
- [ ] **Step 3:** Commit: `feat(app): shelf history`.

### Task 14: Tool rules and zip (core)

Added 2026-12-11 with the spec's "Tools" section.

**Files:** Create `core/src/main/kotlin/dev/seamshare/core/Tools.kt`, test `ToolsTest.kt`.

**Consumes:** `ItemMeta`, `Kind`, `sanitizeFileName`.

**Produces:**
```kotlin
enum class Tool { COMPRESS_IMAGES, TO_JPEG, TO_PNG, TO_PDF, MERGE_PDF, SHRINK_PDF, COMPRESS_VIDEO, ZIP }
fun availableTools(items: List<ItemMeta>): List<Tool>          // in enum order
fun outputName(tool: Tool, inputNames: List<String>): String   // already sanitised
class ZipSource(val name: String, val open: () -> java.io.InputStream)
fun zipTo(out: java.io.OutputStream, entries: List<ZipSource>, onProgress: (bytesRead: Long) -> Unit = {})
```
`availableTools` rules: empty list, or any item of kind `TEXT`/`LINK` → empty. All `image/*` → `COMPRESS_IMAGES`, `TO_JPEG` (only if some item is not `image/jpeg`), `TO_PNG` (only if some item is not `image/png`), `TO_PDF`. All `application/pdf`: two or more → `MERGE_PDF`; exactly one → `SHRINK_PDF`. Only images and PDFs with both present → `MERGE_PDF`. All `video/*` → `COMPRESS_VIDEO`. `ZIP` is added last for any non-empty file list, except a single item whose mime is `application/zip`. Mime comparison is case-insensitive.

`outputName` rules (`base` = first input name without its last extension; result passed through `sanitizeFileName`): `COMPRESS_IMAGES` → `<base>-small.jpg`; `TO_JPEG` → `<base>.jpg`; `TO_PNG` → `<base>.png`; `TO_PDF` → `<base>.pdf` for one input, `images.pdf` for several; `MERGE_PDF` → `merged.pdf`; `SHRINK_PDF` → `<base>-small.pdf`; `COMPRESS_VIDEO` → `<base>-small.mp4`; `ZIP` → `<base>.zip` for one input, `files.zip` for several.

`zipTo` rules: entry names are `sanitizeFileName(name)`; a repeated name becomes `a (2).txt`, `a (3).txt`; each source is opened, copied with a 64 KiB buffer and closed in turn (constant memory); `onProgress` reports the running total of bytes read as `Long`; if a source throws, the exception propagates and every opened stream is closed.

- [ ] **Step 1: Write failing tests** in `ToolsTest`:
```kotlin
@Test fun nothingForEmptyOrText() { /* emptyList -> empty; one TEXT item -> empty; image + LINK -> empty */ }
@Test fun imagesOfferCompressConvertPdfZip() { /* two image/jpeg -> [COMPRESS_IMAGES, TO_PNG, TO_PDF, ZIP]; one image/png -> [COMPRESS_IMAGES, TO_JPEG, TO_PDF, ZIP]; image/heic -> includes both TO_JPEG and TO_PNG */ }
@Test fun pdfsMergeOrShrink() { /* one pdf -> [SHRINK_PDF, ZIP]; two pdfs -> [MERGE_PDF, ZIP]; pdf + image -> [MERGE_PDF, ZIP] */ }
@Test fun videosCompress() { /* video/mp4 -> [COMPRESS_VIDEO, ZIP] */ }
@Test fun mixedFilesOnlyZip() { /* pdf + video -> [ZIP]; a single application/zip -> empty; mime "IMAGE/JPEG" treated as image/jpeg */ }
@Test fun outputNames() { /* ("IMG 1.heic") TO_JPEG -> "IMG 1.jpg"; COMPRESS_IMAGES ("a.png") -> "a-small.jpg"; TO_PDF one -> "a.pdf", two -> "images.pdf"; MERGE_PDF -> "merged.pdf"; SHRINK_PDF ("r.pdf") -> "r-small.pdf"; COMPRESS_VIDEO ("v.mov") -> "v-small.mp4"; ZIP one ("a.txt") -> "a.zip", two -> "files.zip"; ("../../x.png") TO_JPEG -> "x.jpg"; name without extension ("notes") ZIP -> "notes.zip" */ }
@Test fun zipRoundTrips() { /* three sources incl. 3 MiB random bytes; read back with ZipInputStream; contents equal byte for byte */ }
@Test fun zipMakesDuplicateNamesUnique() { /* "a.txt","a.txt","a.txt" -> entries "a.txt","a (2).txt","a (3).txt" */ }
@Test fun zipSanitisesEntryNames() { /* "../../evil.txt" -> entry "evil.txt" */ }
@Test fun zipProgressReachesTotal() { /* last callback == sum of source sizes; never decreases */ }
@Test fun zipClosesSourcesWhenOneFails() { /* second source throws on read -> IOException propagates; first and second streams both closed */ }
```
- [ ] **Step 2:** Run `./gradlew :core:test --tests "*ToolsTest"`. Expected: compilation fails.
- [ ] **Step 3:** Implement `Tools.kt`.
- [ ] **Step 4:** Run `./gradlew :core:test`. Expected: every core test passes.
- [ ] **Step 5:** Commit: `feat(core): tool availability rules, output names, zip`.

### Task 15: Tools on the Stage (app)

**Files:** Create `tools/ToolRunner.kt`, `tools/ImageTools.kt`, `tools/PdfTools.kt`, `tools/VideoTools.kt`, `stage/ToolsBranch.kt`, `app/src/main/res/xml/file_paths.xml`; modify `StageScreen.kt`, `StageViewModel.kt`, `SeamService.kt`, `AndroidManifest.xml`, `gradle/libs.versions.toml`, `app/build.gradle.kts`.

**Consumes:** `Tool`, `availableTools`, `outputName`, `zipTo`, `OutItem`, `Card`, `CardSource`, the MediaStore save logic from `MediaStoreInbox`.

**Produces:**
```kotlin
class ToolFailed(message: String) : Exception(message)
class ToolRunner(context: Context) {
    /** Runs off the main thread; returns the new card items; throws ToolFailed. Cancellable. */
    suspend fun run(tool: Tool, items: List<OutItem>, onProgress: (Float) -> Unit): List<OutItem>
    fun clearOld()        // deletes files in cacheDir/tools older than 24 h
}
// in StageViewModel:
val tools: StateFlow<List<Tool>>            // availableTools(current card's metas)
val toolProgress: StateFlow<Float?>         // null when idle
val toolMessage: StateFlow<String?>         // one-line result or failure text
fun applyTool(tool: Tool)                   // replaces the card with the result
fun saveCard()                              // only for a tool-result card
```
Libraries (latest stable, added to the version catalog): `com.tom-roush:pdfbox-android` for merging PDFs; `androidx.media3:media3-transformer` (with its required companions) for video. Everything else uses the platform (`ImageDecoder`/`BitmapFactory`, `android.graphics.pdf.PdfDocument`, `PdfRenderer`).

Rules:
- **Node and branch.** A `Tools` node sits on the portal row immediately left of `New device`. It is dimmed and inert when `tools` is empty. Tapping it replaces the portal row with a branch (same drawing as `BranchView`) with one labelled end per tool, labels: `Compress`, `To JPEG`, `To PNG`, `To PDF`, `Merge PDF`, `Shrink PDF`, `Compress video`, `Zip`. Tapping an end calls `applyTool` and returns to the portal row; the tapped node shows ring progress while `toolProgress` is not null. Back while a tool runs cancels it and keeps the original card.
- **Result card.** On success the card becomes the result: label = new file name (or `N files`), with a caption `<before size> → <after size>` in human-readable units. A `Save` button appears beside `+ Files` only for a tool-result card; it copies each result into `Pictures/SeamShare`, `Movies/SeamShare` or `Download/SeamShare` by mime (reuse the inbox's MediaStore insert; do not add a Shelf row) and shows `Saved`. Flinging a result card sends it exactly like any other card.
- **Failure.** Any exception → card unchanged, `toolMessage` = `Couldn't <label lower-case>`; a password-protected PDF → `PDF is locked`. No partial output file is left.
- **Output.** Results are written to `cacheDir/tools/<uuid>/<outputName(...)>` and exposed through a `FileProvider` with authority `dev.seamshare.files`; `OutItem.uri` is the provider URI, `body` is a `Stream` over the file, `meta.size` is the real file length. `SeamService` calls `clearOld()` on start.
- **Per tool.**
  - `COMPRESS_IMAGES` (each image): decode honouring EXIF orientation, scale down so the long side is at most 2560 px (never up), encode JPEG quality 80. If the output is not smaller than the input keep the original item; if none got smaller, `toolMessage` = `Already small`.
  - `TO_JPEG` / `TO_PNG` (each image): re-encode at full resolution, JPEG quality 92 on white for transparent sources; items already in the target format pass through unchanged.
  - `TO_PDF`: one `PdfDocument`, one page per image in card order, page sized to the image scaled to fit A4 at 150 dpi (1240 × 1754 px) keeping its aspect ratio.
  - `MERGE_PDF`: images are first turned into single-page PDFs as in `TO_PDF`, then all inputs are merged in card order with PdfBox `PDFMergerUtility`, using temp-file-backed memory settings.
  - `SHRINK_PDF`: render each page with `PdfRenderer` at 150 dpi (long side capped at 2000 px), write as JPEG quality 70 pages into a `PdfDocument`. After success append ` · pages are now images` to the caption. If the output is not smaller keep the original and show `Already small`.
  - `COMPRESS_VIDEO`: Media3 `Transformer` to H.264 + AAC in MP4, short side at most 720 px (never up); progress from the transformer; cancel on coroutine cancellation.
  - `ZIP`: `zipTo` over the items' streams into the output file.
- **Memory.** One bitmap or page in memory at a time; recycle after use; sizes as `Long`.

- [ ] **Step 1:** Add the libraries, the `FileProvider` (manifest + `file_paths.xml` for `cache-path tools/`), and implement `ToolRunner` with the three helpers.
- [ ] **Step 2:** Implement `ToolsBranch`, the view-model members, the `Tools` node, result caption and `Save`.
- [ ] **Step 3:** Run `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 4: Verify on two phones.** Expected: with nothing on the card `Tools` is dim; pick three photos → `Tools` → `To PDF` → card reads `images.pdf` with sizes, fling → a 3-page PDF opens on the other phone; pick a 10 MB photo → `Compress` → smaller size shown, fling delivers a JPEG that opens; a PNG → `To JPEG` arrives as `.jpg`; two PDFs → `Merge PDF` → `merged.pdf` has all pages in order; one scanned PDF → `Shrink PDF` gets smaller and the caption says pages are now images; a one-minute 1080p video → `Compress video` shows progress, result plays and is smaller; a PDF plus a video → only `Zip`, and the zip opens with both inside; `Save` puts the result in the right SeamShare folder and nothing is sent; Back during `Compress video` restores the original card; a password-protected PDF in `Merge PDF` shows `PDF is locked`.
- [ ] **Step 5:** Commit: `feat(app): on-phone tools — compress, convert, merge, zip`.

### Task 16: Hologram pass, checklist, full run

**Files:** Modify `ui/Holo.kt` and the screens that use it; create `docs/manual-checklist.md`; modify the spec's status line.

- [ ] **Step 1:** Apply one consistent look through `Holo`: `Glass` scrim, 1 dp `Cyan` outlines with a soft outer glow, a rotating segmented portal ring, a pulsing orb, card frame with clipped corners, monospace captions. Animate: Stage fade-in 150 ms; card into portal 250 ms with shrink and fade; branch lines growing 400 ms; arrival ring 300 ms. First pass only; refinement is a later round per the spec.
- [ ] **Step 2:** Write `docs/manual-checklist.md`: every "Verify on two phones" expectation from Tasks 7 to 15 as a checkbox list grouped by task, plus: receive with the app swiped away from recents; receive after reboot; both phones named identically still pair and show as separate entries; rename a trusted phone and see the new name on the other within 30 seconds.
- [ ] **Step 3:** Run `./gradlew clean :core:test :app:testDebugUnitTest :app:assembleDebug`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 4:** Install the fresh APK on both phones and run the whole checklist. Record each result in the checklist file; fix anything that fails before continuing.
- [ ] **Step 5:** Change the spec's status line to `Status: implemented (v1)`. Commit: `feat: hologram visual pass and manual checklist`.
