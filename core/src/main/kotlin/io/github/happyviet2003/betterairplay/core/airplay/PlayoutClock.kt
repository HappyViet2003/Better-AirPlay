package io.github.happyviet2003.betterairplay.core.airplay

/**
 * Rechnet Sender-Zeitstempel in lokale Anzeigezeiten um, für Bild und Ton gemeinsam.
 *
 * Die kürzeste beobachtete Laufzeit (Ankunft minus Senderzeit) der letzten Sekunden gilt als Uhrenversatz.
 * Darauf kommt der Puffer [bufferNs], der WLAN-Schwankungen ausgleicht. Das braucht keine genaue NTP-Messung.
 */
class PlayoutClock(bufferNs: Long) {
    @Volatile
    var bufferNs: Long = bufferNs
        private set

    private val windowMin = LongArray(WINDOWS) { Long.MAX_VALUE }
    private var windowIndex = 0
    private var windowStartNs = Long.MIN_VALUE

    /** Kürzeste Laufzeit im Fenster oder [Long.MAX_VALUE], solange noch kein Bild kam. */
    @Volatile
    var offsetNs: Long = Long.MAX_VALUE
        private set

    @Synchronized
    fun onArrival(senderTimeNs: Long, arrivalNs: Long) {
        if (windowStartNs == Long.MIN_VALUE) windowStartNs = arrivalNs
        // Nach langem Stillstand sind beide Uhren auseinandergelaufen, dann zählt keine alte Messung mehr.
        if (arrivalNs - windowStartNs > MAX_PAUSE_NS) windowMin.fill(Long.MAX_VALUE)
        if (arrivalNs - windowStartNs > WINDOW_NS) {
            windowIndex = (windowIndex + 1) % WINDOWS
            windowMin[windowIndex] = Long.MAX_VALUE
            windowStartNs = arrivalNs
        }
        val transit = arrivalNs - senderTimeNs
        if (transit < windowMin[windowIndex]) windowMin[windowIndex] = transit
        offsetNs = windowMin.min()
    }

    /** Geplante lokale Zeit ([System.nanoTime]) oder null, solange der Versatz unbekannt ist. */
    fun localTimeNs(senderTimeNs: Long): Long? {
        val offset = offsetNs
        return if (offset == Long.MAX_VALUE) null else senderTimeNs + offset + bufferNs
    }

    /** Bild und Ton passen den Puffer von verschiedenen Threads aus an. */
    @Synchronized
    fun addBuffer(deltaNs: Long) {
        bufferNs += deltaNs
    }

    @Synchronized
    fun reset() {
        windowMin.fill(Long.MAX_VALUE)
        windowStartNs = Long.MIN_VALUE
        offsetNs = Long.MAX_VALUE
    }

    private companion object {
        const val WINDOWS = 5
        const val WINDOW_NS = 2_000_000_000L
        const val MAX_PAUSE_NS = 60_000_000_000L
    }
}
