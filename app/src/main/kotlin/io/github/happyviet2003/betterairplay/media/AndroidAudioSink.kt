package io.github.happyviet2003.betterairplay.media

import android.media.AudioManager
import android.os.Process
import io.github.happyviet2003.betterairplay.core.Log
import io.github.happyviet2003.betterairplay.core.airplay.AudioFormatInfo
import io.github.happyviet2003.betterairplay.core.airplay.AudioSink
import io.github.happyviet2003.betterairplay.core.airplay.PlayoutClock
import io.github.happyviet2003.betterairplay.core.airplay.StreamStats
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Spielt den Ton passend zum Bild. Jeder dekodierte Block hat eine Zielzeit, [AudioOutput] sagt, wann er tatsächlich
 * zu hören wäre. Kleine Abweichungen gleicht eine unhörbar veränderte Geschwindigkeit aus, große ein Sprung.
 */
internal class AndroidAudioSink(
    private val format: AudioFormatInfo,
    private val clock: PlayoutClock,
    private val audioManager: AudioManager,
) : AudioSink {
    /** Ohne [payload] ein Zeichen, dass davor verworfen wurde. */
    private class Packet(val payload: ByteArray?, val rtpTime: Long, val arrivalNs: Long)
    private class Anchor(val rtpTime: Long, val senderTimeNs: Long)

    private val queue = LinkedBlockingDeque<Packet>(MAX_QUEUED_SECONDS * format.sampleRate / format.framesPerPacket.coerceIn(64, 4096))
    @Volatile private var running = true
    @Volatile private var anchor: Anchor? = null
    private val volumeLock = Any()
    @Volatile private var volume = 1f
    @Volatile private var output: AudioOutput? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { }

    // Ab hier alles nur auf dem Audio-Thread.
    /** Lief der Decoder schon einmal, kann das Gerät das Format. */
    private var decoderWorked = false
    /** Laufzeit der Tonpakete, für die früheste erreichbare Zeit und für Ströme ohne Sync-Pakete. */
    private val arrivalClock = PlayoutClock(0)
    /** Reserve gegen schwankende Laufzeiten, wächst nach Aussetzern und schrumpft langsam wieder. */
    private var extraLatencyNs = MIN_EXTRA_NS
    private var minLatencyNs = 0L
    private var retryAtNs = System.nanoTime()
    private var lastRtpTime = 0L
    private var nextPosition = 0L
    private var aligned = false
    private var starved = false
    private var correcting = false
    private var lateNs = 0L
    private var droppedNs = 0L
    /** Anzeigezeit des Bildes, das zum aktuellen Block gehört. */
    private var videoTargetNs: Long? = null
    private var audioLagNs = 0L
    private var addedBufferNs = 0L
    private var stretched = ShortArray(0)

    private val thread = thread(name = "Audio") {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        // Sonst läuft die Musik einer anderen App unter dem Ton des Macs weiter. AudioFocusRequest gibt es erst ab API 26.
        @Suppress("DEPRECATION")
        audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        while (running) {
            try {
                playUntilStopped()
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                if (!running) break
                Log.w("Tonausgabe startet neu", e)
                retryAtNs = System.nanoTime() + SECOND
            }
        }
        @Suppress("DEPRECATION")
        audioManager.abandonAudioFocus(focusListener)
        // Die Uhr gehört zur Sitzung und überlebt diesen Tonstrom.
        clock.addBuffer(-addedBufferNs)
    }

    // ---- Netzwerk-Thread ----

    override fun onPacket(payload: ByteArray, rtpTime: Long) {
        if (payload.isNotEmpty() && payload.size <= AudioDecoder.MAX_PACKET_BYTES) {
            enqueue(Packet(payload, rtpTime, System.nanoTime()))
        }
    }

    private fun enqueue(packet: Packet) {
        while (running && !queue.offerLast(packet)) queue.pollFirst()
    }

    override fun onSync(rtpTime: Long, senderTimeNs: Long) {
        anchor = Anchor(rtpTime, senderTimeNs)
    }

    override fun onFlush() {
        anchor = null
        queue.clear()
        enqueue(Packet(null, 0, 0))
    }

    override fun setVolume(gain: Float) {
        synchronized(volumeLock) {
            volume = gain
            output?.setVolume(gain)
        }
    }

    override fun close() {
        running = false
        thread.interrupt()
        output?.abort()
        thread.join(MAX_CLOSE_MS)
    }

    // ---- Audio-Thread ----

    private fun playUntilStopped() {
        // Nach einem Fehler kurz warten, sonst dreht die Schleife bei fehlender Audioausgabe leer.
        TimeUnit.NANOSECONDS.sleep(retryAtNs - System.nanoTime())
        val decoder = try {
            AudioDecoder.create(format)
        } catch (e: Exception) { // Manche Geräte haben keinen Decoder für AAC-ELD, das Bild läuft trotzdem weiter.
            if (decoderWorked) throw e // Nur der Mediendienst ist gerade weg, gleich noch einmal versuchen.
            Log.e("Kein Ton: Gerät kann $format nicht dekodieren", e)
            running = false
            return
        }
        decoderWorked = true
        decoder.use {
            try {
                openOutput(format.sampleRate, format.channels)
                resetTiming()
                queue.clear()
                while (running) step(decoder)
            } finally {
                output?.release()
                output = null
            }
        }
    }

    private fun step(decoder: AudioDecoder) {
        val out = checkNotNull(output)
        val packet = queue.poll(out.reserveNs() + MS, TimeUnit.NANOSECONDS)
        when {
            packet == null -> {
                out.writeSilence(out.sampleRate / 100L)
                starved = starved || aligned
                aligned = false
            }
            packet.payload == null -> {
                decoder.flush()
                resetTiming()
            }
            else -> {
                // Nach einem großen Sprung stimmt keine gemessene Laufzeit mehr.
                if (abs(packet.rtpTime - lastRtpTime) > format.sampleRate) resetTiming()
                lastRtpTime = packet.rtpTime
                arrivalClock.onArrival(toNs(packet.rtpTime), packet.arrivalNs)
                decoder.decode(packet.payload, packet.rtpTime, ::play)
            }
        }
    }

    private fun resetTiming() {
        arrivalClock.reset()
        aligned = false
    }

    private fun play(pcm: ShortArray, frames: Int, sampleRate: Int, channels: Int, position: Long) {
        val out = openOutput(sampleRate, channels)
        val durationNs = out.framesToNs(frames.toLong())
        // Verlorene Pakete: neu ausrichten, das füllt die Lücke genau.
        if (abs(position - nextPosition) > 2) aligned = false
        nextPosition = position + durationNs * format.sampleRate / SECOND

        minLatencyNs += (out.minLatencyNs() - minLatencyNs) / if (minLatencyNs == 0L) 1 else 50
        val late = out.nextPlayTimeNs() - targetNs(position)
        lateNs += (late - lateNs) / 10
        if (abs(lateNs) > MAX_SOFT_NS) aligned = false
        if (!aligned) {
            if (late > durationNs / 2 && droppedNs < MAX_DROP_NS) {
                // Der Puffer war zu knapp für dieses WLAN.
                if (starved) extraLatencyNs = minOf(extraLatencyNs + 10 * MS, MAX_EXTRA_NS)
                starved = false
                // Ein Rückstau schrumpft durch Weglassen von selbst, nur frisch eingetroffene Pakete zählen.
                if (queue.isEmpty()) droppedNs += durationNs
                lateNs = late
                out.markGap()
                return
            }
            // Weglassen holt nicht auf, also ist die Zielzeit auf diesem Gerät nicht erreichbar.
            if (late > durationNs / 2) extraLatencyNs += late
            if (late < 0) out.writeSilence(-late * out.sampleRate / SECOND)
            aligned = true
            starved = false
            correcting = false
            droppedNs = 0
            lateNs = 0
        }

        extraLatencyNs = maxOf(extraLatencyNs - durationNs / 5000, MIN_EXTRA_NS)
        videoTargetNs?.let {
            val offsetMs = (out.nextPlayTimeNs() - it) / 1e6f
            StreamStats.audioOffsetMs += (offsetMs - StreamStats.audioOffsetMs) * 0.05f
        }

        if (abs(lateNs) > MAX_IGNORED_NS) correcting = true else if (abs(lateNs) < 5 * MS) correcting = false
        if (!correcting) return out.write(pcm, frames)
        val change = maxOf(1, frames / 150)
        val newFrames = if (lateNs > 0) frames - change else frames + change
        if (stretched.size < newFrames * channels) stretched = ShortArray(newFrames * channels)
        stretch(pcm, frames, stretched, newFrames, channels)
        out.write(stretched, newFrames)
    }

    /** Lokale Zeit, zu der [position] zu hören sein soll. */
    private fun targetNs(position: Long): Long {
        val arrivalNs = checkNotNull(arrivalClock.localTimeNs(toNs(position)))
        val reachableNs = arrivalNs + minLatencyNs + extraLatencyNs
        videoTargetNs = anchor?.let {
            clock.localTimeNs(it.senderTimeNs + toNs(position - it.rtpTime))
        }?.takeIf { abs(it - reachableNs) < MAX_SYNC_DISTANCE_NS }
        videoTargetNs?.let { waitForAudio(reachableNs - it) }
        // Ohne brauchbare Sync-Pakete gilt derselbe Puffer wie für das Bild.
        return maxOf(reachableNs, videoTargetNs ?: (arrivalNs + clock.bufferNs))
    }

    /**
     * Schafft das Gerät den Ton nicht so schnell wie das Bild, wartet das Bild etwas mit, sonst passen die Lippen nicht.
     * Bis 60 ms fällt später Ton nicht auf. Im Modus "Direkt" bleibt das Bild so schnell wie möglich.
     */
    private fun waitForAudio(lagNs: Long) {
        audioLagNs += (lagNs - audioLagNs) / 100
        if (audioLagNs < 60 * MS || clock.bufferNs == 0L || addedBufferNs >= MAX_ADDED_BUFFER_NS) return
        val addNs = minOf(30 * MS, MAX_ADDED_BUFFER_NS - addedBufferNs)
        clock.addBuffer(addNs)
        addedBufferNs += addNs
        audioLagNs = 0
        Log.i("Ton braucht länger, Bildpuffer jetzt ${clock.bufferNs / MS} ms")
    }

    private fun openOutput(sampleRate: Int, channels: Int): AudioOutput {
        output?.let {
            if (it.sampleRate == sampleRate && it.channels == channels) return it
            it.release()
        }
        return AudioOutput(sampleRate, channels).also {
            // Zusammen, sonst geht eine Änderung zwischen Lesen und Setzen verloren.
            synchronized(volumeLock) {
                it.setVolume(volume)
                output = it
            }
            Log.i("Tonausgabe ${format.codec}, $sampleRate Hz, $channels Kanäle")
        }
    }

    /** In zwei Schritten, weil RTP-Zeiten bei 32 Bit beginnen können und das Produkt sonst nach Stunden überläuft. */
    private fun toNs(position: Long): Long =
        position / format.sampleRate * SECOND + position % format.sampleRate * SECOND / format.sampleRate

    private companion object {
        const val MS = 1_000_000L
        const val SECOND = 1_000_000_000L
        const val MAX_QUEUED_SECONDS = 4
        const val MAX_CLOSE_MS = 500L

        /** Bis hierhin fällt niemandem etwas auf. */
        const val MAX_IGNORED_NS = 30 * MS
        /** Darüber dauert das sanfte Angleichen zu lange. */
        const val MAX_SOFT_NS = 100 * MS
        const val MIN_EXTRA_NS = 20 * MS
        const val MAX_EXTRA_NS = 150 * MS
        const val MAX_DROP_NS = 500 * MS
        const val MAX_ADDED_BUFFER_NS = 90 * MS
        const val MAX_SYNC_DISTANCE_NS = 3 * SECOND
    }
}

/** Streckt oder staucht einen Block um wenige Samples (lineare Interpolation), bei 0,6 % unhörbar. */
internal fun stretch(input: ShortArray, frames: Int, output: ShortArray, newFrames: Int, channels: Int) {
    for (frame in 0 until newFrames) {
        val exact = frame.toLong() * frames
        val index = (exact / newFrames).toInt()
        val weight = (exact % newFrames).toInt()
        val next = minOf(index + 1, frames - 1)
        for (channel in 0 until channels) {
            val a = input[index * channels + channel]
            val b = input[next * channels + channel]
            output[frame * channels + channel] = (a + (b - a) * weight / newFrames).toShort()
        }
    }
}
