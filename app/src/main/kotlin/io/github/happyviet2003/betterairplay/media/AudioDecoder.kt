// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import io.github.happyviet2003.betterairplay.core.airplay.AudioCodec
import io.github.happyviet2003.betterairplay.core.airplay.AudioFormatInfo
import java.nio.ByteBuffer
import kotlin.math.roundToLong

/** Ein Block PCM mit 16 Bit. [pcm] gehört dem Decoder und gilt nur während des Aufrufs. */
internal fun interface PcmReceiver {
    fun onPcm(pcm: ShortArray, frames: Int, sampleRate: Int, channels: Int, position: Long)
}

/** Nur von einem Thread benutzen. Positionen zählen Samples je Kanal in der RTP-Zeit des Senders. */
internal interface AudioDecoder : AutoCloseable {
    fun decode(packet: ByteArray, position: Long, receiver: PcmReceiver)
    fun flush()

    companion object {
        const val MAX_PACKET_BYTES = 16 * 1024

        fun create(format: AudioFormatInfo): AudioDecoder =
            if (format.codec == AudioCodec.ALAC) AlacDecoder(format) else AacDecoder(format)
    }
}

private class AlacDecoder(private val format: AudioFormatInfo) : AudioDecoder {
    private val native = NativeAlac(format.sampleRate, format.channels, format.framesPerPacket)
    private val pcm = ShortArray(format.framesPerPacket * format.channels)

    override fun decode(packet: ByteArray, position: Long, receiver: PcmReceiver) {
        val frames = native.decode(packet, pcm)
        if (frames > 0) receiver.onPcm(pcm, frames, format.sampleRate, format.channels, position)
    }

    override fun flush() = Unit

    override fun close() = native.close()
}

private class AacDecoder(private val format: AudioFormatInfo) : AudioDecoder {
    private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val info = MediaCodec.BufferInfo()
    private var sampleRate = format.sampleRate
    private var channels = format.channels
    private var pcm = ShortArray(0)

    init {
        val isEld = format.codec == AudioCodec.AAC_ELD
        val mediaFormat =
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, format.sampleRate, format.channels).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    if (isEld) MediaCodecInfo.CodecProfileLevel.AACObjectELD else MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                )
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AudioDecoder.MAX_PACKET_BYTES)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setByteBuffer("csd-0", ByteBuffer.wrap(aacConfig(format)))
            }
        try {
            codec.configure(mediaFormat, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    override fun decode(packet: ByteArray, position: Long, receiver: PcmReceiver) {
        val input = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (input >= 0) {
            checkNotNull(codec.getInputBuffer(input)).apply { clear(); put(packet) }
            codec.queueInputBuffer(input, 0, packet.size, position * 1_000_000 / format.sampleRate, 0)
        }
        // Der Decoder braucht deutlich unter einer Millisekunde, das kurze Warten spart ein Paket Verzögerung.
        var timeoutUs = OUTPUT_TIMEOUT_US
        while (true) {
            val output = codec.dequeueOutputBuffer(info, timeoutUs)
            if (output == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                sampleRate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            }
            if (output < 0) continue
            val samples = info.size / 2
            if (samples > 0) {
                if (pcm.size < samples) pcm = ShortArray(samples)
                val buffer = checkNotNull(codec.getOutputBuffer(output))
                buffer.position(info.offset)
                buffer.asShortBuffer().get(pcm, 0, samples)
            }
            codec.releaseOutputBuffer(output, false)
            if (samples > 0) {
                val outputPosition = (info.presentationTimeUs * format.sampleRate / 1e6).roundToLong()
                receiver.onPcm(pcm, samples / channels, sampleRate, channels, outputPosition)
            }
            timeoutUs = 0
        }
    }

    override fun flush() = codec.flush()

    override fun close() {
        runCatching { codec.stop() }
        codec.release()
    }

    private companion object {
        const val INPUT_TIMEOUT_US = 20_000L
        const val OUTPUT_TIMEOUT_US = 5_000L
    }
}

private val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)

/** AudioSpecificConfig nach ISO 14496-3. */
internal fun aacConfig(format: AudioFormatInfo): ByteArray {
    val rateIndex = SAMPLE_RATES.indexOf(format.sampleRate)
    require(rateIndex >= 0) { "AAC mit ${format.sampleRate} Hz nicht unterstützt" }
    if (format.codec == AudioCodec.AAC_LC) {
        val bits = (2 shl 11) or (rateIndex shl 7) or (format.channels shl 3)
        return byteArrayOf((bits shr 8).toByte(), bits.toByte())
    }
    // Objekttyp 39 = Escape 31 (5 Bit) + 7 (6 Bit), Rate (4), Kanäle (4), 480er Blöcke (1), der Rest ist 0.
    val shortFrames = if (format.framesPerPacket == 512) 0 else 1
    val bits = (31 shl 27) or (7 shl 21) or (rateIndex shl 17) or (format.channels shl 13) or (shortFrames shl 12)
    return ByteBuffer.allocate(4).putInt(bits).array()
}
