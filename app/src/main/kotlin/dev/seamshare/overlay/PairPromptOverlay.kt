package dev.seamshare.overlay

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import dev.seamshare.R
import dev.seamshare.core.PairDecision
import dev.seamshare.core.PairPrompter
import dev.seamshare.core.PeerInfo
import dev.seamshare.core.TrustStore
import dev.seamshare.inbox.phoneIsAway
import dev.seamshare.service.graph
import dev.seamshare.ui.Holo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.math.min

/**
 * Asks this phone's user whether another phone may share with it: `Allow <name> to share with
 * this phone?` with `Just this once`, `Always trust` and `Block`.
 *
 * Unlocked with the screen on, it is a card at the top of the screen in an overlay window that
 * takes touches but never focus (the keyboard stays with the app); its answers stay disabled for
 * [ANSWER_ARM_MS] after it appears and ignore touches through other windows. Locked, with the
 * screen off, or without the overlay permission, it is a high-importance notification whose
 * actions reach [PairPromptReceiver] with a random per-request token; see [promptForm] (on a
 * locked Android 10–11 phone it offers only `Block`, and unlocking brings up the card). A swipe,
 * 60 s without an answer, cancellation or [close] count as no answer. One prompt at a time per
 * process: a second [ask] while one is open gets null at once, as does one refused by the
 * [PromptThrottle] or made after [close]; those show nothing.
 *
 * [ask] may be called from any thread; window and notification work runs on the main thread.
 */
class PairPromptOverlay(
    context: Context,
    private val trust: TrustStore = context.graph.trust,
    private val timeoutMs: Long = TIMEOUT_MS,
    /** Where window and notification work runs: the main thread. */
    private val ui: CoroutineContext = Dispatchers.Main.immediate,
    /** Process-wide by default, so a restarted service does not reset it. */
    private val throttle: PromptThrottle = sharedThrottle,
) : PairPrompter {
    private val app = context.applicationContext
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    /** Set by [close]: the service is stopping, and no prompt opens any more. */
    @Volatile private var closed = false

    /** Android 11+: a window context for overlay windows, as the orb uses. */
    private val windowContext: Context by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            app.createDisplayContext(app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY))
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else {
            app
        }
    }
    private val wm: WindowManager by lazy { windowContext.getSystemService(WindowManager::class.java) }

    /** One open request; its UI fields are touched only on the main thread. */
    private class Request(val owner: PairPromptOverlay, val from: PeerInfo, val token: String) {
        val answer = CompletableDeferred<PairDecision?>()
        var hints: List<String> = emptyList()
        var card: View? = null
        var buttons: List<Button> = emptyList()
        var arm: Runnable? = null
        var screenOff: BroadcastReceiver? = null
        var userPresent: BroadcastReceiver? = null
        var intents: List<PendingIntent> = emptyList()
    }

    override suspend fun ask(from: PeerInfo): PairDecision? {
        if (closed) return null
        val request = Request(this, from, newPromptToken())
        if (!open.compareAndSet(null, request)) return null
        // After the claim, so a close() racing with this ask either sees the request or is seen here.
        if (closed || !throttle.mayStart()) {
            open.compareAndSet(request, null)
            return null
        }
        var answered = false
        try {
            request.hints = hintsFor(from)
            withContext(ui) { show(request) }
            return withTimeoutOrNull(timeoutMs) { request.answer.await() }.also { answered = it != null }
        } finally {
            try {
                withContext(NonCancellable + ui) { remove(request) }
            } finally {
                // Reached even when the return from withContext throws (the caller was cancelled):
                // otherwise every later request would get no answer.
                throttle.ended(answered)
                open.compareAndSet(request, null)
            }
        }
    }

    /**
     * The service is stopping: later requests get no answer without a prompt, and an open prompt is
     * answered with nothing (and removed). Any thread.
     */
    fun close() {
        closed = true
        val request = open.get()?.takeIf { it.owner === this } ?: return
        request.answer.complete(null)
        if (Looper.myLooper() == Looper.getMainLooper()) remove(request) else main.post { remove(request) }
    }

    private suspend fun hintsFor(from: PeerInfo): List<String> =
        try {
            withContext(Dispatchers.IO) { promptHints(from, trust.all()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { // the database failed: ask without the hints
            Log.w(TAG, "cannot check known phones for the prompt", e)
            emptyList()
        }

    /** Main thread. */
    private fun show(request: Request) {
        if (request.answer.isCompleted) return
        val form = promptForm(phoneIsAway(app), Settings.canDrawOverlays(app), Build.VERSION.SDK_INT)
        if (form == PromptForm.CARD && showCard(request)) return
        notify(request)
    }

    /** Main thread. Idempotent. */
    private fun remove(request: Request) {
        removeCard(request)
        stopWatchingUnlock(request)
        cancelNotification(request)
    }

    private fun cancelNotification(request: Request) {
        if (request.intents.isNotEmpty()) {
            notifications.cancel(NOTIFICATION_ID)
            request.intents.forEach { it.cancel() } // a late tap on a stale action does nothing
            request.intents = emptyList()
        }
    }

    /**
     * A `Block`-only notification is up (a locked Android 10–11 phone): when the phone is unlocked
     * while the request is still open, the question moves to the card, with all three answers.
     */
    private fun watchUnlock(request: Request) {
        if (request.userPresent != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (request.answer.isCompleted || request.card != null) return
                if (!showCard(request)) return // no overlay: the notification stays
                stopWatchingUnlock(request)
                cancelNotification(request)
            }
        }
        val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(receiver, filter)
        }
        request.userPresent = receiver
    }

    private fun stopWatchingUnlock(request: Request) {
        request.userPresent?.let { app.unregisterReceiver(it) }
        request.userPresent = null
    }

    // --- the card (unlocked, screen on) ---

    private fun showCard(request: Request): Boolean {
        if (!Settings.canDrawOverlays(app)) return false
        val card = cardView(request)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Touches on the card only; never focus, so the keyboard stays with the app underneath.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP
            title = "SeamShare request"
        }
        try {
            wm.addView(card, lp)
        } catch (e: RuntimeException) { // BadTokenException, SecurityException: the permission is gone
            Log.w(TAG, "cannot show the request card; using a notification", e)
            return false
        }
        request.card = card
        // The answers wake up a moment after the card appears: a tap meant for the app below is not an answer.
        val arm = Runnable {
            request.arm = null
            request.buttons.forEach { it.isEnabled = true; it.alpha = 1f }
        }
        request.arm = arm
        main.postDelayed(arm, ANSWER_ARM_MS)
        card.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                if (request.card !== v) return // removed by us
                request.card = null // removed by the system (the permission went away): no answer
                request.arm?.let(main::removeCallbacks)
                request.arm = null
                stopWatchingScreen(request)
                request.answer.complete(null)
            }
        })
        // The screen went off with the card up: the card would sit behind the lock screen, so
        // the question moves to a notification for the time that is left.
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (request.card == null || request.answer.isCompleted) return
                removeCard(request)
                notify(request)
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(receiver, filter)
        }
        request.screenOff = receiver
        return true
    }

    private fun stopWatchingScreen(request: Request) {
        request.screenOff?.let { app.unregisterReceiver(it) }
        request.screenOff = null
    }

    private fun removeCard(request: Request) {
        stopWatchingScreen(request)
        request.arm?.let(main::removeCallbacks)
        request.arm = null
        val card = request.card ?: return
        request.card = null
        request.buttons = emptyList()
        try {
            wm.removeViewImmediate(card)
        } catch (e: RuntimeException) { // already gone
            Log.w(TAG, "cannot remove the request card", e)
        }
    }

    private fun cardView(request: Request): View {
        val ctx = windowContext
        fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).toInt()
        fun answer(decision: PairDecision?) {
            // A swipe (null) counts at once; a button only once the card is armed.
            if (request.card != null && (decision == null || request.arm == null)) request.answer.complete(decision)
        }
        val cyan = Holo.Cyan.toArgb()
        val card = SwipeCard(ctx) { answer(null) }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(16f), dp(16f), dp(8f))
            background = GradientDrawable().apply {
                setColor(Holo.Glass.toArgb())
                setStroke(dp(1f), cyan)
                cornerRadius = dp(16f).toFloat()
            }
        }
        fun text(s: String, sp: Float) = TextView(ctx).apply {
            text = s
            setTextColor(cyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        }
        card.addView(text(promptQuestion(request.from), 17f))
        request.hints.forEach { hint ->
            card.addView(text(hint, 13f).apply { setTextColor(Holo.Alert.toArgb()); setPadding(0, dp(6f), 0, 0) })
        }
        val buttons = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8f), 0, 0) }
        val answers = listOf("Just this once" to PairDecision.ONCE, "Always trust" to PairDecision.ALWAYS, "Block" to PairDecision.BLOCK)
        request.buttons = answers.map { (label, decision) ->
            Button(ctx, null, android.R.attr.borderlessButtonStyle).apply {
                text = label
                isAllCaps = false
                setTextColor(cyan)
                minHeight = dp(48f)
                // Disabled until armed; and a tap through another window (fully or partly over this
                // one) is not the user's answer.
                isEnabled = false
                alpha = DISARMED_ALPHA
                filterTouchesWhenObscured = true
                setOnTouchListener { _, ev -> ev.flags and OBSCURED_FLAGS != 0 }
                setOnClickListener { answer(decision) }
            }.also { buttons.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
        }
        card.addView(buttons)
        // The card floats a little below the top edge and in from the sides.
        return LinearLayout(ctx).apply {
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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
                MotionEvent.ACTION_DOWN -> downX = ev.rawX
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    if (abs(dx) > slop) dragging = true
                    if (dragging) {
                        translationX = dx
                        alpha = 1f - min(1f, abs(dx) / width.coerceAtLeast(1))
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging && abs(translationX) > width / 3f) onSwiped() else springBack()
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
            animate().translationX(0f).alpha(1f).setDuration(150).start()
        }
    }

    // --- the notification (locked, screen off, or no overlay permission) ---

    private fun notify(request: Request) {
        val blockOnly = promptForm(phoneIsAway(app), canOverlay = false, Build.VERSION.SDK_INT) == PromptForm.NOTIFICATION_BLOCK_ONLY
        if (blockOnly) watchUnlock(request) // even without notifications, unlocking brings the card
        if (!canNotify()) {
            Log.i(TAG, "notifications are off: the request goes unanswered")
            return
        }
        try {
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Sharing requests", NotificationManager.IMPORTANCE_HIGH),
            )
            val icon = Icon.createWithResource(app, R.drawable.ic_stat_seam)
            val dismiss = pendingAnswer(request.token, DISMISS)
            val actions = listOf(
                Triple("Just this once", PairDecision.ONCE, true),
                Triple("Always trust", PairDecision.ALWAYS, true),
                Triple("Block", PairDecision.BLOCK, false),
            ).filter { (_, decision, _) -> !blockOnly || decision == PairDecision.BLOCK }.map { (title, decision, needsUnlock) ->
                val intent = pendingAnswer(request.token, decision.name)
                intent to Notification.Action.Builder(icon, title, intent).apply {
                    // Allowing from a locked phone needs it unlocked first; blocking does not.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setAuthenticationRequired(needsUnlock)
                }.build()
            }
            request.intents = actions.map { it.first } + dismiss
            val notice = promptNotice(request.from, request.hints, blockOnly)
            val notification = Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(icon)
                .setContentTitle(notice.title)
                .apply {
                    notice.text?.let(::setContentText)
                    notice.bigText?.let { setStyle(Notification.BigTextStyle().bigText(it)) }
                    actions.forEach { addAction(it.second) }
                }
                .setDeleteIntent(dismiss) // swiped away: no answer
                .setVisibility(Notification.VISIBILITY_PUBLIC) // the question is answerable from the lock screen
                .setTimeoutAfter(timeoutMs) // also gone if this process dies meanwhile
                .build()
            notifications.notify(NOTIFICATION_ID, notification)
        } catch (e: RuntimeException) { // SecurityException: the permission was revoked a moment ago
            Log.w(TAG, "cannot post the request", e)
        }
    }

    /** An immutable broadcast to [PairPromptReceiver] only; one PendingIntent per token and answer. */
    private fun pendingAnswer(token: String, answer: String): PendingIntent {
        val intent = Intent(app, PairPromptReceiver::class.java)
            .setAction(PairPromptReceiver.ACTION_ANSWER)
            .setIdentifier("$token/$answer")
            .putExtra(PairPromptReceiver.EXTRA_TOKEN, token)
            .putExtra(PairPromptReceiver.EXTRA_DECISION, answer)
        return PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun canNotify(): Boolean =
        notifications.areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    companion object {
        /** How long a request waits for an answer. */
        const val TIMEOUT_MS = 60_000L

        const val CHANNEL_ID = "seamshare_requests"
        private const val NOTIFICATION_ID = 2
        private const val DISMISS = "DISMISS"
        private const val TAG = "SeamPrompt"
        private const val DISARMED_ALPHA = 0.4f

        /** A touch that went through another window lying over the card, fully or in part. */
        private const val OBSCURED_FLAGS = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED

        /** Prompts are throttled per process, whichever service instance asks. */
        private val sharedThrottle = PromptThrottle(SystemClock::elapsedRealtime)

        /** The open request, process-wide, so [PairPromptReceiver] can reach it. */
        private val open = AtomicReference<Request?>(null)

        /** A notification action arrived (main thread). Ignored unless [token] is the open request's. */
        internal fun deliver(token: String?, decision: PairDecision?) {
            val request = open.get() ?: return
            if (tokenMatches(request.token, token)) request.answer.complete(decision)
        }

        /** Main thread: the height of the request card on screen, 0 when none is shown. */
        internal fun cardHeightOnScreen(): Int = open.get()?.card?.height ?: 0

        /** No request is open. For tests. */
        internal fun isIdle(): Boolean = open.get() == null
    }
}
