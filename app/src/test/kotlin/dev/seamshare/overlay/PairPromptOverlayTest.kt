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
import android.os.PowerManager
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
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
import org.robolectric.shadows.ShadowSettings
import java.time.Duration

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
    private fun prompter(
        known: TrustStore,
        timeoutMs: Long = PairPromptOverlay.TIMEOUT_MS,
        // Each read an hour later: these tests ask again at once, which the real throttle would refuse.
        throttle: PromptThrottle = PromptThrottle(object : () -> Long { var t = 0L; override fun invoke() = (t++) * 3_600_000 }),
        sdk: Int = android.os.Build.VERSION.SDK_INT,
    ) = PairPromptOverlay(app, known, timeoutMs, Handler(Looper.getMainLooper()).asCoroutineDispatcher(), throttle, sdk)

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
        // Posted again on screen-off or unlock: it must not buzz a second time.
        assertTrue(n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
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
    fun anAlreadyTrustedIdPutsTheHintOnTheFirstLine() {
        val pending = ask(prompter(Known(Peer("p", "Pixel", PeerStatus.TRUSTED, ByteArray(32)))))
        val n = posted()!!
        assertEquals(ALREADY_TRUSTED_LINE, n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Allow Pixel to share with this phone?", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("Allow Pixel to share with this phone?", n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        pending.cancel()
    }

    @Test
    fun aThrottledRequestShowsNothing() {
        val throttle = PromptThrottle { 0L }.apply { ended(answered = false) } // a prompt just went unanswered
        val pending = scope.async { prompter(Known(), throttle = throttle).ask(PeerInfo("p", "Pixel")) }
        idleUntil { pending.isCompleted }
        assertNull(pending.getCompleted())
        assertNull(posted())
    }

    // --- what the throttle is told, through ask ---

    /** A clock that stands still: after an unanswered end the 20 s gap holds; after an answer it does not. */
    private fun stillThrottle() = PromptThrottle { 0L }

    @Test
    fun aTimeoutEndsThePromptUnanswered() {
        val throttle = stillThrottle()
        val pending = ask(prompter(Known(), timeoutMs = 200, throttle = throttle))
        idleUntil { pending.isCompleted && PairPromptOverlay.isIdle() }
        assertFalse(throttle.mayStart())
    }

    @Test
    fun aCancelledRequestEndsThePromptUnanswered() {
        val throttle = stillThrottle()
        val pending = ask(prompter(Known(), throttle = throttle))
        pending.cancel()
        idleUntil { PairPromptOverlay.isIdle() }
        assertFalse(throttle.mayStart())
    }

    @Test
    fun aTappedNotificationAnswerEndsThePromptAnswered() {
        val throttle = stillThrottle()
        val pending = ask(prompter(Known(), throttle = throttle))
        answer(posted()!!.action("Block"))
        idleUntil { pending.isCompleted && PairPromptOverlay.isIdle() }
        assertTrue(throttle.mayStart())
    }

    @Test
    fun aTappedCardAnswerEndsThePromptAnswered() {
        unlockWithOverlays()
        val throttle = stillThrottle()
        val pending = askWithCard(prompter(Known(), throttle = throttle))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ANSWER_ARM_MS))
        card()!!.button("Just this once")!!.performClick()
        idleUntil { pending.isCompleted && PairPromptOverlay.isIdle() }
        assertTrue(throttle.mayStart())
    }

    // --- Android 10–11: `Allow` only from an unlocked phone ---

    private fun titles(n: Notification) = n.actions.map { it.title.toString() }

    private fun text(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    @Test
    fun onAndroid11AFullNotificationLosesItsAllowActionsWhenTheScreenGoesOff() {
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        ShadowSettings.setCanDrawOverlays(false) // unlocked, but no card: the full notification
        val pending = ask(prompter(Known(), sdk = 30))
        val full = posted()!!
        assertEquals(listOf("Just this once", "Always trust", "Block"), titles(full))
        val allow = full.actions.map { it.actionIntent }

        shadowOf(app.getSystemService(PowerManager::class.java)).turnScreenOn(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
        val blockOnly = posted()!!
        assertEquals(listOf("Block"), titles(blockOnly))
        assertEquals("Unlock to answer", text(blockOnly))
        assertTrue(shadowOf(allow[0]).isCanceled) // a tap on a stale `Allow` does nothing
        assertTrue(shadowOf(allow[1]).isCanceled)
        assertFalse(pending.isCompleted)
        pending.cancel()
    }

    @Test
    fun onAndroid11AnUnlockWithoutTheOverlayPostsTheFullNotificationAgain() {
        ShadowSettings.setCanDrawOverlays(false) // locked (see lockThePhone): Block only
        val pending = ask(prompter(Known(), sdk = 30))
        assertEquals(listOf("Block"), titles(posted()!!))

        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        shadowOf(Looper.getMainLooper()).idle()
        val full = posted()!!
        assertEquals(listOf("Just this once", "Always trust", "Block"), titles(full))
        assertNull(text(full)) // no `Unlock to answer` on an unlocked phone
        answer(full.action("Always trust"))
        idleUntil { pending.isCompleted }
        assertEquals(PairDecision.ALWAYS, pending.getCompleted())
    }

    @Test
    fun onAndroid11AHintAndBlockOnlySayUnlockToAnswerWhenCollapsed() {
        val pending = ask(prompter(Known(Peer("p", "Pixel", PeerStatus.TRUSTED, ByteArray(32))), sdk = 30))
        val n = posted()!!
        assertEquals(ALREADY_TRUSTED_LINE, n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertTrue(text(n)!!.endsWith(UNLOCK_TO_ANSWER))
        pending.cancel()
    }

    @Test
    fun afterCloseARequestShowsNothing() {
        val overlay = prompter(Known())
        overlay.close()
        val pending = scope.async { overlay.ask(PeerInfo("p", "Pixel")) }
        idleUntil { pending.isCompleted }
        assertNull(pending.getCompleted())
        assertNull(posted())
    }

    // --- the card (unlocked) ---

    private fun unlockWithOverlays() {
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        ShadowSettings.setCanDrawOverlays(true)
    }

    /** The request card's window, read from the framework's own window list. */
    private fun card(): View? {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null)
        val views = global.getDeclaredField("mViews").apply { isAccessible = true }.get(instance) as List<*>
        return views.filterIsInstance<View>()
            .singleOrNull { (it.layoutParams as? WindowManager.LayoutParams)?.title?.toString() == "SeamShare request" }
    }

    private fun View.button(label: String): Button? = when {
        this is Button && text.toString() == label -> this
        this is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).button(label) }
        else -> null
    }

    private fun askWithCard(overlay: PairPromptOverlay): Deferred<PairDecision?> =
        scope.async { overlay.ask(PeerInfo("p", "Pixel")) }.also { idleUntil { card() != null } }

    @Test
    fun theCardsAnswersWakeAfter800ms() {
        unlockWithOverlays()
        // The request runs on this test's main looper: once the card is up, everything an answer
        // would set off happens when the looper is idled, on the looper's own clock.
        val looper = shadowOf(Looper.getMainLooper())
        val mainScope = CoroutineScope(SupervisorJob() + Handler(Looper.getMainLooper()).asCoroutineDispatcher())
        try {
            val pending = mainScope.async { prompter(Known()).ask(PeerInfo("p", "Pixel")) }
            idleUntil { card() != null }
            val always = card()!!.button("Always trust")!!
            assertFalse(always.isEnabled)
            assertTrue(always.filterTouchesWhenObscured)
            always.performClick() // too early: not an answer
            looper.idleFor(Duration.ofMillis(ANSWER_ARM_MS - 1))
            looper.idle()
            assertFalse(pending.isCompleted)
            assertTrue(card() != null)
            assertFalse(always.isEnabled)
            looper.idleFor(Duration.ofMillis(1))
            assertTrue(always.isEnabled)
            always.performClick()
            looper.idle()
            assertTrue(pending.isCompleted)
            assertEquals(PairDecision.ALWAYS, pending.getCompleted())
            assertNull(card())
        } finally {
            mainScope.cancel()
        }
    }

    @Test
    fun aTouchThroughAWindowLyingOverTheCardIsNotAnAnswerAndTheCardSaysWhy() {
        unlockWithOverlays()
        val pending = askWithCard(prompter(Known()))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ANSWER_ARM_MS))
        val once = card()!!.button("Just this once")!!
        val hint = card()!!.textView(OBSCURED_HINT)!!
        assertEquals(View.GONE, hint.visibility)
        once.dispatchTouchEvent(touch(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_OBSCURED))
        once.dispatchTouchEvent(touch(MotionEvent.ACTION_UP, MotionEvent.FLAG_WINDOW_IS_OBSCURED))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(pending.isCompleted)
        assertEquals(View.VISIBLE, hint.visibility)
        assertEquals("Another app is covering this — close it or swipe this away", hint.text.toString())
        pending.cancel()
    }

    @Test
    fun aTapWhileAnotherAppsWindowOverlapsTheCardSomewhereIsStillAnAnswer() {
        unlockWithOverlays()
        val pending = askWithCard(prompter(Known()))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ANSWER_ARM_MS))
        val once = card()!!.button("Just this once")!!
        once.dispatchTouchEvent(touch(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED))
        once.dispatchTouchEvent(touch(MotionEvent.ACTION_UP, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED))
        idleUntil { pending.isCompleted }
        assertEquals(PairDecision.ONCE, pending.getCompleted())
    }

    private fun View.textView(text: String): android.widget.TextView? = when {
        this is android.widget.TextView && this !is Button && this.text.toString() == text -> this
        this is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).textView(text) }
        else -> null
    }

    private fun touch(action: Int, flags: Int): MotionEvent {
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { x = 1f; y = 1f })
        return MotionEvent.obtain(0, 0, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, flags)
    }

    @Test
    fun aCardRemovedByTheSystemIsNoAnswer() {
        unlockWithOverlays()
        val pending = askWithCard(prompter(Known()))
        app.getSystemService(WindowManager::class.java).removeViewImmediate(card()!!)
        idleUntil { pending.isCompleted }
        assertNull(pending.getCompleted())
    }
}
