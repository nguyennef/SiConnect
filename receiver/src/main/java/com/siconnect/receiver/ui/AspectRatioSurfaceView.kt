package com.siconnect.receiver.ui

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import kotlin.math.roundToInt

/**
 * Custom SurfaceView supporting two display modes on Android TV:
 * - Fit (default): preserves exact Portrait/Landscape aspect ratio without cropping.
 * - Fill/Zoom (toggle via TV OK button in landscape): scales to eliminate black side/top bars
 *   when mirroring 20:9 phones playing 16:9 fullscreen YouTube videos on a 16:9 TV.
 */
class AspectRatioSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr) {

    private var videoWidth = 16
    private var videoHeight = 9
    private var fillLandscape = false

    fun setVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (videoWidth == width && videoHeight == height) return
        videoWidth = width
        videoHeight = height
        requestLayout()
    }

    fun toggleFillMode(): Boolean {
        fillLandscape = !fillLandscape
        requestLayout()
        return fillLandscape
    }

    fun resetFillMode() {
        if (fillLandscape) {
            fillLandscape = false
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxWidth = MeasureSpec.getSize(widthMeasureSpec)
        val maxHeight = MeasureSpec.getSize(heightMeasureSpec)

        if (maxWidth <= 0 || maxHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }

        val targetRatio = videoWidth.toFloat() / videoHeight.toFloat()
        val containerRatio = maxWidth.toFloat() / maxHeight.toFloat()
        val isLandscapeVideo = videoWidth > videoHeight

        val measuredWidth: Int
        val measuredHeight: Int
        if (fillLandscape && isLandscapeVideo) {
            // Center-crop fill so 16:9 YouTube video inside a 20:9 phone screen fills 100% of a 16:9 TV
            if (targetRatio > containerRatio) {
                measuredHeight = maxHeight
                measuredWidth = (maxHeight * targetRatio).roundToInt()
            } else {
                measuredWidth = maxWidth
                measuredHeight = (maxWidth / targetRatio).roundToInt()
            }
        } else {
            if (targetRatio > containerRatio) {
                measuredWidth = maxWidth
                measuredHeight = (maxWidth / targetRatio).roundToInt().coerceAtMost(maxHeight)
            } else {
                measuredHeight = maxHeight
                measuredWidth = (maxHeight * targetRatio).roundToInt().coerceAtMost(maxWidth)
            }
        }

        setMeasuredDimension(measuredWidth, measuredHeight)
    }

    fun toNormalizedCoordinates(localX: Float, localY: Float): Pair<Float, Float>? {
        if (width <= 0 || height <= 0) return null
        val nx = (localX / width.toFloat()).coerceIn(0f, 1f)
        val ny = (localY / height.toFloat()).coerceIn(0f, 1f)
        return nx to ny
    }
}
