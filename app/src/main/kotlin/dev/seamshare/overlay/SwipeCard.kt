package dev.seamshare.overlay

import android.content.Context
import android.os.Bundle
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.min

/**
 * An overlay card that can be swiped sideways off the screen ([onSwiped]), or dismissed by an
 * accessibility service's dismiss action; its buttons still take taps, and a tap on the card
 * itself clicks it when it is clickable. [onDragging] says when a drag starts (true) and when the
 * card springs back (false). The pair prompt and the arrival card share it.
 */
internal class SwipeCard(
    context: Context,
    private val onDragging: (Boolean) -> Unit = {},
    private val onSwiped: () -> Unit,
) : LinearLayout(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var dragging = false
        set(value) {
            if (field != value && value) onDragging(true)
            field = value
        }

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
                if (dragging) springBack()
                dragging = false
            }
        }
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isDismissable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (action == AccessibilityNodeInfo.ACTION_DISMISS) {
            onSwiped()
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }

    private fun springBack() {
        animate().translationX(0f).alpha(1f).setStartDelay(0).setDuration(150).start()
        onDragging(false)
    }

    private companion object {
        /** A swipe past a third of the card's width removes it. */
        const val SWIPE_FRACTION = 3f
    }
}
