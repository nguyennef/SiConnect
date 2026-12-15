package com.siconnect.sender.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import kotlin.math.hypot
import kotlin.math.min

/**
 * Hardware-accelerated TextureView for the live TV mirror supporting:
 * - 2-finger pinch-to-zoom (1.0x .. 4.0x) around focal point + 2-finger panning
 * - 1-finger panning when zoomed in (> 1.05x)
 * - Instant 1-finger tap mapped precisely through the inverse zoom/pan matrix to [0..1] TV coordinates
 * - 1-finger swipe sent directly to TV when at 1.0x
 */
class ZoomableTvTextureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : TextureView(context, attrs, defStyleAttr) {

    interface InteractionListener {
        fun onTapTv(normX: Float, normY: Float, viewX: Float, viewY: Float)
        fun onSwipeTv(startNx: Float, startNy: Float, endNx: Float, endNy: Float, durationMs: Int)
        fun onZoomChanged(zoomScale: Float)
    }

    var interactionListener: InteractionListener? = null

    private var videoWidth = 16
    private var videoHeight = 9

    private var zoomScale = 1f
    private var panX = 0f
    private var panY = 0f

    // Current transformed video bounds in view coordinates
    private var dispLeft = 0f
    private var dispTop = 0f
    private var dispWidth = 0f
    private var dispHeight = 0f

    private val transformMatrix = Matrix()
    private val tapSlopPx = 18f * resources.displayMetrics.density

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downTimeMs = 0L
    private var hadMultiTouch = false
    private var isPanning = false
    private var prevFocusX = 0f
    private var prevFocusY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                hadMultiTouch = true
                prevFocusX = detector.focusX
                prevFocusY = detector.focusY
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val viewW = width.toFloat()
                val viewH = height.toFloat()
                if (viewW <= 0f || viewH <= 0f) return false

                val oldScale = zoomScale
                val newScale = (oldScale * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                val ratio = newScale / oldScale

                val cx = viewW / 2f
                val cy = viewH / 2f
                val fx = detector.focusX
                val fy = detector.focusY

                // Focal-point zoom + simultaneous 2-finger pan delta
                panX = (panX + cx - fx) * ratio + fx - cx + (fx - prevFocusX)
                panY = (panY + cy - fy) * ratio + fy - cy + (fy - prevFocusY)
                prevFocusX = fx
                prevFocusY = fy
                zoomScale = newScale

                applyTransform()
                interactionListener?.onZoomChanged(zoomScale)
                return true
            }
        }
    )

    fun setVideoSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (videoWidth == w && videoHeight == h) return
        videoWidth = w
        videoHeight = h
        post { applyTransform() }
    }

    fun resetZoom() {
        zoomScale = 1f
        panX = 0f
        panY = 0f
        applyTransform()
        interactionListener?.onZoomChanged(zoomScale)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyTransform()
    }

    private fun applyTransform() {
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (viewW <= 0f || viewH <= 0f || videoWidth <= 0 || videoHeight <= 0) return

        val fitScale = min(viewW / videoWidth.toFloat(), viewH / videoHeight.toFloat())
        val baseW = videoWidth * fitScale
        val baseH = videoHeight * fitScale

        dispWidth = baseW * zoomScale
        dispHeight = baseH * zoomScale

        val maxPanX = ((dispWidth - viewW) / 2f).coerceAtLeast(0f)
        val maxPanY = ((dispHeight - viewH) / 2f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)

        val cx = viewW / 2f
        val cy = viewH / 2f
        dispLeft = (cx + panX) - dispWidth / 2f
        dispTop = (cy + panY) - dispHeight / 2f

        transformMatrix.reset()
        transformMatrix.postScale(dispWidth / viewW, dispHeight / viewH)
        transformMatrix.postTranslate(dispLeft, dispTop)
        setTransform(transformMatrix)
        invalidate()
    }

    private fun toTvNormalized(viewX: Float, viewY: Float): Pair<Float, Float>? {
        if (dispWidth <= 1f || dispHeight <= 1f) return null
        val nx = (viewX - dispLeft) / dispWidth
        val ny = (viewY - dispTop) / dispHeight
        if (nx < -0.02f || nx > 1.02f || ny < -0.02f || ny > 1.02f) return null
        return nx.coerceIn(0f, 1f) to ny.coerceIn(0f, 1f)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                downTimeMs = System.currentTimeMillis()
                hadMultiTouch = false
                isPanning = false
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                hadMultiTouch = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!hadMultiTouch && event.pointerCount == 1 && zoomScale > 1.05f) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    val totalDist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                    if (isPanning || totalDist > tapSlopPx) {
                        isPanning = true
                        panX += dx
                        panY += dy
                        applyTransform()
                    }
                    lastX = event.x
                    lastY = event.y
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (!hadMultiTouch && !isPanning) {
                    val dist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                    val startNorm = toTvNormalized(downX, downY)
                    val endNorm = toTvNormalized(event.x, event.y)
                    if (dist <= tapSlopPx) {
                        if (endNorm != null) {
                            interactionListener?.onTapTv(endNorm.first, endNorm.second, event.x, event.y)
                        }
                    } else if (zoomScale <= 1.05f && startNorm != null && endNorm != null) {
                        val duration = (System.currentTimeMillis() - downTimeMs).toInt().coerceIn(80, 900)
                        interactionListener?.onSwipeTv(
                            startNorm.first,
                            startNorm.second,
                            endNorm.first,
                            endNorm.second,
                            duration
                        )
                    }
                }
                if (zoomScale < 1.03f) {
                    resetZoom()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                isPanning = false
                return true
            }
        }
        return true
    }

    companion object {
        private const val MIN_ZOOM = 1f
        private const val MAX_ZOOM = 4f
    }
}
