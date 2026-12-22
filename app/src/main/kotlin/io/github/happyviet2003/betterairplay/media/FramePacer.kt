package io.github.happyviet2003.betterairplay.media

import kotlin.math.roundToLong

/**
 * Verteilt Bilder gleichmäßig auf das Vsync-Raster des Fernsehers. Reine Rechnung ohne Android, alle Zeiten in ns.
 *
 * Einfaches Runden auf den nächsten Vsync ruckelt, sobald die Zielzeiten nahe der Mitte zwischen zwei Vsyncs liegen:
 * kleines Zittern ergibt dann abwechselnd 0 und 2 Vsyncs Abstand. Deshalb zählt der Abstand zum vorigen Bild, und erst
 * wenn die Abweichung vom Ziel zu groß wird, springt das Raster einmal nach.
 */
internal class FramePacer {
    /** Dauer eines Vsyncs oder 0, solange unbekannt. */
    var periodNs = 0L
        private set
    private var vsyncNs = 0L
    private var lastTargetNs = NONE
    private var lastShowNs = NONE

    fun onVsync(timeNs: Long, periodNs: Long) {
        vsyncNs = timeNs
        this.periodNs = periodNs
    }

    /** Vergisst das vorige Bild, zum Beispiel nach einem Wechsel der Surface. */
    fun reset() {
        lastTargetNs = NONE
        lastShowNs = NONE
    }

    /** Vsync, zu dem ein Bild mit der Zielzeit [targetNs] erscheinen soll. */
    fun plan(targetNs: Long, nowNs: Long): Long {
        if (periodNs == 0L) return maxOf(targetNs, nowNs)
        var showNs = snap(targetNs)
        if (lastShowNs != NONE) {
            val steps = ((targetNs - lastTargetNs).toDouble() / periodNs).roundToLong()
            val steady = snap(lastShowNs + steps * periodNs)
            if (steps < MAX_STEPS && steady - targetNs in -periodNs * 3 / 4..maxLateNs) showNs = steady
            showNs = maxOf(showNs, snap(lastShowNs + periodNs))
        }
        val earliestNs = nowNs + MARGIN_NS
        if (showNs < earliestNs) {
            showNs = snap(earliestNs)
            if (showNs < earliestNs) showNs += periodNs
        }
        return showNs
    }

    /** Das Bild mit [targetNs] erscheint bei [showNs]. */
    fun commit(targetNs: Long, showNs: Long) {
        lastTargetNs = targetNs
        lastShowNs = showNs
    }

    /** Käme das nächste, schon fertige Bild zu spät, wenn bei [showNs] noch dieses hier erscheint? */
    fun crowdsOut(showNs: Long, nextTargetNs: Long): Boolean = showNs + periodNs - nextTargetNs > maxLateNs

    /**
     * Zeitstempel für releaseOutputBuffer. SurfaceFlinger zeigt ein Bild am ersten Vsync nach dem Stempel.
     * Ein Stempel kurz nach dem vorigen Vsync ist unempfindlich gegen kleine Messfehler.
     */
    fun releaseTimeNs(showNs: Long): Long = showNs - periodNs * 4 / 5

    /** So viel früher bekommt SurfaceFlinger das Bild. Android empfiehlt rund zwei Vsyncs. */
    val leadNs: Long get() = periodNs * 2 + MARGIN_NS

    private val maxLateNs: Long get() = periodNs * 5 / 4

    private fun snap(timeNs: Long): Long =
        vsyncNs + ((timeNs - vsyncNs).toDouble() / periodNs).roundToLong() * periodNs

    private companion object {
        const val NONE = Long.MIN_VALUE
        const val MARGIN_NS = 4_000_000L
        /** Nach einer Pause darf das Raster neu einrasten, das sieht niemand. */
        const val MAX_STEPS = 10
    }
}
