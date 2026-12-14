package com.siconnect.sender.remote

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Laptop-style virtual mouse touchpad for controlling an Android TV Box over Bluetooth HID:
 * - 1-finger drag: move cursor smoothly
 * - 1-finger tap: Left Click
 * - 2-finger tap: Right Click (Back on Android TV)
 * - 2-finger vertical drag: Scroll Wheel
 */
class TouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Listener {
        fun onMove(dx: Int, dy: Int)
        fun onScroll(wheelDelta: Int)
        fun onLeftClick()
        fun onRightClick()
    }

    var listener: Listener? = null

    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L
    private var maxPointers = 0
    private var movedDistance = 0f
    private var scrollAccumulator = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                downTimeMs = System.currentTimeMillis()
                maxPointers = 1
                movedDistance = 0f
                scrollAccumulator = 0f
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount > maxPointers) {
                    maxPointers = event.pointerCount
                }
                lastX = averageX(event)
                lastY = averageY(event)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val curX = averageX(event)
                val curY = averageY(event)
                val dx = curX - lastX
                val dy = curY - lastY
                lastX = curX
                lastY = curY
                movedDistance += hypot(dx, dy)

                if (event.pointerCount >= 2) {
                    scrollAccumulator += dy
                    if (abs(scrollAccumulator) >= SCROLL_STEP_PX) {
                        val steps = (scrollAccumulator / SCROLL_STEP_PX).toInt()
                        scrollAccumulator -= steps * SCROLL_STEP_PX
                        // Positive wheel scrolls up, negative scrolls down
                        listener?.onScroll(-steps)
                    }
                } else if (maxPointers == 1) {
                    val speed = hypot(dx, dy)
                    val gain = if (speed > 20f) 1.75f else 1.25f
                    val outX = (dx * gain).roundToInt().coerceIn(-127, 127)
                    val outY = (dy * gain).roundToInt().coerceIn(-127, 127)
                    if (outX != 0 || outY != 0) {
                        listener?.onMove(outX, outY)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val elapsed = System.currentTimeMillis() - downTimeMs
                if (elapsed <= TAP_MAX_MS && movedDistance < TAP_SLOP_PX) {
                    if (maxPointers >= 2) {
                        listener?.onRightClick()
                    } else {
                        listener?.onLeftClick()
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun averageX(event: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until event.pointerCount) sum += event.getX(i)
        return sum / event.pointerCount
    }

    private fun averageY(event: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until event.pointerCount) sum += event.getY(i)
        return sum / event.pointerCount
    }

    companion object {
        private const val TAP_MAX_MS = 240L
        private const val TAP_SLOP_PX = 24f
        private const val SCROLL_STEP_PX = 36f
    }
}
