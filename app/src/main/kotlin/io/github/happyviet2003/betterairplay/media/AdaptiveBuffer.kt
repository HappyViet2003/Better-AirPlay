package io.github.happyviet2003.betterairplay.media

import io.github.happyviet2003.betterairplay.core.Log
import io.github.happyviet2003.betterairplay.core.airplay.PlayoutClock

/**
 * Vergrößert den Bildpuffer, wenn das WLAN stärker schwankt als eingeplant, und verkleinert ihn nach einer ruhigen Minute
 * wieder. Ein einzelner Aussetzer zählt nicht, sonst bliebe das Bild seinetwegen dauerhaft verzögert.
 */
internal class AdaptiveBuffer(private val clock: PlayoutClock) {
    private var addedNs = 0L
    private var stalls = 0
    private var stallStartNs = 0L
    private var windowStartNs = 0L
    private var worstNs = 0L
    private var lastLateNs = 0L
    private var lastChangeNs = 0L

    /** @param slackNs so viel Zeit bleibt dem fertigen Bild bis zu seinem Anzeigetermin, negativ = zu spät */
    fun onFrame(slackNs: Long, nowNs: Long) {
        if (slackNs >= 0) {
            if (addedNs > 0 && nowNs - maxOf(lastLateNs, lastChangeNs) > CALM_NS) change(-minOf(SHRINK_NS, addedNs), nowNs)
            return
        }
        // Dauerhaft zu spät zählt wie ein Stocken pro Sekunde.
        if (nowNs - lastLateNs > STALL_GAP_NS || nowNs - stallStartNs > SECOND) {
            if (nowNs - windowStartNs > WINDOW_NS) {
                windowStartNs = nowNs
                stalls = 0
                worstNs = 0
            }
            stallStartNs = nowNs
            stalls++
        }
        lastLateNs = nowNs
        worstNs = maxOf(worstNs, -slackNs)
        val growNs = minOf(worstNs + MARGIN_NS, MAX_GROW_NS, MAX_ADDED_NS - addedNs)
        if (stalls >= STALLS_TO_GROW && growNs > 0) {
            change(growNs, nowNs)
            stalls = 0
            worstNs = 0
        }
    }

    /** Gibt den eigenen Zuschlag zurück: Die Uhr gehört zur Sitzung und überlebt diesen Bildstrom. */
    fun release() {
        clock.addBuffer(-addedNs)
        addedNs = 0
    }

    private fun change(deltaNs: Long, nowNs: Long) {
        addedNs += deltaNs
        lastChangeNs = nowNs
        clock.addBuffer(deltaNs)
        Log.i("WLAN-Schwankung: Bildpuffer jetzt ${clock.bufferNs / 1_000_000} ms")
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        const val STALL_GAP_NS = 200_000_000L
        const val WINDOW_NS = 10 * SECOND
        const val STALLS_TO_GROW = 3
        const val MARGIN_NS = 5_000_000L
        const val MAX_GROW_NS = 40_000_000L
        const val MAX_ADDED_NS = 120_000_000L
        const val CALM_NS = 60 * SECOND
        const val SHRINK_NS = 10_000_000L
    }
}
