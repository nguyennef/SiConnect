package com.siconnect.sender.ui

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import kotlin.math.roundToInt

/**
 * Aspect-ratio preserving SurfaceView for displaying the live Android TV screen on the phone
 * and mapping direct finger taps/swipes accurately into normalized [0..1] TV coordinates.
 */
class TvAspectSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr) {

    private var videoWidth = 16
    private var videoHeight = 9

    fun setVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (videoWidth == width && videoHeight == height) return
        videoWidth = width
        videoHeight = height
        requestLayout()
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

        val measuredWidth: Int
        val measuredHeight: Int
        if (targetRatio > containerRatio) {
            measuredWidth = maxWidth
            measuredHeight = (maxWidth / targetRatio).roundToInt().coerceAtMost(maxHeight)
        } else {
            measuredHeight = maxHeight
            measuredWidth = (maxHeight * targetRatio).roundToInt().coerceAtMost(maxWidth)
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
