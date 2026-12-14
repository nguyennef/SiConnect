package com.siconnect.sender.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.siconnect.shared.TouchEventPayload

/**
 * Optional AccessibilityService used ONLY when the user explicitly enables
 * "Tương tác ngược từ TV (Remote Control)". Executes tap, swipe, and scroll gestures
 * received from the Android TV receiver via dispatchGesture().
 */
class SiConnectAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "SiConnectAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not inspecting window content — gesture injection only.
    }

    override fun onInterrupt() {
        Log.d(TAG, "SiConnectAccessibilityService interrupted")
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun executeTouchEvent(event: TouchEventPayload) {
        when (event.action) {
            TouchEventPayload.ACTION_BACK -> {
                performGlobalAction(GLOBAL_ACTION_BACK)
                return
            }
            TouchEventPayload.ACTION_HOME -> {
                performGlobalAction(GLOBAL_ACTION_HOME)
                return
            }
        }

        val (screenW, screenH) = getRealScreenSize()
        if (screenW <= 0 || screenH <= 0) return

        val startX = (event.startX * screenW).coerceIn(1f, screenW - 1f)
        val startY = (event.startY * screenH).coerceIn(1f, screenH - 1f)

        val path = Path()
        val durationMs: Long

        when (event.action) {
            TouchEventPayload.ACTION_TAP -> {
                path.moveTo(startX, startY)
                path.lineTo(startX, startY)
                durationMs = event.durationMs.toLong().coerceIn(30L, 120L)
            }
            TouchEventPayload.ACTION_SWIPE -> {
                val endX = (event.endX * screenW).coerceIn(1f, screenW - 1f)
                val endY = (event.endY * screenH).coerceIn(1f, screenH - 1f)
                path.moveTo(startX, startY)
                path.lineTo(endX, endY)
                durationMs = event.durationMs.toLong().coerceIn(80L, 1_200L)
            }
            TouchEventPayload.ACTION_SCROLL -> {
                val scrollPixels = (screenH * 0.28f) * if (event.scrollDeltaY > 0f) 1f else -1f
                val targetY = (startY + scrollPixels).coerceIn(1f, screenH - 1f)
                path.moveTo(startX, startY)
                path.lineTo(startX, targetY)
                durationMs = event.durationMs.toLong().coerceIn(120L, 400L)
            }
            else -> return
        }

        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        dispatchGesture(gesture, null, null)
    }

    @Suppress("DEPRECATION")
    private fun getRealScreenSize(): Pair<Float, Float> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            bounds.width().toFloat() to bounds.height().toFloat()
        } else {
            val metrics = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels.toFloat() to metrics.heightPixels.toFloat()
        }
    }

    companion object {
        private const val TAG = "SiConnectAccessibility"

        @Volatile
        private var instance: SiConnectAccessibilityService? = null

        fun dispatchFromTv(event: TouchEventPayload) {
            instance?.executeTouchEvent(event)
        }

        fun isServiceEnabled(context: Context): Boolean {
            val expectedComponent = ComponentName(context, SiConnectAccessibilityService::class.java)
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false

            return enabledServices.split(':')
                .mapNotNull { ComponentName.unflattenFromString(it) }
                .any { it == expectedComponent }
        }
    }
}
