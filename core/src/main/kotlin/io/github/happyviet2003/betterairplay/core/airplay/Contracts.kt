package io.github.happyviet2003.betterairplay.core.airplay

/** Entschlüsselt den FairPlay-verpackten Stream-Schlüssel (native Bibliothek "playfair"). */
fun interface FairPlayKeyDecryptor {
    /** @param keyMessage 164 Bytes aus fp-setup Phase 2, @param wrappedKey 72 Bytes `ekey`. @return 16 Bytes AES-Schlüssel */
    fun decrypt(keyMessage: ByteArray, wrappedKey: ByteArray): ByteArray
}

/** Alles, was der Empfänger über sich selbst wissen muss. Unveränderlich, Änderungen erfordern einen Neustart. */
class ReceiverConfig(
    val name: String,
    /** Zufällige, lokal verwaltete Adresse "02:ab:…", dauerhaft gespeichert. */
    val deviceId: String,
    /** Dauerhafte UUID. */
    val pairingId: String,
    /** 32 Bytes Ed25519-Seed, dauerhaft gespeichert. */
    val identitySeed: ByteArray,
    val width: Int = 1920,
    val height: Int = 1080,
    val maxFps: Int = 60,
    val audioEnabled: Boolean = true,
    val pinRequired: Boolean = false,
    val controlPort: Int = 7000,
    /** Bevorzugte feste Ports (Video-TCP, Event-TCP, Timing-UDP, Audio-UDP, Audio-Control-UDP); belegt = freier Port. */
    val preferredMediaPort: Int = 7001,
)

/** Sender, die sich schon einmal mit PIN gekoppelt haben. Die App speichert sie dauerhaft. */
interface TrustedSenders {
    fun contains(publicKey: ByteArray): Boolean
    fun add(publicKey: ByteArray)
}

enum class AudioCodec { ALAC, AAC_LC, AAC_ELD }

data class AudioFormatInfo(
    val codec: AudioCodec,
    val sampleRate: Int,
    val channels: Int,
    val framesPerPacket: Int,
)

/**
 * Ein vollständiges Bild im Annex-B-Format. [data] stammt aus dem [FramePool] und ist meist größer als [size].
 * Wer den Frame erhält, muss ihn genau einmal mit [release] zurückgeben.
 */
class VideoFrame internal constructor(private val pool: FramePool, @JvmField val data: ByteArray) {
    @JvmField var size: Int = 0
    /** Aufnahmezeit in der Uhr des Senders, Nanosekunden. */
    @JvmField var senderTimeNs: Long = 0
    /** Ankunft des letzten Bytes, [System.nanoTime]. */
    @JvmField var arrivalNs: Long = 0
    @JvmField var keyframe: Boolean = false

    fun release() = pool.recycle(this)
}

/** Wiederverwendete Bildpuffer, damit pro Bild kein neuer Speicher anfällt (sonst ruckelt es durch die Garbage Collection). */
class FramePool(private val maxPooled: Int = 32) {
    private val free = ArrayDeque<VideoFrame>()

    @Synchronized
    fun obtain(minSize: Int): VideoFrame {
        val index = free.indexOfFirst { it.data.size >= minSize }
        if (index >= 0) return free.removeAt(index)
        var capacity = MIN_CAPACITY
        while (capacity < minSize) capacity *= 2
        return VideoFrame(this, ByteArray(capacity))
    }

    @Synchronized
    internal fun recycle(frame: VideoFrame) {
        frame.size = 0
        if (free.size < maxPooled) free.addLast(frame)
    }

    private companion object {
        const val MIN_CAPACITY = 256 * 1024
    }
}

/** Nimmt das Bild an. Aufrufe kommen nacheinander vom Netzwerk-Thread und dürfen ihn nicht blockieren. */
interface VideoSink {
    /** Neue oder geänderte Konfiguration. [sps]/[pps] ohne Startcode, SPS schon für niedrige Latenz angepasst. */
    fun onConfig(sps: ByteArray, pps: ByteArray, width: Int, height: Int)
    /** Übergibt die Verantwortung für [frame]. */
    fun onFrame(frame: VideoFrame)
    fun close()
}

/** Nimmt entschlüsselte Audiopakete in richtiger Reihenfolge an. Darf den Netzwerk-Thread nicht blockieren. */
interface AudioSink {
    fun onPacket(payload: ByteArray, rtpTime: Long)
    /** Zuordnung RTP-Zeit → Senderuhr (aus den Sync-Paketen), dieselbe Uhr wie [VideoFrame.senderTimeNs]. */
    fun onSync(rtpTime: Long, senderTimeNs: Long)
    fun onFlush()
    /** 0.0 (stumm) bis 1.0. */
    fun setVolume(gain: Float)
    fun close()
}

/** Erzeugt pro Stream einen neuen Empfänger. [clock] gehört zur Sitzung und gilt für Bild und Ton. */
interface MediaSinkFactory {
    fun createVideoSink(clock: PlayoutClock): VideoSink
    fun createAudioSink(format: AudioFormatInfo, clock: PlayoutClock): AudioSink
}

/** Rückmeldungen an die App. Kommen von beliebigen Threads. */
interface ReceiverEvents {
    /** Der RTSP-Port ist offen, jetzt darf per mDNS geworben werden. */
    fun onListening(port: Int)
    fun onSessionStarted(senderName: String)
    fun onVideoActive(active: Boolean)
    fun onAudioActive(active: Boolean)
    fun onSessionEnded()
    /** Anzuzeigende PIN oder null zum Ausblenden. */
    fun onPinChanged(pin: String?)
    /** Falsche PIN. Bei [locked] gibt es nach zu vielen Fehlversuchen bis zum Neustart keine neue mehr. */
    fun onPinRejected(locked: Boolean) = Unit
    fun onError(message: String)
}
