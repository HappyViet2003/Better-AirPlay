// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

/**
 * Bringt Tonpakete in Reihenfolge, verwirft Dubletten (der Mac schickt jedes Paket bis zu dreimal) und fordert
 * Fehlendes nach. Ohne Lücke entsteht keine Wartezeit, hinter einer Lücke wartet kein Paket länger als [holdNs].
 *
 * Nicht threadsicher.
 */
internal class AudioReorderBuffer(
    private val holdNs: Long,
    private val requestResend: (first: Int, count: Int) -> Unit,
    private val deliver: (payload: ByteArray, rtpTime: Long) -> Unit,
) {
    private val payloads = arrayOfNulls<ByteArray>(SLOTS)
    private val rtpTimes = LongArray(SLOTS)
    private val arrivals = LongArray(SLOTS)
    /** Nächste auszuliefernde Nummer, -1 = noch offen. */
    private var next = -1
    private var highest = -1
    private var requestedNs = 0L

    fun add(sequence: Int, rtpTime: Long, payload: ByteArray, nowNs: Long) {
        if (next < 0 || distance(sequence, next) !in -SLOTS until SLOTS) restart(sequence)
        if (distance(sequence, next) < 0) return
        val slot = sequence % SLOTS
        if (payloads[slot] != null) return
        payloads[slot] = payload
        rtpTimes[slot] = rtpTime
        arrivals[slot] = nowNs
        StreamStats.audioPackets.incrementAndGet()

        val ahead = distance(sequence, highest)
        if (ahead > 0) highest = sequence
        deliverReady()
        if (ahead > 1) {
            request(wrap(sequence - ahead + 1), ahead - 1, nowNs)
        } else if (hasGap() && nowNs - requestedNs > RETRY_NS) {
            request(next, missingAtFront(), nowNs)
        }
        while (hasGap() && nowNs - arrivals[(next + missingAtFront()) % SLOTS] > holdNs) skipGap()
    }

    /** Verwirft alles. [nextSequence] ist die Nummer, mit der es weitergeht, oder -1, wenn unbekannt. */
    fun flush(nextSequence: Int) {
        if (nextSequence < 0) {
            payloads.fill(null)
            next = -1
        } else {
            restart(nextSequence)
        }
    }

    private fun restart(sequence: Int) {
        payloads.fill(null)
        next = sequence
        highest = wrap(sequence - 1)
    }

    private fun hasGap() = distance(highest, next) >= 0

    private fun deliverReady() {
        while (true) {
            val slot = next % SLOTS
            val payload = payloads[slot] ?: break
            payloads[slot] = null
            next = wrap(next + 1)
            deliver(payload, rtpTimes[slot])
        }
    }

    private fun skipGap() {
        val missing = missingAtFront()
        StreamStats.audioLost.addAndGet(missing.toLong())
        next = wrap(next + missing)
        deliverReady()
    }

    private fun missingAtFront(): Int {
        var count = 0
        while (payloads[(next + count) % SLOTS] == null) count++
        return count
    }

    private fun request(first: Int, count: Int, nowNs: Long) {
        requestedNs = nowNs
        if (count <= MAX_RESEND) requestResend(first, count)
    }

    private fun wrap(sequence: Int) = sequence and 0xFFFF

    /** Abstand a - b über den Überlauf der 16-Bit-Nummern hinweg. */
    private fun distance(a: Int, b: Int): Int = (a - b).toShort().toInt()

    private companion object {
        /** Muss 65536 teilen. */
        const val SLOTS = 512
        const val MAX_RESEND = 128
        const val RETRY_NS = 40_000_000L
    }
}
