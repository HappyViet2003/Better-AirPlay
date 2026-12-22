// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.media

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import java.nio.ByteBuffer

/** SPS und PPS mit Startcode. */
internal class VideoConfig(sps: ByteArray, pps: ByteArray, width: Int, height: Int) {
    val size = VideoSize(width, height)
    val sps = START_CODE + sps
    val pps = START_CODE + pps

    fun sameAs(other: VideoConfig) = sps.contentEquals(other.sps) && pps.contentEquals(other.pps)

    private companion object {
        val START_CODE = byteArrayOf(0, 0, 0, 1)
    }
}

/** Ein Decoder mit einer Einstellungsstufe. Schlägt er fehl, kommt der nächste Eintrag aus [all] dran. */
internal class DecoderSetup private constructor(
    val codecName: String,
    private val level: Level,
    private val supportsLowLatency: Boolean,
    private val supportsAdaptive: Boolean,
    val hardware: Boolean,
) {
    private enum class Level { FAST, STANDARD, PLAIN }

    /** Der Decoder meldet den Modus für niedrige Latenz offiziell, und wir nutzen ihn. */
    val lowLatency get() = supportsLowLatency && level == Level.FAST

    /** Verkraftet einen Auflösungswechsel im laufenden Betrieb. */
    val adaptive get() = supportsAdaptive && level != Level.PLAIN

    override fun toString() = "$codecName/$level"

    fun format(config: VideoConfig, maxInputSize: Int): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, config.size.width, config.size.height).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(config.sps))
            setByteBuffer("csd-1", ByteBuffer.wrap(config.pps))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
            if (adaptive) {
                setInteger(MediaFormat.KEY_MAX_WIDTH, maxOf(config.size.width, MAX_WIDTH))
                setInteger(MediaFormat.KEY_MAX_HEIGHT, maxOf(config.size.height, MAX_HEIGHT))
            }
            if (level == Level.PLAIN) return@apply
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, FRAME_RATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
            if (level != Level.FAST) return@apply
            if (supportsLowLatency) {
                setInteger("low-latency", 1) // MediaFormat.KEY_LOW_LATENCY, erst ab API 30 benannt
            } else {
                VENDOR_LOW_LATENCY_KEYS.forEach { setInteger(it, 1) }
            }
        }

    companion object {
        const val MAX_WIDTH = 1920
        const val MAX_HEIGHT = 1080
        private const val FRAME_RATE = 60

        /** Fremde Schlüssel ignoriert ein Decoder, deshalb braucht es keine Zuordnung nach Hersteller. */
        private val VENDOR_LOW_LATENCY_KEYS = listOf(
            "vdec-lowlatency", // MediaTek und Amlogic auf Fire TV
            "vendor.low-latency.enable", // Amlogic
            "vendor.qti-ext-dec-low-latency.enable", // Qualcomm
            "vendor.qti-ext-dec-picture-order.enable",
            "vendor.rtc-ext-dec-low-latency.enable", // Exynos
        )
        private val SOFTWARE_PREFIXES = listOf("omx.google.", "c2.android.", "c2.google.", "omx.ffmpeg.")

        // Hier erhöht Adaptive Playback die Latenz oder führt zu Abstürzen (Erfahrung aus Moonlight).
        private val BAD_ADAPTIVE_PREFIXES = listOf("omx.mtk.", "omx.intel.")

        /** Alle Versuche von schnell nach sicher, Hardware zuerst. */
        val all: List<DecoderSetup> by lazy {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { info ->
                    !info.isEncoder && !(Build.VERSION.SDK_INT >= 29 && info.isAlias) &&
                        info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
                }
                .map { it to it.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }
                .sortedWith(compareByDescending<Decoder> { isHardware(it.first) }.thenByDescending { hasLowLatency(it.second) })
                .flatMap { (info, capabilities) ->
                    Level.entries.map { level ->
                        DecoderSetup(
                            info.name,
                            level,
                            hasLowLatency(capabilities),
                            capabilities.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_AdaptivePlayback) &&
                                BAD_ADAPTIVE_PREFIXES.none { info.name.startsWith(it, ignoreCase = true) },
                            isHardware(info),
                        )
                    }
                }
        }

        private fun isHardware(info: MediaCodecInfo) =
            if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
            else SOFTWARE_PREFIXES.none { info.name.startsWith(it, ignoreCase = true) }

        private fun hasLowLatency(capabilities: MediaCodecInfo.CodecCapabilities) = Build.VERSION.SDK_INT >= 30 &&
            capabilities.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
    }
}

private typealias Decoder = Pair<MediaCodecInfo, MediaCodecInfo.CodecCapabilities>
