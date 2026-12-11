package dev.seamshare.overlay

import android.app.Application
import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import dev.seamshare.core.Kind
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.TrustStore
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfState
import dev.seamshare.stage.StageActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSettings
import java.time.Duration

/**
 * The overlay window's life: shown, stacked, timed out (not mid-drag), swiped or dismissed by
 * accessibility, removed on screen-off, a lock or a revoked permission; and its taps.
 */
@RunWith(RobolectricTestRunner::class)
class ArrivalOverlayTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val looper = shadowOf(Looper.getMainLooper())
    private val overlay = ArrivalOverlay(app, Handler(Looper.getMainLooper()).asCoroutineDispatcher())

    @After
    fun tearDown() = overlay.dismiss()

    private fun text(s: String) = ShelfItem(
        rowId = 1, direction = Direction.RECEIVED, peerId = "p", peerName = "Pixel", kind = Kind.TEXT, name = "Text",
        size = s.length.toLong(), mime = "text/plain", text = s, uri = null, state = ShelfState.OK, atMs = 0,
    )

    /** The arrival windows added and not removed, read from the framework's own window list. */
    private fun windows(): List<View> {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null)
        val views = global.getDeclaredField("mViews").apply { isAccessible = true }.get(instance) as List<*>
        return views.filterIsInstance<View>()
            .filter { (it.layoutParams as? WindowManager.LayoutParams)?.title?.toString() == "SeamShare arrival" }
    }

    private fun texts(v: View): List<String> = when (v) {
        is TextView -> listOf(v.text.toString())
        is ViewGroup -> (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
        else -> emptyList()
    }

    @Test
    fun withoutTheOverlayPermissionNothingShows() {
        ShadowSettings.setCanDrawOverlays(false)
        assertFalse(overlay.show(text("hi")))
        assertTrue(windows().isEmpty())
    }

    @Test
    fun aTextShowsWithCopiedThenLeavesAfter6s() {
        ShadowSettings.setCanDrawOverlays(true)
        assertTrue(overlay.show(text("meet at 6")))
        val window = windows().single()
        assertEquals(listOf("From Pixel", "meet at 6", "Copied"), texts(window))

        looper.idleFor(Duration.ofMillis(ARRIVAL_LINGER_MS - 1))
        assertEquals(1, windows().size)
        looper.idleFor(Duration.ofMillis(1))
        assertTrue(windows().isEmpty())
    }

    @Test
    fun aSecondArrivalStacksAndRestartsThe6s() {
        ShadowSettings.setCanDrawOverlays(true)
        overlay.show(text("one"))
        looper.idleFor(Duration.ofMillis(4_000))
        overlay.show(text("two"))
        overlay.show(text("three"))

        val window = windows().single()
        assertEquals(listOf("From Pixel", "3 items", "three", "Copied"), texts(window))
        looper.idleFor(Duration.ofMillis(5_999))
        assertEquals(1, windows().size)
        looper.idleFor(Duration.ofMillis(1))
        assertTrue(windows().isEmpty())

        overlay.show(text("again")) // the stack started over
        assertEquals(listOf("From Pixel", "again", "Copied"), texts(windows().single()))
    }

    private fun file(name: String) = text("x").copy(kind = Kind.FILE, name = name, text = null, uri = "content://media/7", mime = "application/pdf")
    private fun link(url: String) = text(url).copy(kind = Kind.LINK, name = "Link")

    private fun card(v: View = windows().single()): SwipeCard =
        v as? SwipeCard ?: (v as ViewGroup).let { g -> (0 until g.childCount).firstNotNullOf { runCatching { card(g.getChildAt(it)) }.getOrNull() } }

    private fun touch(view: View, action: Int, x: Float) {
        val ev = MotionEvent.obtain(0, 0, action, x, 10f, 0)
        view.dispatchTouchEvent(ev)
        ev.recycle()
    }

    /** Lays the card out [widthPx] wide, as a window would, so the swipe threshold has a width to work from. */
    private fun measured(c: SwipeCard, widthPx: Int): SwipeCard {
        c.measure(View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.AT_MOST))
        c.layout(0, 0, widthPx, c.measuredHeight)
        assertEquals(widthPx, c.width)
        return c
    }

    private fun swipe(c: SwipeCard, dx: Float) {
        touch(c, MotionEvent.ACTION_DOWN, 100f)
        touch(c, MotionEvent.ACTION_MOVE, 100f + dx)
        touch(c, MotionEvent.ACTION_UP, 100f + dx)
    }

    @Test
    fun aSwipePastAThirdOfTheCardsWidthRemovesItAndAShorterOneDoesNot() {
        ShadowSettings.setCanDrawOverlays(true)
        overlay.show(text("x"))
        swipe(measured(card(), 900), 299f) // under a third of 900
        looper.idle()
        assertEquals(1, windows().size)
        swipe(measured(card(), 900), -301f) // past a third, to the left
        assertTrue(windows().isEmpty())
    }

    @Test
    fun anArrivalWhileAPairPromptCardIsUpGoesToTheNotification() {
        ShadowSettings.setCanDrawOverlays(true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prompter = PairPromptOverlay(
            app, NoPeers, ui = Handler(Looper.getMainLooper()).asCoroutineDispatcher(), throttle = PromptThrottle { 0L },
        )
        try {
            scope.launch { prompter.ask(PeerInfo("p", "Pixel")) }
            val until = System.currentTimeMillis() + 5_000
            while (!PairPromptOverlay.cardOnScreen()) {
                check(System.currentTimeMillis() < until) { "timed out" }
                looper.idle()
                Thread.sleep(5) // the prompt reads the known phones on an IO thread first
            }
            assertFalse(overlay.show(text("hi"))) // the real call: the caller then posts the notification
            assertTrue(windows().isEmpty())
        } finally {
            prompter.close()
            looper.idle()
            scope.cancel()
        }
    }

    private object NoPeers : TrustStore {
        override fun get(id: String): Peer? = null
        override fun trust(id: String, name: String, secret: ByteArray) = error("unused")
        override fun block(id: String, name: String) = error("unused")
        override fun rename(id: String, name: String) = error("unused")
        override fun forget(id: String) = error("unused")
        override fun all(): List<Peer> = emptyList()
    }

    @Test
    fun theTimerWaitsWhileTheCardIsDragged() {
        ShadowSettings.setCanDrawOverlays(true)
        overlay.show(text("x"))
        val c = card()
        touch(c, MotionEvent.ACTION_DOWN, 100f)
        touch(c, MotionEvent.ACTION_MOVE, 140f) // past the touch slop: a drag
        looper.idleFor(Duration.ofMillis(ARRIVAL_LINGER_MS * 2))
        assertEquals(1, windows().size)
        touch(c, MotionEvent.ACTION_CANCEL, 140f) // let go without a swipe: the 6 s start again
        looper.idleFor(Duration.ofMillis(ARRIVAL_LINGER_MS - 1))
        assertEquals(1, windows().size)
        looper.idleFor(Duration.ofMillis(1))
        assertTrue(windows().isEmpty())
    }

    @Test
    fun accessibilityServicesCanDismissTheCard() {
        ShadowSettings.setCanDrawOverlays(true)
        overlay.show(text("x"))
        val c = card()
        val info = c.createAccessibilityNodeInfo()
        assertTrue(info.isDismissable)
        assertTrue(info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_DISMISS })
        assertTrue(c.performAccessibilityAction(AccessibilityNodeInfo.ACTION_DISMISS, null))
        assertTrue(windows().isEmpty())
    }

    @Test
    fun aFileNoAppCanOpenSaysSoAndStays() {
        ShadowSettings.setCanDrawOverlays(true)
        shadowOf(app).checkActivities(true) // nothing can open a PDF here
        overlay.show(file("report.pdf"))
        assertTrue(card().performClick())
        assertEquals(NO_APP, texts(windows().single()).last())
    }

    @Test
    fun aTapOnAStackOpensTheShelf() {
        ShadowSettings.setCanDrawOverlays(true)
        overlay.show(text("one"))
        overlay.show(file("two.pdf"))
        assertTrue(card().performClick())
        val started = shadowOf(app).nextStartedActivity
        assertEquals(StageActivity::class.java.name, started.component?.className)
        assertTrue(started.getBooleanExtra(StageActivity.EXTRA_OPEN_SHELF, false))
        assertTrue(windows().isEmpty())
    }

    @Test
    fun aLinkShowsTheEndOfItsHostAndCopiesTheTrimmedAddress() {
        ShadowSettings.setCanDrawOverlays(true)
        overlay.show(link("  https://bank.example.com.secure-login.attacker.net/x  "))
        val host = (windows().single() as ViewGroup).let { all(it) }.filterIsInstance<TextView>()
            .first { it.text.toString() == "bank.example.com.secure-login.attacker.net" }
        assertEquals(TextUtils.TruncateAt.START, host.ellipsize)
        all(windows().single()).filterIsInstance<Button>().first { it.text == "Copy" }.performClick()
        val clip = app.getSystemService(ClipboardManager::class.java).primaryClip!!
        assertEquals("https://bank.example.com.secure-login.attacker.net/x", clip.getItemAt(0).text.toString())
    }

    private fun all(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it)) } } ?: emptyList())

    @Test
    fun aLockBeforeTheShowGivesTheNotificationAndRemovesTheCard() {
        ShadowSettings.setCanDrawOverlays(true)
        overlay.show(text("one"))
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        try {
            assertFalse(overlay.show(text("two")))
            assertTrue(windows().isEmpty())
        } finally {
            shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        }
    }

    @Test
    fun aRevokedPermissionGivesTheNotificationAndRemovesTheCard() {
        ShadowSettings.setCanDrawOverlays(true)
        overlay.show(text("one"))
        ShadowSettings.setCanDrawOverlays(false)
        assertFalse(overlay.show(text("two")))
        assertTrue(windows().isEmpty())
    }

    @Test
    fun dismissIsIdempotentAndTheScreenTurningOffRemovesTheCard() {
        ShadowSettings.setCanDrawOverlays(true)
        overlay.show(text("x"))
        overlay.dismiss()
        overlay.dismiss()
        assertTrue(windows().isEmpty())

        overlay.show(text("y"))
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        looper.idle()
        assertTrue(windows().isEmpty())
        looper.idleFor(Duration.ofMillis(10_000)) // the cancelled timer does nothing more
        assertTrue(windows().isEmpty())
    }
}
