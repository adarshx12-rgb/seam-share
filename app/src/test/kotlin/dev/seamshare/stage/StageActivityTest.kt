package dev.seamshare.stage

import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.seamshare.service.SeamApp
import dev.seamshare.service.graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections

/** The Stage's lifecycle: the orb stays hidden for the `+ Files` picker across a rotation. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SeamApp::class)
class StageActivityTest {
    private val app = ApplicationProvider.getApplicationContext<SeamApp>()

    @Test
    fun aRotationWhileThePickerHoldsTheOrbNeverShowsIt() {
        val shown = Collections.synchronizedList(ArrayList<Boolean>())
        val watch = CoroutineScope(Dispatchers.Unconfined)
        watch.launch { app.graph.stageShown.collect { shown += it } }
        val controller = Robolectric.buildActivity(StageActivity::class.java, Intent(app, StageActivity::class.java)).setup()
        assertTrue(app.graph.stageShown.value)
        // `+ Files`: the picker opens over the Stage, which stops.
        StageActivity::class.java.getDeclaredMethod("pickFiles").apply { isAccessible = true }.invoke(controller.get())
        controller.pause().stop()
        assertTrue(app.graph.stageShown.value) // held for the picker
        shown.clear()
        controller.recreate() // a rotation while the picker is open
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("the orb came back during the rotation: $shown", false in shown)
        assertTrue(app.graph.stageShown.value)
        // Finishing still brings the orb back.
        controller.get().finish()
        controller.destroy()
        assertEquals(false, app.graph.stageShown.value)
        watch.cancel()
    }
}
