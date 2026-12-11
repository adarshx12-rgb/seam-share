package dev.seamshare.overlay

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
import dev.seamshare.core.Peer
import dev.seamshare.core.PeerStatus
import dev.seamshare.data.OrbPosition
import dev.seamshare.data.Prefs
import dev.seamshare.net.NearbyDevice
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
 * The floating orb: a 48 dp circle in its own small overlay window, above every app. A drag past
 * touch slop moves it; on release it glides to the nearer side edge and its [OrbPosition] is saved.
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

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) place()
        }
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

    /** After a rotation or a display or inset change: re-places the orb from its saved fraction. */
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

    /** Draws the orb, tells taps from drags, and pulses while lit and on screen. */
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
        private var downRawX = 0f
        private var downRawY = 0f
        private var downX = 0
        private var downY = 0

        private var pulse: ValueAnimator? = null
        private var windowShown = false

        var dimmed = true
            set(value) {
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
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downX = lp.x
                    downY = lp.y
                }
                MotionEvent.ACTION_MOVE -> if (tracking) {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && dx * dx + dy * dy > slop.toFloat() * slop) dragging = true
                    if (dragging) dragTo(downX + dx.roundToInt(), downY + dy.roundToInt())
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

        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            place()
        }

        fun stop() {
            windowShown = false
            refresh()
        }

        /** Pulses only when lit, on screen and the screen is on; otherwise sits still. */
        private fun refresh() {
            val run = !dimmed && screenOn && windowShown
            if (run && pulse == null) {
                pulse = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = PULSE_HALF_MS
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = AccelerateDecelerateInterpolator()
                    addUpdateListener { a ->
                        val t = a.animatedValue as Float
                        alpha = 1f - 0.3f * t
                        scaleX = 1f - 0.06f * t
                        scaleY = scaleX
                    }
                    start()
                }
            } else if (!run && pulse != null) {
                pulse?.cancel()
                pulse = null
            }
            if (pulse == null) {
                alpha = if (dimmed) DIMMED_ALPHA else 1f
                scaleX = 1f
                scaleY = 1f
            }
        }
    }

    private companion object {
        const val TAG = "SeamOrb"
        const val ORB_DP = 48f
        const val GLOW_DP = 10f
        const val DIMMED_ALPHA = 0.4f
        const val SNAP_MS = 220L

        /** Half a pulse: bright to faint, then back, about every 2 s. */
        const val PULSE_HALF_MS = 1_000L
    }
}

/** The screen in pixels and the insets kept clear on each side (system bars and cutout). */
internal data class OrbArea(val width: Int, val height: Int, val left: Int, val top: Int, val right: Int, val bottom: Int)

/** The window's x resting on the left or right edge, inside the side insets. */
internal fun orbX(onRight: Boolean, area: OrbArea, size: Int): Int =
    if (onRight) max(area.left, area.width - area.right - size) else area.left

/** The window's x kept on screen and inside the side insets. */
internal fun clampOrbX(x: Int, area: OrbArea, size: Int): Int =
    x.coerceIn(area.left, max(area.left, area.width - area.right - size))

/** The window's y kept on screen and clear of the status and navigation bars; just below the status bar if it cannot fit. */
internal fun clampOrbY(y: Int, area: OrbArea, size: Int): Int =
    y.coerceIn(area.top, max(area.top, area.height - area.bottom - size))

/**
 * The window's y for [yFraction]: 0 just below the status bar, 1 just above the navigation bar,
 * in between proportionally. The same fraction gives the same relative place after a rotation.
 */
internal fun orbY(yFraction: Float, area: OrbArea, size: Int): Int {
    val lo = area.top
    val hi = area.height - area.bottom - size
    if (hi <= lo) return lo
    return lo + (yFraction.coerceIn(0f, 1f) * (hi - lo)).roundToInt()
}

/** The inverse of [orbY]; 0.5 when the orb cannot move vertically at all. */
internal fun orbYFraction(y: Int, area: OrbArea, size: Int): Float {
    val lo = area.top
    val hi = area.height - area.bottom - size
    if (hi <= lo) return 0.5f
    return ((y - lo).toFloat() / (hi - lo)).coerceIn(0f, 1f)
}

/** True if the window at [x] is nearer the right edge than the left (the middle counts as right). */
internal fun nearerEdgeIsRight(x: Int, area: OrbArea, size: Int): Boolean {
    val centre = x + size / 2
    return 2 * centre >= area.left + (area.width - area.right)
}

/**
 * Dimmed when no trusted device is nearby and no visible device that is neither trusted nor
 * blocked is nearby. A blocked device never lights the orb; a trusted one does even when hidden.
 */
internal fun orbDimmed(nearby: List<NearbyDevice>, known: List<Peer>): Boolean {
    val status = known.associate { it.id to it.status }
    return nearby.none { d ->
        when (status[d.id]) {
            PeerStatus.TRUSTED -> true
            PeerStatus.BLOCKED -> false
            null -> d.visible
        }
    }
}
