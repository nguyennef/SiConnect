package com.siconnect.sender.remote

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View

/**
 * Provides crisp, physical TV-remote-like tactile feedback:
 * - Instant micro-vibration on button press (uses hardware EFFECT_CLICK on Android 10+)
 * - Snappy press-down / release-spring scale & subtle alpha animation
 */
object RemoteHaptics {

    @SuppressLint("MissingPermission")
    fun vibrateClick(context: Context, strong: Boolean = false) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return

            if (!vibrator.hasVibrator()) return

            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                    val effectId = if (strong) {
                        VibrationEffect.EFFECT_HEAVY_CLICK
                    } else {
                        VibrationEffect.EFFECT_CLICK
                    }
                    vibrator.vibrate(VibrationEffect.createPredefined(effectId))
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                    val ms = if (strong) 22L else 12L
                    val amp = if (strong) 170 else 105
                    vibrator.vibrate(VibrationEffect.createOneShot(ms, amp))
                }
                else -> {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(if (strong) 20L else 12L)
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Attaches physical remote tactile press animation + micro-vibration to a button without
     * interfering with its OnClickListener or OnLongClickListener.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachPhysicalButtonFeel(view: View, strong: Boolean = false) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(0.91f)
                        .scaleY(0.91f)
                        .alpha(0.84f)
                        .setDuration(40L)
                        .start()
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    vibrateClick(v.context, strong = strong)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .alpha(1f)
                        .setDuration(95L)
                        .start()
                }
            }
            false
        }
    }
}
