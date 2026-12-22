package io.github.happyviet2003.betterairplay.ui

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.widget.ImageView
import androidx.core.view.isVisible
import io.github.happyviet2003.betterairplay.core.airplay.StreamStats
import kotlinx.coroutines.delay

/**
 * Verlässt man die App, geht mit der Surface auch das Bild verloren. Steht der Bildschirm des Macs gerade still, kommt
 * aber kein neues. Bis dahin zeigt [view] das letzte Bild als Standbild.
 */
internal class StillPicture(private val video: SurfaceView, private val view: ImageView) {
    private val handler = Handler(Looper.getMainLooper())
    private var picture: Bitmap? = null

    /** Solange die Surface noch lebt, also in onPause. */
    fun capture() {
        picture = null
        if (!video.holder.surface.isValid || video.width == 0 || video.height == 0) return
        val bitmap = Bitmap.createBitmap(video.width, video.height, Bitmap.Config.RGB_565)
        try {
            PixelCopy.request(video, bitmap, { if (it == PixelCopy.SUCCESS) picture = bitmap }, handler)
        } catch (e: IllegalArgumentException) {
            // Die Surface ist gerade verschwunden, dann eben ohne Standbild.
        }
    }

    /** Die nächste Übertragung soll nicht mit dem Bild der vorigen beginnen. */
    fun forget() {
        picture = null
    }

    /** Kehrt zurück, sobald das erste neue Bild zu sehen ist. */
    suspend fun showUntilNextFrame() {
        val bitmap = picture ?: return
        picture = null
        val rendered = StreamStats.framesRendered.get()
        view.setImageBitmap(bitmap)
        view.isVisible = true
        try {
            while (StreamStats.framesRendered.get() == rendered) delay(16)
            delay(UNTIL_VISIBLE_MS)
        } finally {
            view.isVisible = false
            view.setImageDrawable(null)
        }
    }

    private companion object {
        /** Zwischen Übergabe und Anzeige eines Bildes liegen ein paar Vsyncs. */
        const val UNTIL_VISIBLE_MS = 60L
    }
}
