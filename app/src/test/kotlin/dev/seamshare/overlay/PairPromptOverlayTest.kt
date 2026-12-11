package dev.seamshare.overlay

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.seamshare.core.PairDecision
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.PeerStatus
import dev.seamshare.core.TrustStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** The locked-phone form: a notification whose actions reach [PairPromptReceiver] with a token. */
@OptIn(ExperimentalCoroutinesApi::class) // Deferred.getCompleted
@RunWith(RobolectricTestRunner::class)
class PairPromptOverlayTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class Known(vararg peers: Peer) : TrustStore {
        private val list = peers.toList()
        override fun get(id: String) = list.firstOrNull { it.id == id }
        override fun trust(id: String, name: String, secret: ByteArray) = error("prompts never store trust")
        override fun block(id: String, name: String) = error("prompts never block")
        override fun rename(id: String, name: String) = error("unused")
        override fun forget(id: String) = error("unused")
        override fun all() = list
    }

    @Before
    fun lockThePhone() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
    }

    @After
    fun stop() {
        scope.cancel()
        idleUntil { PairPromptOverlay.isIdle() }
    }

    /** Runs the main looper (where the prompt's window work happens) until [done] or 5 s pass. */
    private fun idleUntil(done: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!done()) {
            check(System.currentTimeMillis() < until) { "timed out" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    /**
     * Robolectric gives each test a fresh main looper while `Dispatchers.Main` keeps a handler on
     * the first one, so the prompt's main-thread work goes through this test's looper explicitly.
     */
    private fun prompter(known: TrustStore, timeoutMs: Long = PairPromptOverlay.TIMEOUT_MS) =
        PairPromptOverlay(app, known, timeoutMs, Handler(Looper.getMainLooper()).asCoroutineDispatcher())

    private fun posted(): Notification? = shadowOf(notifications).allNotifications.singleOrNull()

    private fun ask(overlay: PairPromptOverlay, from: PeerInfo = PeerInfo("p", "Pixel")): Deferred<PairDecision?> =
        scope.async { overlay.ask(from) }.also { pending ->
            idleUntil { posted() != null || pending.isCompleted }
            if (pending.isCompleted) pending.getCompletionExceptionOrNull()?.let { throw AssertionError("ask failed", it) }
        }

    private fun Notification.action(title: String): Intent {
        val action = actions.single { it.title.toString() == title }
        return shadowOf(action.actionIntent).savedIntent
    }

    private fun answer(intent: Intent) {
        PairPromptReceiver().onReceive(app, intent)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun aLockedPhoneGetsANotificationWithTheQuestionAndThreeActions() {
        val pending = ask(prompter(Known()))
        val n = posted()!!
        assertEquals("seamshare_requests", n.channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, notifications.getNotificationChannel("seamshare_requests").importance)
        assertEquals("Sharing requests", notifications.getNotificationChannel("seamshare_requests").name.toString())
        assertEquals("Allow Pixel to share with this phone?", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(listOf("Just this once", "Always trust", "Block"), n.actions.map { it.title.toString() })
        n.actions.forEach { assertTrue(shadowOf(it.actionIntent).isImmutable) }
        assertTrue(shadowOf(n.deleteIntent).isImmutable)
        // Allowing needs the phone unlocked; blocking does not.
        assertTrue(n.actions[0].isAuthenticationRequired)
        assertTrue(n.actions[1].isAuthenticationRequired)
        assertFalse(n.actions[2].isAuthenticationRequired)
        val target = n.action("Block").component
        assertEquals(ComponentName(app, PairPromptReceiver::class.java), target)
        pending.cancel()
    }

    @Test
    fun theRightTokenAnswersAndRemovesTheNotification() {
        val pending = ask(prompter(Known()))
        answer(posted()!!.action("Always trust"))
        idleUntil { pending.isCompleted && posted() == null }
        assertEquals(PairDecision.ALWAYS, pending.getCompleted())
    }

    @Test
    fun eachActionGivesItsDecision() {
        val overlay = prompter(Known())
        for ((title, decision) in listOf("Just this once" to PairDecision.ONCE, "Block" to PairDecision.BLOCK)) {
            val pending = ask(overlay)
            answer(posted()!!.action(title))
            idleUntil { pending.isCompleted && posted() == null && PairPromptOverlay.isIdle() }
            assertEquals(decision, pending.getCompleted())
        }
    }

    @Test
    fun aWrongTokenIsIgnored() {
        val pending = ask(prompter(Known()))
        val real = posted()!!.action("Always trust")
        answer(Intent(real).putExtra(PairPromptReceiver.EXTRA_TOKEN, "0".repeat(32)))
        answer(Intent(real).apply { removeExtra(PairPromptReceiver.EXTRA_TOKEN) })
        answer(Intent(real).putExtra(PairPromptReceiver.EXTRA_TOKEN, 42)) // wrong type
        Thread.sleep(50)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(pending.isCompleted)
        assertTrue(posted() != null)
        pending.cancel()
    }

    @Test
    fun aStaleActionFromAnEarlierRequestIsIgnored() {
        val overlay = prompter(Known())
        val first = ask(overlay)
        val stale = posted()!!.action("Always trust")
        answer(posted()!!.action("Block"))
        idleUntil { first.isCompleted && PairPromptOverlay.isIdle() }

        val second = ask(overlay)
        answer(stale)
        Thread.sleep(50)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(second.isCompleted)
        answer(posted()!!.action("Just this once"))
        idleUntil { second.isCompleted }
        assertEquals(PairDecision.ONCE, second.getCompleted())
    }

    @Test
    fun swipingTheNotificationAwayIsNoAnswer() {
        val pending = ask(prompter(Known()))
        answer(shadowOf(posted()!!.deleteIntent).savedIntent)
        idleUntil { pending.isCompleted && posted() == null }
        assertNull(pending.getCompleted())
    }

    @Test
    fun noAnswerInTimeIsNullAndRemovesTheNotification() {
        val pending = ask(prompter(Known(), timeoutMs = 200))
        idleUntil { pending.isCompleted && posted() == null }
        assertNull(pending.getCompleted())
    }

    @Test
    fun cancellingTheRequestRemovesTheNotification() {
        val pending = ask(prompter(Known()))
        pending.cancel()
        idleUntil { posted() == null && PairPromptOverlay.isIdle() }
    }

    @Test
    fun closingThePrompterAnswersNothingAndRemovesTheNotification() {
        val overlay = prompter(Known())
        val pending = ask(overlay)
        overlay.close()
        idleUntil { pending.isCompleted && posted() == null }
        assertNull(pending.getCompleted())
    }

    @Test
    fun aSecondRequestWhileOneIsOpenGetsNoAnswerAtOnce() {
        val overlay = prompter(Known())
        val first = ask(overlay)
        val second = scope.async { overlay.ask(PeerInfo("q", "Other")) }
        idleUntil { second.isCompleted }
        assertNull(second.getCompleted())
        assertFalse(first.isCompleted)
        assertEquals("Allow Pixel to share with this phone?", posted()!!.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        first.cancel()
    }

    @Test
    fun anAlreadyTrustedIdShowsTheHint() {
        val pending = ask(prompter(Known(Peer("p", "Pixel", PeerStatus.TRUSTED, ByteArray(32)))))
        val text = posted()!!.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue(text, text.contains(ALREADY_TRUSTED_HINT))
        pending.cancel()
    }
}
