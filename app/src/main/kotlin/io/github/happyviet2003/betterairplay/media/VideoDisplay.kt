package io.github.happyviet2003.betterairplay.media

import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs

data class VideoSize(val width: Int, val height: Int) {
    override fun toString() = "${width}x$height"
}

/** Sichtbare Bildgröße des laufenden Videos. Der Decoder setzt sie, die Oberfläche passt das Seitenverhältnis an. */
object VideoDisplay {
    val size = MutableStateFlow<VideoSize?>(null)
}

/**
 * Wählt die sichtbare Größe. Manche Decoder skalieren auf den Bildschirm und melden das Ergebnis als Zuschnitt, das
 * verzerrt das Bild. Ein echter Zuschnitt entfernt nur wenige Zeilen, alles andere verliert gegen die Größe aus der SPS.
 */
internal fun visibleSize(sps: VideoSize, reported: VideoSize): VideoSize {
    if (sps.width < MIN_EDGE || sps.height < MIN_EDGE) return reported
    val scaleX = reported.width.toDouble() / sps.width
    val scaleY = reported.height.toDouble() / sps.height
    val isCrop = scaleX in 0.9..1.0 && scaleY in 0.9..1.0 && abs(scaleX / scaleY - 1) <= 0.05
    return if (isCrop) reported else sps
}

private const val MIN_EDGE = 64
