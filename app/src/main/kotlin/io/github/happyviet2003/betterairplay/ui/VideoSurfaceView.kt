package io.github.happyviet2003.betterairplay.ui

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import io.github.happyviet2003.betterairplay.media.SurfaceSlot
import io.github.happyviet2003.betterairplay.media.VideoSize

/** Zeigt das Bild so groß wie möglich im richtigen Seitenverhältnis und reicht die Surface an den Decoder. */
class VideoSurfaceView(context: Context, attrs: AttributeSet?) : SurfaceView(context, attrs), SurfaceHolder.Callback {
    var videoSize: VideoSize? = null
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    /** Bildrate, auf die sich der Bildschirm einstellen soll. 0 = keine Vorgabe. */
    var frameRate = 0f
        set(value) {
            field = value
            applyFrameRate()
        }

    init {
        holder.addCallback(this)
    }

    /** Eine frische Surface ist schwarz. Sonst blitzt beim nächsten Verbinden das letzte Bild von vorher auf. */
    fun clear() {
        visibility = INVISIBLE
        post { visibility = VISIBLE }
    }

    private fun applyFrameRate() {
        val surface = holder.surface?.takeIf { it.isValid } ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            surface.setFrameRate(frameRate, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fitted = fitInside(videoSize, MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        setMeasuredDimension(fitted.width, fitted.height)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        applyFrameRate()
        SurfaceSlot.attach(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        SurfaceSlot.detach()
    }
}

/** Größtes Rechteck mit dem Seitenverhältnis von [video], das in [boxWidth] x [boxHeight] passt. */
internal fun fitInside(video: VideoSize?, boxWidth: Int, boxHeight: Int): VideoSize {
    if (video == null || video.width <= 0 || video.height <= 0) return VideoSize(boxWidth, boxHeight)
    val heightAtFullWidth = (boxWidth.toLong() * video.height / video.width).toInt()
    if (heightAtFullWidth <= boxHeight) return VideoSize(boxWidth, heightAtFullWidth)
    return VideoSize((boxHeight.toLong() * video.width / video.height).toInt(), boxHeight)
}
