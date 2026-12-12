package dev.seamshare.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RadialGradient
import android.graphics.Shader
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import androidx.compose.ui.graphics.toArgb
import dev.seamshare.data.OrbPosition
import dev.seamshare.data.Prefs
import dev.seamshare.ui.Holo
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The floating orb: a 48 dp circle with a 4 dp glow in its own 56 dp overlay window, above every
 * app. The whole window is the touch target. A drag past touch slop (by the finger that started
 * it) moves it; on release it glides to the nearer side edge and its [OrbPosition] is saved.
 * A touch that never passes touch slop, or an accessibility click, calls [onTap]. Touches outside
 * the window go to the app underneath; the window never takes focus or the keyboard.
 *
 * Call every method on the main thread. [show], [hide] and [setDimmed] may be called in any order
 * and any number of times. [show] does nothing without the overlay permission; call it again when
 * the permission may have been granted.
 */
class OrbController(context: Context, private val prefs: Prefs, private val onTap: () -> Unit) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    /** Reads and saves the position; never cancelled, so a save started just before [hide] completes. */
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e -> Log.w(TAG, "cannot read or save the orb position", e) },
    )

    /** Android 11+: a window context for overlay windows, so window metrics and configuration are the overlay's. */
    private val windowContext: Context by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            app.createDisplayContext(defaultDisplay())
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else {
            app
        }
    }
    private val wm: WindowManager by lazy { windowContext.getSystemService(WindowManager::class.java) }

    /** True between [show] and [hide]. */
    private var wanted = false
    private var dimmed = true

    /** Where the orb rests: read from [prefs] on the first [show], then kept up to date here. */
    private var position: OrbPosition? = null
    private var loading: Job? = null

    /** Non-null while the window is added. */
    private var view: OrbView? = null
    private var params: WindowManager.LayoutParams? = null

    /** The screen the current placement was computed for; a change re-places the orb. */
    private var placedFor: Pair<OrbArea, Int>? = null
    private var snap: ValueAnimator? = null

    /** Rotation and mode size of the default display at the last check; other changes need no re-placing. */
    private var displayKey: List<Int>? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val key = displayKey()
            if (key == displayKey) return // brightness, refresh rate, …: skip the inset query
            displayKey = key
            place()
        }
    }

    /** Read from the Display object's cached info: no call to the window manager. */
    private fun displayKey(): List<Int> {
        val d = defaultDisplay()
        return listOf(d.rotation, d.mode.physicalWidth, d.mode.physicalHeight)
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            view?.screenOn = intent.action == Intent.ACTION_SCREEN_ON
        }
    }

    /** Shows the orb if the overlay permission is held; does nothing if it is already shown. */
    fun show() {
        wanted = true
        if (view != null || loading?.isActive == true) return
        if (!Settings.canDrawOverlays(app)) {
            Log.i(TAG, "no permission to draw over other apps: the orb stays hidden")
            return
        }
        val known = position
        if (known != null) {
            attach(known)
        } else {
            loading = scope.launch {
                val stored = prefs.orbPosition.first()
                position = stored
                if (wanted && view == null) attach(stored)
            }
        }
    }

    /** Removes the orb; does nothing if it is not shown. */
    fun hide() {
        wanted = false
        loading?.cancel()
        loading = null
        detach()
    }

    /** Dimmed: 40% alpha and no pulse. Kept while hidden and applied when shown. */
    fun setDimmed(dimmed: Boolean) {
        this.dimmed = dimmed
        view?.dimmed = dimmed
    }

    private fun attach(at: OrbPosition) {
        val size = windowSize()
        val area = area()
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // Screen coordinates on every version: this class keeps the orb clear of the bars itself.
            gravity = Gravity.TOP or Gravity.LEFT
            title = "SeamShare orb"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            x = orbX(at.onRight, area, size)
            y = orbY(at.yFraction, area, size)
        }
        val v = OrbView(windowContext)
        v.dimmed = dimmed
        v.screenOn = app.getSystemService(PowerManager::class.java).isInteractive
        try {
            wm.addView(v, lp)
        } catch (e: RuntimeException) { // BadTokenException, SecurityException: the permission is gone
            Log.w(TAG, "cannot show the orb", e)
            return
        }
        view = v
        params = lp
        placedFor = area to size
        displayKey = displayKey()
        app.getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main)
        val screen = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(screenReceiver, screen, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(screenReceiver, screen)
        }
    }

    private fun detach() {
        val v = view ?: return
        view = null
        params = null
        placedFor = null
        displayKey = null
        cancelSnap()
        app.getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        app.unregisterReceiver(screenReceiver)
        v.stop()
        try {
            wm.removeViewImmediate(v)
        } catch (e: RuntimeException) { // already gone
            Log.w(TAG, "cannot remove the orb", e)
        }
    }

    /**
     * After a rotation, a display change or an inset change (a taskbar, a navigation-mode switch):
     * re-places the orb from its saved fraction. Does nothing if the screen area is unchanged.
     */
    private fun place() {
        val lp = params ?: return
        val at = position ?: return
        val size = windowSize()
        val area = area()
        if (placedFor == area to size) return
        placedFor = area to size
        cancelSnap()
        view?.abandonGesture()
        lp.width = size
        lp.height = size
        lp.x = orbX(at.onRight, area, size)
        lp.y = orbY(at.yFraction, area, size)
        relayout()
    }

    /**
     * Follows a drag: the window, kept on screen and clear of the bars. Uses the screen of the last
     * placement, as reading the insets is a call to the system; [place] keeps it current.
     */
    private fun dragTo(x: Int, y: Int) {
        val lp = params ?: return
        val area = placedFor?.first ?: return
        lp.x = clampOrbX(x, area, lp.width)
        lp.y = clampOrbY(y, area, lp.width)
        relayout()
    }

    /** At the end of a gesture: glide to the nearer edge and save the position if it changed. */
    private fun settle() {
        val lp = params ?: return
        val area = area()
        val size = lp.width
        val right = nearerEdgeIsRight(lp.x, area, size)
        val y = clampOrbY(lp.y, area, size)
        val saved = position
        if (saved == null || saved.onRight != right || orbY(saved.yFraction, area, size) != y) {
            val p = OrbPosition(right, orbYFraction(y, area, size))
            position = p
            scope.launch { prefs.setOrbPosition(p) }
        }
        placedFor = area to size
        cancelSnap()
        val toX = orbX(right, area, size)
        if (lp.x == toX) { // a tap on the resting orb: nothing to move
            if (lp.y != y) {
                lp.y = y
                relayout()
            }
            return
        }
        lp.y = y
        snap = ValueAnimator.ofInt(lp.x, toX).apply {
            duration = SNAP_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                params?.let { it.x = a.animatedValue as Int }
                relayout()
            }
            start()
        }
    }

    private fun cancelSnap() {
        snap?.cancel()
        snap = null
    }

    private fun relayout() {
        val v = view ?: return
        val lp = params ?: return
        try {
            wm.updateViewLayout(v, lp)
        } catch (e: RuntimeException) { // the window went away under us
            Log.w(TAG, "cannot move the orb", e)
        }
    }

    private fun windowSize(): Int =
        ((ORB_DP + 2 * GLOW_DP) * windowContext.resources.displayMetrics.density).roundToInt()

    /** The screen in pixels with the system bars' and cutout's insets, whether shown or hidden. */
    private fun area(): OrbArea {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return legacyArea()
        val metrics = wm.currentWindowMetrics
        val i = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        return OrbArea(metrics.bounds.width(), metrics.bounds.height(), i.left, i.top, i.right, i.bottom)
    }

    /**
     * Android 10: the real screen size, the cutout, and the system's bar sizes. The navigation bar's
     * side is not known in landscape, so both sides keep clear of it there.
     */
    @Suppress("DEPRECATION") // getRealSize is the way on API 29
    private fun legacyArea(): OrbArea {
        val display = defaultDisplay()
        val size = Point().also { display.getRealSize(it) }
        val cutout = display.cutout
        val status = systemDimen("status_bar_height")
        return if (size.x > size.y) {
            val side = systemDimen("navigation_bar_width")
            OrbArea(
                size.x, size.y,
                left = max(side, cutout?.safeInsetLeft ?: 0),
                top = max(status, cutout?.safeInsetTop ?: 0),
                right = max(side, cutout?.safeInsetRight ?: 0),
                bottom = max(systemDimen("navigation_bar_height_landscape"), cutout?.safeInsetBottom ?: 0),
            )
        } else {
            OrbArea(
                size.x, size.y,
                left = cutout?.safeInsetLeft ?: 0,
                top = max(status, cutout?.safeInsetTop ?: 0),
                right = cutout?.safeInsetRight ?: 0,
                bottom = max(systemDimen("navigation_bar_height"), cutout?.safeInsetBottom ?: 0),
            )
        }
    }

    private fun systemDimen(name: String): Int {
        val res = app.resources
        @Suppress("DiscouragedApi") // the system bar sizes have no public API on API 29
        val id = res.getIdentifier(name, "dimen", "android")
        return if (id != 0) res.getDimensionPixelSize(id) else 0
    }

    private fun defaultDisplay(): Display =
        app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)

    /** Draws the orb, tells taps from drags, and pulses a few times each time it lights up (see [orbPulses]). */
    private inner class OrbView(context: Context) : View(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private val glass = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Holo.Glass.toArgb() }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Holo.Cyan.toArgb()
        }
        private val core = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Holo.Cyan.toArgb() }
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG)

        private var tracking = false
        private var dragging = false

        /** The pointer that started the gesture; only it moves the orb. */
        private var pointerId = MotionEvent.INVALID_POINTER_ID
        private var downRawX = 0f
        private var downRawY = 0f
        private var downX = 0
        private var downY = 0

        private var pulse: ValueAnimator? = null
        private var windowShown = false

        /** This lit spell's pulses are done: none until the orb is dimmed and lit again. */
        private var pulseSpent = false

        var dimmed = true
            set(value) {
                if (field && !value) pulseSpent = false // lit again: it may pulse again
                field = value
                refresh()
            }

        var screenOn = true
            set(value) {
                field = value
                refresh()
            }

        init {
            contentDescription = "SeamShare"
            isClickable = true
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            // Drawn once into a layer: the pulse only changes alpha and scale, which the compositor applies.
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            val outer = w / 2f
            val radius = outer * ORB_DP / (ORB_DP + 2 * GLOW_DP)
            ring.strokeWidth = radius / 12f
            val cyan = Holo.Cyan.toArgb()
            val halo = Color.argb(0x66, Color.red(cyan), Color.green(cyan), Color.blue(cyan))
            glow.shader = RadialGradient(
                outer, outer, outer,
                intArrayOf(halo, halo, Color.TRANSPARENT),
                floatArrayOf(0f, radius / outer, 1f),
                Shader.TileMode.CLAMP,
            )
        }

        override fun onDraw(canvas: Canvas) {
            val outer = width / 2f
            val radius = outer * ORB_DP / (ORB_DP + 2 * GLOW_DP)
            canvas.drawCircle(outer, outer, outer, glow)
            canvas.drawCircle(outer, outer, radius, glass)
            canvas.drawCircle(outer, outer, radius - ring.strokeWidth / 2, ring)
            canvas.drawCircle(outer, outer, radius * 0.22f, core)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelSnap()
                    val lp = params ?: return false
                    tracking = true
                    dragging = false
                    pointerId = event.getPointerId(0)
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downX = lp.x
                    downY = lp.y
                }
                MotionEvent.ACTION_MOVE -> if (tracking) {
                    val i = event.findPointerIndex(pointerId)
                    if (i < 0) return true
                    val dx = event.getRawX(i) - downRawX
                    val dy = event.getRawY(i) - downRawY
                    if (!dragging && dx * dx + dy * dy > slop.toFloat() * slop) dragging = true
                    if (dragging) dragTo(downX + dx.roundToInt(), downY + dy.roundToInt())
                }
                // The finger that started the gesture lifted while another stays down: that ends
                // the gesture (no tap), so the orb never jumps to the other finger.
                MotionEvent.ACTION_POINTER_UP -> if (tracking && event.getPointerId(event.actionIndex) == pointerId) {
                    tracking = false
                    settle()
                }
                MotionEvent.ACTION_UP -> if (tracking) {
                    tracking = false
                    settle()
                    if (!dragging) performClick()
                }
                MotionEvent.ACTION_CANCEL -> if (tracking) {
                    tracking = false
                    settle()
                }
            }
            return true
        }

        override fun performClick(): Boolean {
            super.performClick()
            Log.d(TAG, "orb tap") // nothing more: no content is ever logged
            onTap()
            return true
        }

        /** The screen changed under a gesture: ignore the rest of it. */
        fun abandonGesture() {
            tracking = false
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            windowShown = visibility == VISIBLE
            refresh()
        }

        /** The insets at the last re-placing; unchanged insets skip the query for the screen area. */
        private var lastInsets: WindowInsets? = null

        override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
            if (insets != lastInsets) {
                lastInsets = insets
                place() // an inset-only change re-clamps the orb without waiting for a gesture
            }
            return super.onApplyWindowInsets(insets)
        }

        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            place()
        }

        fun stop() {
            windowShown = false
            refresh()
        }

        /** Pulses (see [orbPulses]) only when lit, on screen, the screen is on and animations are on; otherwise sits still. */
        private fun refresh() {
            val run = orbPulses(lit = !dimmed, onScreen = screenOn && windowShown, ValueAnimator.areAnimatorsEnabled(), pulseSpent)
            if (run && pulse == null) {
                pulse = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = PULSE_HALF_MS
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = pulseRepeatCount(ORB_PULSE_CYCLES) // ends where it started: bright
                    interpolator = AccelerateDecelerateInterpolator()
                    addUpdateListener { a ->
                        val t = a.animatedValue as Float
                        alpha = 1f - 0.3f * t
                        scaleX = 1f - 0.06f * t
                        scaleY = scaleX
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            if (pulse !== animation) return // cancelled below, not done
                            pulse = null
                            pulseSpent = true
                            refresh()
                        }
                    })
                    start()
                }
            } else if (!run && pulse != null) {
                val stopped = pulse
                pulse = null // first: its end callback must not count as having pulsed
                stopped?.cancel()
            }
            if (pulse == null) {
                alpha = if (dimmed) DIMMED_ALPHA else 1f
                scaleX = 1f
                scaleY = 1f
            }
        }
    }

    private companion object {
        const val TAG = "SeamShare" // so `adb logcat -s SeamShare` shows why the orb is missing
        const val ORB_DP = 48f
        /** Glow margin on each side: the window, all of it the touch target, is 56 dp square. */
        const val GLOW_DP = 4f
        const val DIMMED_ALPHA = 0.4f
        const val SNAP_MS = 220L

        /** Half a pulse: bright to faint, then back, about every 2 s. */
        const val PULSE_HALF_MS = 1_000L
    }
}

/** Pulses each time the orb lights up: then it stays still and bright. */
internal const val ORB_PULSE_CYCLES = 3

/** The `repeatCount` of a REVERSE animator that runs [cycles] whole pulses (each two halves). */
internal fun pulseRepeatCount(cycles: Int): Int = 2 * cycles - 1

/**
 * Whether the orb pulses now: [lit], [onScreen] (its window shown and the screen on), with
 * animations on, and not [spent] (it already pulsed [ORB_PULSE_CYCLES] times since it lit up).
 */
internal fun orbPulses(lit: Boolean, onScreen: Boolean, animationsOn: Boolean, spent: Boolean): Boolean =
    lit && onScreen && animationsOn && !spent
