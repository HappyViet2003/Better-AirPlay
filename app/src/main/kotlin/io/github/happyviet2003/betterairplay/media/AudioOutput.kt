package io.github.happyviet2003.betterairplay.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import kotlin.math.abs

/**
 * AudioTrack, der ohne Pause läuft: Fehlt Ton, füllt der Aufrufer mit [writeSilence] auf. So bleibt die Zeitrechnung
 * gültig und Unterläufe im System treten gar nicht erst auf. Nur [abort] und [setVolume] dürfen von fremden Threads kommen.
 */
internal class AudioOutput(val sampleRate: Int, val channels: Int) {
    private val track: AudioTrack
    private val lowWaterFrames: Int
    private var writtenFrames = 0L

    private val timestamp = AudioTimestamp()
    private var hasTimestamp = false
    private var nextPollNs = 0L

    private val silence = ShortArray(sampleRate / 100 * channels)
    private val lastFrame = ShortArray(channels)
    private var gap = false

    init {
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBytes = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        check(minBytes > 0) { "Audioausgabe mit $sampleRate Hz nicht möglich ($minBytes)" }
        val minFrames = minBytes / (channels * 2)
        lowWaterFrames = maxOf(minFrames / 2, sampleRate / 50)
        val capacityFrames = maxOf(minFrames * 2, lowWaterFrames + sampleRate / 10)
        val builder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(mask)
                    .build(),
            )
            .setBufferSizeInBytes(capacityFrames * channels * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
        // Der schnelle Pfad nimmt nur die native Rate, sonst lehnt das System ihn ohnehin ab.
        if (Build.VERSION.SDK_INT >= 26 &&
            sampleRate == AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC)
        ) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        track = builder.build()
        // Android startet die Ausgabe erst mit vollem Puffer.
        do {
            val written = track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
            if (written > 0) writtenFrames += written / channels
        } while (written == silence.size)
        track.play()
    }

    fun setVolume(gain: Float) {
        runCatching { track.setVolume(gain) } // kann mit release() zusammentreffen
    }

    /** Lokale Zeit, zu der das nächste geschriebene Sample zu hören ist. */
    fun nextPlayTimeNs(): Long {
        val now = System.nanoTime()
        if (now >= nextPollNs) {
            hasTimestamp = track.getTimestamp(timestamp) && timestamp.framePosition > 0 && pendingFrames() >= 0 &&
                abs(timestamp.nanoTime - now) < MAX_TIMESTAMP_AGE_NS
            nextPollNs = now + if (hasTimestamp) POLL_NS else POLL_START_NS
        }
        return if (hasTimestamp) {
            timestamp.nanoTime + framesToNs(pendingFrames().toLong())
        } else {
            now + framesToNs(bufferedFrames().toLong())
        }
    }

    /** Kürzeste sichere Zeit vom Schreiben bis zum Hören: Weg durch das System plus Mindestfüllung. */
    fun minLatencyNs(): Long {
        val systemNs = nextPlayTimeNs() - System.nanoTime() - framesToNs(bufferedFrames().toLong())
        return systemNs.coerceAtLeast(0) + framesToNs(lowWaterFrames.toLong())
    }

    /** So lange reicht der Puffer noch, bis Stille nötig wird. */
    fun reserveNs(): Long = framesToNs((bufferedFrames() - lowWaterFrames).toLong()).coerceAtLeast(0)

    /** Blockiert, bis alles im Puffer liegt. Nach einer Lücke schließt der Ton weich an. */
    fun write(pcm: ShortArray, frames: Int) {
        if (frames == 0) return
        if (gap) joinSmoothly(pcm, frames)
        gap = false
        val size = frames * channels
        var offset = 0
        while (offset < size) {
            val written = track.write(pcm, offset, size - offset, AudioTrack.WRITE_BLOCKING)
            check(written > 0) { "AudioTrack nimmt nichts mehr an ($written)" }
            offset += written
        }
        writtenFrames += frames
        pcm.copyInto(lastFrame, 0, size - channels, size)
    }

    fun writeSilence(frames: Long) {
        gap = true
        var remaining = frames
        while (remaining > 0) {
            silence.fill(0)
            val chunk = minOf(remaining, (silence.size / channels).toLong()).toInt()
            write(silence, chunk)
            remaining -= chunk
        }
        gap = true
    }

    /** Vor dem nächsten Block fehlt Ton. */
    fun markGap() {
        gap = true
    }

    /** Bricht ein blockierendes [write] ab. */
    fun abort() {
        runCatching { track.pause() }
    }

    fun release() = track.release()

    fun framesToNs(frames: Long): Long = frames * 1_000_000_000L / sampleRate

    // Beide Zähler laufen als Int über, die Differenz stimmt trotzdem.
    private fun bufferedFrames(): Int = writtenFrames.toInt() - track.playbackHeadPosition

    // Auch der Zeitstempel zählt nur mit 32 Bit und beginnt nach gut einem Tag wieder bei 0.
    private fun pendingFrames(): Int = writtenFrames.toInt() - timestamp.framePosition.toInt()

    /** Überblendet vom letzten Sample, sonst knackt jeder Sprung. */
    private fun joinSmoothly(pcm: ShortArray, frames: Int) {
        val length = minOf(frames, JOIN_FRAMES)
        for (frame in 0 until length) {
            for (channel in 0 until channels) {
                val index = frame * channels + channel
                pcm[index] = ((lastFrame[channel] * (length - frame) + pcm[index] * frame) / length).toShort()
            }
        }
    }

    private companion object {
        const val JOIN_FRAMES = 128
        const val POLL_START_NS = 50_000_000L
        const val POLL_NS = 1_000_000_000L
        const val MAX_TIMESTAMP_AGE_NS = 2_000_000_000L
    }
}
