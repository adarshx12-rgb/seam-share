package dev.seamshare.overlay

import android.animation.ValueAnimator
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import dev.seamshare.core.Kind
import dev.seamshare.data.ShelfItem
import dev.seamshare.inbox.openIntentFor
import dev.seamshare.stage.StageActivity
import dev.seamshare.ui.Holo
import dev.seamshare.ui.holoCardBackground
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.math.min

/**
 * Shows what just arrived, while someone is using the phone: at the top of the screen a portal
 * ring opens (about 300 ms) and a card drops out below it (see [arrivalCard] for its content). The
 * window is as tall as its content, never takes focus and passes touches outside it to the app
 * underneath. The card leaves [ARRIVAL_LINGER_MS] after the most recent arrival, at once on a
 * sideways swipe, and when the screen turns off. A new arrival while it shows makes it a stack:
 * the newest item's card with `N items`; a tap on a stack opens the Shelf.
 *
 * Call [show] and [dismiss] on the main thread. Received content is never logged.
 */
class ArrivalOverlay(
    context: Context,
    /** Where a loaded thumbnail is put on screen: the main thread. */
    private val ui: CoroutineContext = Dispatchers.Main.immediate,
) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    /** Android 11+: a window context for overlay windows, as the orb and the pair prompt use. */
    private val windowContext: Context by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            app.createDisplayContext(app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY))
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else {
            app
        }
    }
    private val wm: WindowManager by lazy { windowContext.getSystemService(WindowManager::class.java) }

    /** Thumbnail loads; their jobs are cancelled when the card changes or leaves. */
    private val scope = CoroutineScope(SupervisorJob() + ui)

    private val stack = ArrivalStack()
    private val linger = RestartingTimer(main, ARRIVAL_LINGER_MS, ::dismiss)

    // Non-null while the window is added.
    private var root: View? = null
    private var portal: PortalView? = null
    private var card: SwipeCard? = null
    private var caption: TextView? = null
    private var opening: ValueAnimator? = null
    private var screenOff: BroadcastReceiver? = null

    /** The thumbnail load under way, and the signal that stops the provider's work. */
    private var thumbnail: Job? = null
    private var thumbnailSignal: CancellationSignal? = null

    /**
     * Shows [item], stacking it on a card already shown. False if it cannot be shown (no overlay
     * permission, the window was refused): the caller notifies instead.
     */
    fun show(item: ShelfItem): Boolean {
        if (root == null && !attach()) return false
        val count = stack.push()
        bind(item, count)
        linger.restart()
        return true
    }

    /** Removes the card and stops its timer, animations and thumbnail load. Idempotent. */
    fun dismiss() {
        linger.cancel()
        stopThumbnail()
        opening?.cancel()
        opening = null
        stack.clear()
        screenOff?.let { app.unregisterReceiver(it) }
        screenOff = null
        card?.animate()?.cancel()
        val r = root ?: return
        root = null
        portal = null
        card = null
        caption = null
        try {
            wm.removeViewImmediate(r)
        } catch (e: RuntimeException) { // already gone (the permission was revoked)
            Log.w(TAG, "cannot remove the arrival card: ${e.javaClass.simpleName}")
        }
    }

    // --- the window ---

    private fun attach(): Boolean {
        if (!Settings.canDrawOverlays(app)) return false
        val ctx = windowContext
        val portalView = PortalView(ctx)
        val cardView = SwipeCard(ctx, ::dismiss).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            background = holoCardBackground(ctx.resources.displayMetrics.density)
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8f), dp(4f), dp(8f), dp(8f))
            clipChildren = false
            addView(portalView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(PORTAL_DP)))
            addView(cardView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Touches on the card only; never focus, so the app underneath keeps the keyboard.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP
            title = "SeamShare arrival"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() // below the status bar and cutout
            }
            // A pairing question on screen stays visible: the card goes below it.
            y = PairPromptOverlay.cardHeightOnScreen()
        }
        try {
            wm.addView(content, lp)
        } catch (e: RuntimeException) { // BadTokenException, SecurityException: the permission is gone
            Log.w(TAG, "cannot show the arrival card; using a notification: ${e.javaClass.simpleName}")
            return false
        }
        root = content
        portal = portalView
        card = cardView
        content.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                if (root === v) dismiss() // removed by the system: clean up; no notification afterwards
            }
        })
        watchScreen()
        open(portalView, cardView)
        return true
    }

    /** The screen went off: the card would wait behind the lock screen, so it leaves. */
    private fun watchScreen() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = dismiss()
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(receiver, filter)
        }
        screenOff = receiver
    }

    /** The ring opens, then the card drops out below it. */
    private fun open(portalView: PortalView, cardView: View) {
        cardView.alpha = 0f
        cardView.translationY = -dp(CARD_DROP_DP).toFloat()
        opening = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = Holo.PORTAL_OPEN_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { portalView.openness = it.animatedValue as Float }
            start()
        }
        cardView.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(Holo.PORTAL_OPEN_MS * 2 / 3)
            .setDuration(CARD_DROP_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    // --- the card's content ---

    private fun bind(item: ShelfItem, count: Int) {
        val cardView = card ?: return
        stopThumbnail()
        val model = arrivalCard(item)
        val ctx = cardView.context
        cardView.removeAllViews()

        val headerRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        headerRow.addView(text(model.header, 13f).apply { alpha = 0.8f }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        stackBadge(count)?.let { badge ->
            headerRow.addView(text(badge, 12f).apply {
                setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
                background = GradientDrawable().apply {
                    setStroke(dp(1f), Holo.Cyan.toArgb())
                    cornerRadius = dp(10f).toFloat()
                }
            })
        }
        cardView.addView(headerRow)

        when (item.kind) {
            Kind.TEXT -> cardView.addView(body(model.body, maxLines = MAX_PREVIEW_LINES))
            Kind.LINK -> {
                cardView.addView(body(model.body, maxLines = 1).apply { setTypeface(typeface, Typeface.BOLD) })
                model.detail?.let { cardView.addView(text(it, 13f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }) }
            }
            Kind.IMAGE, Kind.VIDEO -> {
                val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8f), 0, 0) }
                val thumb = ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = GradientDrawable().apply { setColor(Holo.Dim.toArgb()); cornerRadius = dp(8f).toFloat() }
                    clipToOutline = true
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                row.addView(thumb, LinearLayout.LayoutParams(dp(THUMB_DP), dp(THUMB_DP)))
                row.addView(text(model.body, 15f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.MIDDLE; setPadding(dp(12f), 0, 0, 0) })
                cardView.addView(row)
                loadThumbnail(item, thumb)
            }
            Kind.FILE -> {
                cardView.addView(body(model.body, maxLines = 2).apply { ellipsize = TextUtils.TruncateAt.MIDDLE })
                model.detail?.let { cardView.addView(text(it, 13f).apply { alpha = 0.8f }) }
            }
        }

        if (model.linkButtons) {
            val buttons = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            openIntentFor(item)?.let { intent ->
                buttons.addView(button("Open", "Open link") { open(intent) })
            }
            buttons.addView(button("Copy", "Copy link") { copy(item.text.orEmpty()) })
            cardView.addView(buttons)
        }

        val captionView = text(model.caption.orEmpty(), 12f).apply {
            alpha = 0.8f
            visibility = if (model.caption != null) View.VISIBLE else View.GONE
            setPadding(0, dp(4f), 0, 0)
        }
        cardView.addView(captionView)
        caption = captionView

        // A stack opens the Shelf; a single image, video or file opens in a viewer.
        val tap: (() -> Unit)? = when {
            count >= 2 -> { -> openShelf() }
            model.opensOnTap -> openIntentFor(item)?.let { intent -> { open(intent) } }
            else -> null
        }
        cardView.setOnClickListener(tap?.let { action -> View.OnClickListener { action() } })
        cardView.isClickable = tap != null // after the listener, which would make it clickable
        // Said once by accessibility services when the card (or its newest item) appears.
        cardView.accessibilityPaneTitle = model.announcement
    }

    private fun text(s: String, sp: Float) = TextView(windowContext).apply {
        text = s
        setTextColor(Holo.Cyan.toArgb())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    }

    private fun body(s: String, maxLines: Int) = text(s, 15f).apply {
        this.maxLines = maxLines
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, dp(6f), 0, 0)
    }

    private fun button(label: String, description: String, onClick: () -> Unit) =
        Button(windowContext, null, android.R.attr.borderlessButtonStyle).apply {
            text = label
            contentDescription = description
            isAllCaps = false
            setTextColor(Holo.Cyan.toArgb())
            minHeight = dp(48f)
            setOnClickListener { onClick() }
        }

    // --- actions ---

    private fun open(intent: Intent) {
        try {
            app.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            dismiss()
        } catch (_: ActivityNotFoundException) {
            say(NO_APP)
        } catch (e: RuntimeException) { // SecurityException: the grant could not be given
            Log.w(TAG, "cannot open a received item: ${e.javaClass.simpleName}")
            say(NO_APP)
        }
    }

    private fun openShelf() {
        try {
            app.startActivity(StageActivity.intent(app, openShelf = true))
        } catch (e: RuntimeException) {
            Log.w(TAG, "cannot open the Shelf: ${e.javaClass.simpleName}")
        }
        dismiss()
    }

    /** Puts the link on the clipboard again (something else may have replaced it). */
    private fun copy(text: String) {
        try {
            app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
            say(COPIED)
        } catch (e: RuntimeException) {
            Log.w(TAG, "the clipboard refused the link: ${e.javaClass.simpleName}")
        }
    }

    private fun say(message: String) {
        caption?.apply {
            text = message
            visibility = View.VISIBLE
        }
    }

    // --- thumbnails ---

    /** Loads [item]'s thumbnail off the main thread into [into]; a failure leaves the placeholder. */
    private fun loadThumbnail(item: ShelfItem, into: ImageView) {
        val uri = item.uri?.let(Uri::parse) ?: return
        val px = dp(THUMB_DP)
        val signal = CancellationSignal()
        thumbnailSignal = signal
        thumbnail = scope.launch {
            val bitmap: Bitmap? = withContext(Dispatchers.IO) {
                try {
                    app.contentResolver.loadThumbnail(uri, Size(px, px), signal)
                } catch (e: Exception) { // IOException, OperationCanceledException, SecurityException
                    Log.w(TAG, "no thumbnail: ${e.javaClass.simpleName}")
                    null
                }
            }
            if (bitmap != null && into.isAttachedToWindow) into.setImageBitmap(bitmap)
        }
    }

    private fun stopThumbnail() {
        thumbnail?.cancel()
        thumbnail = null
        thumbnailSignal?.cancel()
        thumbnailSignal = null
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, windowContext.resources.displayMetrics).toInt()

    /** The portal: a flat ring that opens from the middle. */
    private class PortalView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Holo.Cyan.toArgb()
            strokeWidth = 2 * context.resources.displayMetrics.density
        }
        private val oval = RectF()

        var openness = 0f
            set(value) {
                field = value
                invalidate()
            }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onDraw(canvas: Canvas) {
            if (openness <= 0f) return
            val inset = paint.strokeWidth
            val halfW = (width / 2f - inset) * openness
            val halfH = (height / 2f - inset) * openness
            oval.set(width / 2f - halfW, height / 2f - halfH, width / 2f + halfW, height / 2f + halfH)
            paint.alpha = (255 * openness).toInt()
            canvas.drawOval(oval, paint)
        }
    }

    /** A card that can be swiped sideways off the screen ([onSwiped]); its buttons still take taps. */
    private class SwipeCard(context: Context, private val onSwiped: () -> Unit) : LinearLayout(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var dragging = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> if (abs(ev.rawX - downX) > slop) dragging = true
            }
            return dragging
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    if (abs(dx) > slop) dragging = true
                    if (dragging) {
                        translationX = dx
                        alpha = 1f - min(1f, abs(dx) / width.coerceAtLeast(1))
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        if (abs(translationX) > width / SWIPE_FRACTION) onSwiped() else springBack()
                    } else if (isClickable) {
                        performClick()
                    }
                    dragging = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    springBack()
                    dragging = false
                }
            }
            return true
        }

        private fun springBack() {
            animate().translationX(0f).alpha(1f).setStartDelay(0).setDuration(150).start()
        }
    }

    private companion object {
        const val TAG = "SeamArrival"
        const val CLIP_LABEL = "SeamShare"
        const val PORTAL_DP = 16f
        const val CARD_DROP_DP = 24f
        const val CARD_DROP_MS = 250L
        const val THUMB_DP = 56f

        /** A swipe past a third of the card's width removes it. */
        const val SWIPE_FRACTION = 3f
    }
}
