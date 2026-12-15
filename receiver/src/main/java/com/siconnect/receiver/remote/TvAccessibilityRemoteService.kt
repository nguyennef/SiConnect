package com.siconnect.receiver.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.siconnect.shared.TouchEventPayload
import kotlin.math.abs

/**
 * TV-side AccessibilityService enabling Wi-Fi Remote control (Google TV-style swipe/D-pad,
 * Vietnamese UTF-8 text injection, Back/Home/Menu, and direct tap/swipe on the live TV mirror)
 * without needing Bluetooth or broken OEM 4-digit pairing popups.
 */
class TvAccessibilityRemoteService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "TvAccessibilityRemoteService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand remote command execution only.
    }

    override fun onInterrupt() {
        Log.d(TAG, "TvAccessibilityRemoteService interrupted")
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun handleTouchEvent(event: TouchEventPayload) {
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
        if (screenW <= 0f || screenH <= 0f) return

        val startX = (event.startX * screenW).coerceIn(1f, screenW - 1f)
        val startY = (event.startY * screenH).coerceIn(1f, screenH - 1f)

        val path = Path()
        val durationMs: Long

        when (event.action) {
            TouchEventPayload.ACTION_TAP -> {
                // On Android TV (Leanback / TV360 / Settings), many views ignore raw touch gestures.
                // First find the deepest interactive AccessibilityNodeInfo at (startX, startY)
                // and perform ACTION_FOCUS + ACTION_CLICK directly; fall back to dispatchGesture.
                if (clickNodeAtScreenPosition(startX, startY)) {
                    return
                }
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

    private fun clickNodeAtScreenPosition(x: Float, y: Float): Boolean {
        val ix = x.toInt()
        val iy = y.toInt()
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            windows?.forEach { win ->
                win.root?.let { roots.add(it) }
            }
        } catch (_: Exception) {
        }
        if (roots.isEmpty()) {
            rootInActiveWindow?.let { roots.add(it) }
        }
        if (roots.isEmpty()) return false

        val (screenW, screenH) = getRealScreenSize()
        val maxNodeArea = (screenW * screenH * 0.70f).toLong().coerceAtLeast(1L)

        var bestNode: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        val rect = Rect()

        fun scan(node: AccessibilityNodeInfo) {
            if (!node.isVisibleToUser) return
            node.getBoundsInScreen(rect)
            if (rect.isEmpty || !rect.contains(ix, iy)) return

            if (node.isClickable || node.isFocusable) {
                val area = rect.width().toLong() * rect.height().toLong()
                if (area in 1 until bestArea && area < maxNodeArea) {
                    bestArea = area
                    bestNode = node
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child)
            }
        }

        for (root in roots) {
            scan(root)
        }

        val target = bestNode ?: return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        // Walk up to nearest clickable ancestor if leaf was only focusable
        var parent = target.parent
        var depth = 0
        while (parent != null && depth < 5) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            parent = parent.parent
            depth++
        }
        return false
    }

    private fun handleNavKey(keyName: String): Boolean {
        return when (keyName.uppercase()) {
            "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "MENU" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "POWER" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                } else {
                    performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
                }
            }
            "OK", "ENTER" -> performOkClick()
            "UP" -> moveDirectionalFocus(View.FOCUS_UP)
            "DOWN" -> moveDirectionalFocus(View.FOCUS_DOWN)
            "LEFT" -> moveDirectionalFocus(View.FOCUS_LEFT)
            "RIGHT" -> moveDirectionalFocus(View.FOCUS_RIGHT)
            "BACKSPACE" -> deleteOneCharacter()
            else -> false
        }
    }

    private fun performOkClick(): Boolean {
        val focused = findCurrentFocusedNode()
        if (focused != null) {
            if (focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            // Fallback: tap exact center of the focused node's bounding box
            val bounds = Rect()
            focused.getBoundsInScreen(bounds)
            if (!bounds.isEmpty) {
                tapScreenPixels(bounds.exactCenterX(), bounds.exactCenterY())
                return true
            }
        }
        // Final fallback: tap center of screen
        val (w, h) = getRealScreenSize()
        if (w > 0f && h > 0f) {
            tapScreenPixels(w / 2f, h / 2f)
            return true
        }
        return false
    }

    private fun moveDirectionalFocus(direction: Int): Boolean {
        val focused = findCurrentFocusedNode()

        // 1. Try Android's built-in spatial focusSearch from the currently focused node
        if (focused != null) {
            val next = try {
                focused.focusSearch(direction)
            } catch (_: Exception) {
                null
            }
            if (next != null && next != focused) {
                if (focusNode(next)) return true
            }
        }

        // 2. Geometric directional neighbor search across visible interactive nodes
        val root = rootInActiveWindow
        if (root != null) {
            val candidates = ArrayList<AccessibilityNodeInfo>(64)
            collectInteractiveNodes(root, candidates)

            if (candidates.isNotEmpty()) {
                if (focused == null) {
                    val first = candidates.firstOrNull { it.isFocusable } ?: candidates.first()
                    if (focusNode(first)) return true
                } else {
                    val curRect = Rect()
                    focused.getBoundsInScreen(curRect)
                    val cx = curRect.exactCenterX()
                    val cy = curRect.exactCenterY()

                    var bestNode: AccessibilityNodeInfo? = null
                    var bestScore = Float.MAX_VALUE
                    val tmpRect = Rect()

                    for (cand in candidates) {
                        if (cand == focused) continue
                        cand.getBoundsInScreen(tmpRect)
                        if (tmpRect.isEmpty) continue
                        val nx = tmpRect.exactCenterX()
                        val ny = tmpRect.exactCenterY()
                        val dx = nx - cx
                        val dy = ny - cy

                        val inDirection = when (direction) {
                            View.FOCUS_UP -> dy < -8f
                            View.FOCUS_DOWN -> dy > 8f
                            View.FOCUS_LEFT -> dx < -8f
                            View.FOCUS_RIGHT -> dx > 8f
                            else -> false
                        }
                        if (!inDirection) continue

                        val primary = when (direction) {
                            View.FOCUS_UP, View.FOCUS_DOWN -> abs(dy)
                            else -> abs(dx)
                        }
                        val secondary = when (direction) {
                            View.FOCUS_UP, View.FOCUS_DOWN -> abs(dx)
                            else -> abs(dy)
                        }
                        // Strongly prefer aligned elements in the chosen direction
                        val score = primary + secondary * 2.5f
                        if (score < bestScore) {
                            bestScore = score
                            bestNode = cand
                        }
                    }

                    if (bestNode != null && focusNode(bestNode)) {
                        return true
                    }
                }
            }
        }

        // 3. Gesture swipe fallback (works on WebView / Cobalt YouTube / custom canvases)
        return performDirectionalSwipeFallback(direction)
    }

    private fun focusNode(node: AccessibilityNodeInfo): Boolean {
        if (node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return true
        if (node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)) return true
        return false
    }

    private fun performDirectionalSwipeFallback(direction: Int): Boolean {
        val (w, h) = getRealScreenSize()
        if (w <= 0f || h <= 0f) return false
        val cx = w * 0.5f
        val cy = h * 0.5f
        val dx = w * 0.22f
        val dy = h * 0.22f

        // Swipe opposite to move viewport in requested direction
        val (x1, y1, x2, y2) = when (direction) {
            View.FOCUS_UP -> floatArrayOf(cx, cy - dy, cx, cy + dy)
            View.FOCUS_DOWN -> floatArrayOf(cx, cy + dy, cx, cy - dy)
            View.FOCUS_LEFT -> floatArrayOf(cx - dx, cy, cx + dx, cy)
            View.FOCUS_RIGHT -> floatArrayOf(cx + dx, cy, cx - dx, cy)
            else -> return false
        }
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 180L))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private fun handleInjectText(text: String): Boolean {
        val clean = text.trimEnd('\n', '\r')
        val submitAfter = text.endsWith("\n")
        val target = findEditableNode() ?: return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val existing = target.text?.toString().orEmpty()
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) target.hintText?.toString() else null
        val combined = if (existing.isEmpty() || existing == hint) {
            clean
        } else {
            existing + clean
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined)
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok && submitAfter && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return ok
    }

    private fun deleteOneCharacter(): Boolean {
        val target = findEditableNode() ?: return false
        val existing = target.text?.toString().orEmpty()
        if (existing.isEmpty()) return false
        val updated = existing.dropLast(1)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findCurrentFocusedNode(): AccessibilityNodeInfo? {
        return try {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
                ?: rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (_: Exception) {
            null
        }
    }

    private fun findEditableNode(): AccessibilityNodeInfo? {
        val focused = findCurrentFocusedNode()
        if (focused != null && focused.isEditable) return focused
        val root = rootInActiveWindow ?: return null
        return findFirstEditable(root)
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child)
            if (found != null) return found
        }
        return null
    }

    private fun collectInteractiveNodes(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (out.size >= 160) return
        if (!node.isVisibleToUser) return
        if (node.isFocusable || node.isClickable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (!rect.isEmpty && rect.width() > 8 && rect.height() > 8) {
                out.add(node)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectInteractiveNodes(child, out)
        }
    }

    private fun tapScreenPixels(x: Float, y: Float) {
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x, y)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 45L))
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
        private const val TAG = "TvAccessibilityRemote"

        @Volatile
        private var instance: TvAccessibilityRemoteService? = null

        fun isRunning(): Boolean = instance != null

        fun isServiceEnabled(context: Context): Boolean {
            if (instance != null) return true
            val expected = ComponentName(context, TvAccessibilityRemoteService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':')
                .mapNotNull { ComponentName.unflattenFromString(it) }
                .any { it == expected }
        }

        /**
         * Executes a remote navigation/media/volume key on the TV Box.
         * Volume, Mute, and Play/Pause work natively even without Accessibility enabled!
         */
        fun executeKey(context: Context, keyName: String): Boolean {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            when (keyName.uppercase()) {
                "VOL_UP" -> {
                    audioManager?.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_RAISE,
                        AudioManager.FLAG_SHOW_UI
                    )
                    return true
                }
                "VOL_DOWN" -> {
                    audioManager?.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_LOWER,
                        AudioManager.FLAG_SHOW_UI
                    )
                    return true
                }
                "MUTE" -> {
                    audioManager?.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_TOGGLE_MUTE,
                        AudioManager.FLAG_SHOW_UI
                    )
                    return true
                }
                "PLAY_PAUSE" -> {
                    audioManager?.dispatchMediaKeyEvent(
                        KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    )
                    audioManager?.dispatchMediaKeyEvent(
                        KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    )
                    return true
                }
            }
            return instance?.handleNavKey(keyName) ?: false
        }

        fun dispatchTouch(event: TouchEventPayload): Boolean {
            val svc = instance ?: return false
            svc.handleTouchEvent(event)
            return true
        }

        fun injectText(text: String): Boolean {
            return instance?.handleInjectText(text) ?: false
        }
    }
}
