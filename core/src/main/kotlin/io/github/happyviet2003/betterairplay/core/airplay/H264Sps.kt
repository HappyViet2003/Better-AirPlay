// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

import io.github.happyviet2003.betterairplay.core.Log

/**
 * Bildgröße einer H.264-SPS und eine Fassung für niedrige Latenz: Ohne `bitstream_restriction` in der VUI rechnen viele
 * Decoder (etwa MediaTek im Fire TV) mit umsortierten Bildern und halten mehrere zurück. macOS sendet nie B-Bilder.
 */
internal class H264Sps private constructor(val width: Int, val height: Int, val lowLatency: ByteArray) {
    companion object {
        /** @param sps NAL ohne Startcode. Null, wenn sie nicht lesbar ist. */
        fun parse(sps: ByteArray): H264Sps? = try {
            val layout = SpsLayout.read(sps)
            H264Sps(layout.width, layout.height, rewrite(sps, layout))
        } catch (e: RuntimeException) {
            Log.w("SPS nicht lesbar: ${e.message}")
            null
        }

        private fun rewrite(sps: ByteArray, layout: SpsLayout): ByteArray = try {
            val source = BitReader(unescape(sps))
            val target = BitWriter()
            repeat(layout.keepBits) { target.bit(source.bit()) }
            layout.missing.write(target)
            target.ue(0) // max_num_reorder_frames
            target.ue(layout.maxRefFrames) // max_dec_frame_buffering
            target.bit(1)
            val result = byteArrayOf(sps[0]) + escape(target.toByteArray())

            val check = SpsLayout.read(result)
            check(check.width == layout.width && check.height == layout.height && check.missing == Missing.NOTHING)
            result
        } catch (e: RuntimeException) {
            Log.w("SPS bleibt unverändert: ${e.message}")
            sps
        }
    }
}

/** Was bis zu `max_num_reorder_frames` noch fehlt und ergänzt werden muss. */
private enum class Missing {
    NOTHING, RESTRICTION, VUI;

    fun write(target: BitWriter) {
        if (this == NOTHING) return
        if (this == VUI) {
            target.bit(1) // vui_parameters_present_flag
            repeat(8) { target.bit(0) } // alle übrigen Angaben fehlen
        }
        target.bit(1) // bitstream_restriction_flag
        // Die Vorgaben, die laut Norm auch ohne diese Angaben gelten.
        target.bit(1) // motion_vectors_over_pic_boundaries_flag
        target.ue(2) // max_bytes_per_pic_denom
        target.ue(1) // max_bits_per_mb_denom
        target.ue(16) // log2_max_mv_length_horizontal
        target.ue(16) // log2_max_mv_length_vertical
    }
}

/** @property keepBits so viele Bits der ursprünglichen SPS (ohne NAL-Kopf) bleiben beim Umschreiben stehen. */
private class SpsLayout(val width: Int, val height: Int, val maxRefFrames: Int, val keepBits: Int, val missing: Missing) {
    companion object {
        private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)
        private const val MAX_SPS_BYTES = 4096

        fun read(sps: ByteArray): SpsLayout {
            require(sps.size in 4..MAX_SPS_BYTES && sps[0].toInt() and 0x1F == 7) { "keine SPS" }
            val bits = BitReader(unescape(sps))
            val profile = bits.bits(8)
            bits.bits(16) // Constraint-Flags, Level
            bits.ue() // seq_parameter_set_id
            var chromaFormat = 1
            var separatePlanes = false
            if (profile in HIGH_PROFILES) {
                chromaFormat = bits.ue(max = 3)
                if (chromaFormat == 3) separatePlanes = bits.flag()
                bits.ue() // bit_depth_luma_minus8
                bits.ue() // bit_depth_chroma_minus8
                bits.flag() // qpprime_y_zero_transform_bypass_flag
                if (bits.flag()) repeat(if (chromaFormat == 3) 12 else 8) { index ->
                    if (bits.flag()) skipScalingList(bits, if (index < 6) 16 else 64)
                }
            }
            bits.ue() // log2_max_frame_num_minus4
            when (bits.ue(max = 2)) {
                0 -> bits.ue() // log2_max_pic_order_cnt_lsb_minus4
                1 -> {
                    bits.flag() // delta_pic_order_always_zero_flag
                    bits.ue() // offset_for_non_ref_pic
                    bits.ue() // offset_for_top_to_bottom_field
                    repeat(bits.ue(max = 255)) { bits.ue() }
                }
            }
            val maxRefFrames = bits.ue(max = 16)
            bits.flag() // gaps_in_frame_num_value_allowed_flag
            val widthInMbs = bits.ue(max = 1023) + 1
            val heightInMapUnits = bits.ue(max = 1023) + 1
            val frameHeightFactor = if (bits.flag()) 1 else 2 // frame_mbs_only_flag
            if (frameHeightFactor == 2) bits.flag() // mb_adaptive_frame_field_flag
            bits.flag() // direct_8x8_inference_flag

            var width = widthInMbs * 16
            var height = heightInMapUnits * 16 * frameHeightFactor
            if (bits.flag()) { // frame_cropping_flag
                val subsampled = !separatePlanes && chromaFormat in 1..2
                val unitX = if (subsampled) 2 else 1
                val unitY = (if (!separatePlanes && chromaFormat == 1) 2 else 1) * frameHeightFactor
                width -= (bits.ue(MAX_CROP) + bits.ue(MAX_CROP)) * unitX
                height -= (bits.ue(MAX_CROP) + bits.ue(MAX_CROP)) * unitY
            }
            require(width >= 16 && height >= 16) { "unmögliche Bildgröße ${width}x$height" }

            val vuiFlagAt = bits.position
            if (!bits.flag()) return SpsLayout(width, height, maxRefFrames, vuiFlagAt, Missing.VUI)
            skipVuiUpToRestriction(bits)
            val restrictionFlagAt = bits.position
            if (!bits.flag()) return SpsLayout(width, height, maxRefFrames, restrictionFlagAt, Missing.RESTRICTION)
            bits.flag() // motion_vectors_over_pic_boundaries_flag
            repeat(4) { bits.ue() } // max_bytes_per_pic_denom bis log2_max_mv_length_vertical
            val reorderAt = bits.position
            bits.ue()
            bits.ue()
            return SpsLayout(width, height, maxRefFrames, reorderAt, Missing.NOTHING)
        }

        private const val MAX_CROP = 16_384

        private fun skipVuiUpToRestriction(bits: BitReader) {
            if (bits.flag() && bits.bits(8) == 255) bits.bits(32) // aspect_ratio
            if (bits.flag()) bits.flag() // overscan
            if (bits.flag()) { // video_signal_type
                bits.bits(4)
                if (bits.flag()) bits.bits(24) // Farbbeschreibung
            }
            if (bits.flag()) repeat(2) { bits.ue() } // chroma_loc_info
            if (bits.flag()) { // timing_info
                bits.bits(32)
                bits.bits(32)
                bits.flag()
            }
            val nalHrd = bits.flag()
            if (nalHrd) skipHrd(bits)
            val vclHrd = bits.flag()
            if (vclHrd) skipHrd(bits)
            if (nalHrd || vclHrd) bits.flag() // low_delay_hrd_flag
            bits.flag() // pic_struct_present_flag
        }

        private fun skipHrd(bits: BitReader) {
            val count = bits.ue(max = 31) + 1
            bits.bits(8)
            repeat(count) {
                bits.ue()
                bits.ue()
                bits.flag()
            }
            bits.bits(20)
        }

        private fun skipScalingList(bits: BitReader, size: Int) {
            var last = 8
            var next = 8
            repeat(size) {
                if (next != 0) next = (last + bits.se() + 256) and 0xFF
                if (next != 0) last = next
            }
        }
    }
}

/** Entfernt NAL-Kopf und Emulation-Prevention-Bytes (00 00 03 → 00 00). */
private fun unescape(nal: ByteArray): ByteArray {
    val result = ByteArray(nal.size)
    var size = 0
    var zeros = 0
    for (i in 1 until nal.size) {
        val byte = nal[i].toInt()
        if (zeros >= 2 && byte == 3) {
            zeros = 0
            continue
        }
        zeros = if (byte == 0) zeros + 1 else 0
        result[size++] = nal[i]
    }
    return result.copyOf(size)
}

private fun escape(rbsp: ByteArray): ByteArray {
    val result = ByteArray(rbsp.size * 3 / 2 + 1)
    var size = 0
    var zeros = 0
    for (byte in rbsp) {
        if (zeros >= 2 && byte in 0..3) {
            result[size++] = 3
            zeros = 0
        }
        zeros = if (byte.toInt() == 0) zeros + 1 else 0
        result[size++] = byte
    }
    return result.copyOf(size)
}

private class BitReader(private val data: ByteArray) {
    var position = 0
        private set

    fun bit(): Int {
        require(position < data.size * 8) { "SPS zu kurz" }
        val bit = (data[position ushr 3].toInt() ushr (7 - (position and 7))) and 1
        position++
        return bit
    }

    fun flag() = bit() == 1

    /** Bis 32 Bits, bei genau 32 kann das Ergebnis negativ sein. */
    fun bits(count: Int): Int {
        var value = 0
        repeat(count) { value = (value shl 1) or bit() }
        return value
    }

    fun ue(max: Int = Int.MAX_VALUE): Int {
        var zeros = 0
        while (bit() == 0) require(++zeros <= 32) { "ungültiger Exp-Golomb-Code" }
        var value = 1L
        repeat(zeros) { value = (value shl 1) or bit().toLong() }
        // Raten im HRD-Teil dürfen 32 Bit füllen, dort zählt der Wert nicht.
        if (max == Int.MAX_VALUE) return (value - 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        require(value - 1 <= max) { "Wert ${value - 1} über $max" }
        return (value - 1).toInt()
    }

    fun se(): Int {
        val code = ue(max = 1 shl 16)
        return if (code and 1 == 1) (code + 1) / 2 else -code / 2
    }
}

private class BitWriter {
    private val out = java.io.ByteArrayOutputStream()
    private var current = 0
    private var filled = 0

    fun bit(bit: Int) {
        current = (current shl 1) or bit
        if (++filled == 8) {
            out.write(current)
            current = 0
            filled = 0
        }
    }

    fun ue(value: Int) {
        val code = value + 1
        val length = 32 - code.countLeadingZeroBits()
        repeat(length - 1) { bit(0) }
        for (i in length - 1 downTo 0) bit((code ushr i) and 1)
    }

    fun toByteArray(): ByteArray {
        while (filled != 0) bit(0)
        return out.toByteArray()
    }
}
