// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

import io.github.happyviet2003.betterairplay.core.Log
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.pow

/** Was der Sender im ersten SETUP über sich und die Sitzung verrät. */
internal class SenderInfo(val id: String, val name: String, val address: InetAddress, val timingPort: Int)

/**
 * Eine laufende Übertragung mit ihren Schlüsseln, Strömen und Sockets.
 *
 * Unter [lock] ändern sich nur Zustand und Ereignisreihenfolge. Sockets und Threads räumt immer der auf, der den Strom
 * aus dem Zustand genommen hat, damit nichts doppelt gemeldet oder geschlossen wird.
 */
internal class MirrorSession(
    val owner: RtspConnection,
    val sender: SenderInfo,
    private val keys: SessionKeys,
    private val config: ReceiverConfig,
    private val sinks: MediaSinkFactory,
    private val events: EventQueue,
    private val bufferNs: Long,
) {
    private val sockets = MediaSockets(owner.localAddress, config.preferredMediaPort)
    private val clock = PlayoutClock(bufferNs)
    private val eventChannel = EventChannel(sockets.event())
    private val timing: TimingClient = try {
        TimingClient(sockets.timing(), sender.address, sender.timingPort, onReply = ::touch, onRound = ::endIfSilent)
    } catch (e: Exception) {
        eventChannel.close()
        throw e
    }
    val eventPort get() = eventChannel.port
    val timingPort get() = timing.port

    private val lock = Any()
    @Volatile private var video: VideoStream? = null
    private var audio: AudioStream? = null
    private var ended = false
    private val closed = CountDownLatch(1)

    @Volatile private var lastSignOfLifeNs = System.nanoTime()

    /** Zuletzt gesetzte Lautstärke in dB, 0 = voll. */
    @Volatile var volumeDb = 0f
        private set

    val isActive get() = synchronized(lock) { !ended }

    fun start() = synchronized(lock) {
        StreamStats.reset()
        eventChannel.start()
        timing.start()
        events.post { onSessionStarted(sender.name) }
        Log.i("Sitzung beginnt")
    }

    fun touch() {
        lastSignOfLifeNs = System.nanoTime()
    }

    fun silentForMs() = (System.nanoTime() - lastSignOfLifeNs) / 1_000_000

    private fun endIfSilent() {
        if (silentForMs() < SILENCE_LIMIT_MS) return
        end("${SILENCE_LIMIT_MS / 1000} s kein Lebenszeichen")
        owner.close()
    }

    /** @return der TCP-Port, zu dem der Sender das Bild schickt. */
    fun startVideo(streamConnectionId: Long): Int {
        stopVideo()
        val stream = VideoStream(
            sockets.video(), sender.address, keys.videoCipher(streamConnectionId), sinks, clock, ::touch, ::onVideoEnded,
        )
        synchronized(lock) {
            if (!ended) {
                video = stream
                stream.start()
                events.post { onVideoActive(true) }
                return stream.port
            }
        }
        stream.close()
        error("Sitzung schon beendet")
    }

    fun stopVideo() {
        val stream = synchronized(lock) { takeVideo() } ?: return
        stream.close()
        Log.i("Bildstrom beendet")
    }

    private fun onVideoEnded(stream: VideoStream, failure: Exception?) {
        synchronized(lock) { if (video === stream) takeVideo() else return }
        if (failure == null) return
        Log.e("Bildstrom abgebrochen", failure)
        events.post { onError("Das Bild konnte nicht wiedergegeben werden.") }
    }

    private fun takeVideo(): VideoStream? = video?.also {
        video = null
        events.post { onVideoActive(false) }
    }

    fun startAudio(format: AudioFormatInfo, senderControlPort: Int): AudioStream {
        stopAudio()
        val stream = openAudio(format, senderControlPort)
        synchronized(lock) {
            if (!ended) {
                audio = stream
                stream.setVolume(linearGain(volumeDb))
                stream.start()
                events.post { onAudioActive(true) }
                Log.i("Tonstrom $format")
                return stream
            }
        }
        stream.close()
        error("Sitzung schon beendet")
    }

    private fun openAudio(format: AudioFormatInfo, senderControlPort: Int): AudioStream {
        val data = sockets.audio()
        var control: DatagramSocket? = null
        try {
            control = sockets.audioControl()
            return AudioStream(
                data, control, sender.address, senderControlPort, format, keys,
                // Länger zu warten bringt nichts, dann wäre der Ton schon zu spät für seinen Zeitpunkt.
                holdNs = (bufferNs - 30_000_000L).coerceIn(40_000_000L, 250_000_000L),
                sink = sinks.createAudioSink(format, clock),
                onActivity = ::touch,
                // Ohne Bild kennt die Uhr den Versatz sonst nicht.
                onSync = { senderTimeNs -> if (video == null) clock.onArrival(senderTimeNs, System.nanoTime()) },
            )
        } catch (e: Exception) {
            data.close()
            control?.close()
            throw e
        }
    }

    fun stopAudio() {
        val stream = synchronized(lock) { takeAudio() } ?: return
        stream.close()
        Log.i("Tonstrom beendet")
    }

    private fun takeAudio(): AudioStream? = audio?.also {
        audio = null
        events.post { onAudioActive(false) }
    }

    fun flushAudio(nextSequence: Int) {
        synchronized(lock) { audio }?.flush(nextSequence)
    }

    fun setVolume(db: Float) {
        volumeDb = db
        synchronized(lock) { audio }?.setVolume(linearGain(db))
    }

    /** Beendet alles genau einmal. Kehrt erst zurück, wenn aufgeräumt ist, auch wenn ein anderer Thread das übernimmt. */
    fun end(reason: String) {
        var video: VideoStream? = null
        var audio: AudioStream? = null
        val first = synchronized(lock) {
            if (!ended) {
                ended = true
                Log.i("Sitzung endet: $reason")
                video = takeVideo()
                audio = takeAudio()
                events.post { onSessionEnded() }
                true
            } else {
                false
            }
        }
        if (!first) {
            closed.await(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS)
            return
        }
        try {
            timing.close()
            eventChannel.close()
            video?.close()
            audio?.close()
        } finally {
            closed.countDown()
        }
    }

    private companion object {
        const val SILENCE_LIMIT_MS = 30_000L
        const val CLOSE_WAIT_MS = 3_000L

        /** AirPlay schickt −30 bis 0 dB und −144 für stumm. */
        fun linearGain(db: Float): Float = if (db.isNaN() || db <= -100f) 0f else 10f.pow(db / 20f).coerceAtMost(1f)
    }
}
