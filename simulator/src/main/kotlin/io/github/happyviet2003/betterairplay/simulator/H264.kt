package io.github.happyviet2003.betterairplay.simulator

import java.nio.ByteBuffer

/** Kleiner, unabhängiger H.264-Leser für den Selbsttest. */
internal object H264 {
    /** Bilddaten ohne Beiwerk wie SPS, PPS, SEI oder Trenner: Das darf der Empfänger ergänzen oder weglassen. */
    private fun isPicture(nal: ByteBuffer) = nal.get(nal.position()).toInt() and 0x1F in 1..5

    fun picturesFromAvcc(data: ByteArray): List<ByteBuffer> {
        val nals = mutableListOf<ByteBuffer>()
        var at = 0
        while (at < data.size) {
            val size = ByteBuffer.wrap(data).getInt(at)
            nals += ByteBuffer.wrap(data, at + 4, size)
            at += 4 + size
        }
        return nals.filter(::isPicture)
    }

    /** Trennt an den Startcodes 00 00 01. Eine NAL-Einheit endet nie auf 0, die Nullen davor gehören also zum Startcode. */
    fun picturesFromAnnexB(data: ByteArray, size: Int): List<ByteBuffer> {
        val starts = mutableListOf<Int>()
        var i = 2
        while (i < size) {
            // Nur Bytes bis 1 können zu einem Startcode gehören, alles andere erlaubt einen Sprung um drei.
            if (data[i] > 1 || data[i] < 0) i += 3
            else {
                if (data[i].toInt() == 1 && data[i - 1].toInt() == 0 && data[i - 2].toInt() == 0) starts += i + 1
                i++
            }
        }
        return starts.mapIndexed { index, start ->
            var end = if (index + 1 < starts.size) starts[index + 1] - 3 else size
            while (end > start && data[end - 1].toInt() == 0) end--
            ByteBuffer.wrap(data, start, end - start)
        }.filter { it.hasRemaining() && isPicture(it) }
    }

    /** Liest Breite und Höhe aus einer SPS (High-Profil oder niedriger). */
    fun size(sps: ByteArray): Pair<Int, Int> {
        // Schutzbytes entfernen: 00 00 03 steht für 00 00.
        val raw = sps.filterIndexed { i, byte -> !(byte.toInt() == 3 && i >= 2 && sps[i - 1].toInt() == 0 && sps[i - 2].toInt() == 0) }
        var bit = 32 // NAL-Kopf, Profil, Merkmale, Level
        fun bits(count: Int): Int {
            var value = 0
            repeat(count) { value = value shl 1 or (raw[bit / 8].toInt() shr (7 - bit % 8) and 1); bit++ }
            return value
        }
        fun ue(): Int {
            var zeros = 0
            while (bits(1) == 0) zeros++
            return (1 shl zeros) - 1 + bits(zeros)
        }
        ue() // Nummer der SPS
        if (raw[1].toInt() == 100) {
            check(ue() == 1) { "SPS: nur 4:2:0 erwartet" }
            ue(); ue(); bits(1)
            check(bits(1) == 0) { "SPS: keine Skalierungsmatrix erwartet" }
        }
        ue() // Bits der Bildnummer
        when (ue()) {
            0 -> ue()
            1 -> error("SPS: Zählweise 1 nicht erwartet")
        }
        ue(); bits(1) // Referenzbilder, Lücken erlaubt
        val width = (ue() + 1) * 16
        val rows = ue() + 1
        val frameOnly = bits(1)
        if (frameOnly == 0) bits(1)
        bits(1)
        val crop = if (bits(1) == 1) List(4) { ue() } else listOf(0, 0, 0, 0)
        return width - 2 * (crop[0] + crop[1]) to rows * 16 * (2 - frameOnly) - 2 * (2 - frameOnly) * (crop[2] + crop[3])
    }
}
