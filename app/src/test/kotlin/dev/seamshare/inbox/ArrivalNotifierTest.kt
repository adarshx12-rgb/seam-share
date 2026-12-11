package dev.seamshare.inbox

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import dev.seamshare.core.Kind
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ArrivalNotifierTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun theLockScreenShowsOnlyTheSender() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val item = ShelfItem(
            rowId = 7, direction = Direction.RECEIVED, peerId = "p", peerName = "Pixel", kind = Kind.TEXT,
            name = "Text", size = 17, mime = "text/plain", text = "the door code is 4711", uri = null,
            state = ShelfState.OK, atMs = 1_000,
        )
        ArrivalNotifier(app).show(item)

        val posted = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.single()
        assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
        assertEquals("the door code is 4711", posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val public = posted.publicVersion
        assertNotNull(public)
        assertEquals("From Pixel", public!!.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertNull(public.extras.getCharSequence(Notification.EXTRA_TEXT))
    }
}
