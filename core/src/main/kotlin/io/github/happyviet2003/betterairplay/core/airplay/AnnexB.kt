// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

/** Ersetzt im Bildpuffer die AVCC-Längen durch Startcodes, ohne Kopie und ohne neuen Speicher. */
internal class AnnexBConverter {
    var keyframe = false
        private set
    /** Parametersätze, die im Bild selbst steckten. Sie sind dann schon herausgenommen. */
    var sps: ByteArray? = null
        private set
    var pps: ByteArray? = null
        private set

    /** @return die neue Länge oder 0, wenn die Daten kaputt sind. */
    fun convert(data: ByteArray, size: Int): Int {
        keyframe = false
        sps = null
        pps = null
        var end = size
        var position = 0
        while (end - position > LENGTH_BYTES) {
            val length = data.i32(position)
            val start = position + LENGTH_BYTES
            if (length < 0 || length > end - start) return 0
            if (length == 0) { // Die vier Nullen sind in Annex-B erlaubtes Füllmaterial.
                position = start
                continue
            }
            val header = data[start].toInt()
            if (header < 0) return 0 // forbidden_zero_bit
            val next = start + length
            when (header and 0x1F) {
                NAL_SPS, NAL_PPS -> {
                    // Sonst sähe der Decoder die ursprüngliche statt der angepassten SPS.
                    val parameterSet = data.copyOfRange(start, next)
                    if (header and 0x1F == NAL_SPS) sps = parameterSet else pps = parameterSet
                    System.arraycopy(data, next, data, position, end - next)
                    end -= next - position
                }
                else -> {
                    if (header and 0x1F == NAL_IDR) keyframe = true
                    data[position] = 0
                    data[position + 1] = 0
                    data[position + 2] = 0
                    data[position + 3] = 1
                    position = next
                }
            }
        }
        return position
    }

    private companion object {
        const val LENGTH_BYTES = 4
        const val NAL_IDR = 5
        const val NAL_SPS = 7
        const val NAL_PPS = 8
    }
}
