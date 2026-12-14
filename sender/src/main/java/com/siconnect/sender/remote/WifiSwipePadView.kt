package com.siconnect.sender.remote

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Google TV / Google Home style Swipe Control Pad:
 * - Swipe Up/Down/Left/Right anywhere to navigate TV smoothly (with continuous stepping on long drags)
 * - Single Tap to press OK / Select
 * - Long Press to open Menu / Recents
 */
class WifiSwipePadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Listener {
        fun onSwipeDirection(directionKey: String)
        fun onTapOk()
        fun onLongPressMenu()
    }

    var listener: Listener? = null

    private val density = resources.displayMetrics.density
    private val swipeStepPx = 36f * density
    private val tapSlopPx = 14f * density

    private val handler = Handler(Looper.getMainLooper())
    private var downX = 0f
    private var downY = 0f
    private var anchorX = 0f
    private var anchorY = 0f
    private var didSwipe = false
    private var didLongPress = false

    private val longPressRunnable = Runnable {
        if (!didSwipe) {
            didLongPress = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            listener?.onLongPressMenu()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                downY = event.y
                anchorX = event.x
                anchorY = event.y
                didSwipe = false
                didLongPress = false
                handler.removeCallbacks(longPressRunnable)
                handler.postDelayed(longPressRunnable, 550L)
                isPressed = true
                animate().scaleX(0.97f).scaleY(0.97f).setDuration(45L).start()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (didLongPress) return true
                val dx = event.x - anchorX
                val dy = event.y - anchorY
                val absX = abs(dx)
                val absY = abs(dy)

                if (absX >= swipeStepPx || absY >= swipeStepPx) {
                    didSwipe = true
                    handler.removeCallbacks(longPressRunnable)
                    val key = if (absX > absY) {
                        if (dx > 0f) "RIGHT" else "LEFT"
                    } else {
                        if (dy > 0f) "DOWN" else "UP"
                    }
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    RemoteHaptics.vibrateClick(context, strong = false)
                    listener?.onSwipeDirection(key)
                    // Reset anchor so user can keep sliding continuously across multiple items!
                    anchorX = event.x
                    anchorY = event.y
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                parent?.requestDisallowInterceptTouchEvent(false)
                isPressed = false
                animate().scaleX(1f).scaleY(1f).setDuration(90L).start()
                if (!didSwipe && !didLongPress) {
                    val dist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                    if (dist <= tapSlopPx) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        RemoteHaptics.vibrateClick(context, strong = true)
                        listener?.onTapOk()
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                parent?.requestDisallowInterceptTouchEvent(false)
                isPressed = false
                animate().scaleX(1f).scaleY(1f).setDuration(90L).start()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
