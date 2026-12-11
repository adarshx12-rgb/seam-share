package dev.seamshare.overlay

import android.app.Application
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import dev.seamshare.core.Kind
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfState
import kotlinx.coroutines.android.asCoroutineDispatcher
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

/** The overlay window's life: shown, stacked, timed out, swiped, removed on screen-off. */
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
