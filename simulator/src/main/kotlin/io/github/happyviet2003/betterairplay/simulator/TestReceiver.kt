package io.github.happyviet2003.betterairplay.simulator

import io.github.happyviet2003.betterairplay.core.airplay.AirPlayReceiver
import io.github.happyviet2003.betterairplay.core.airplay.AudioCodec
import io.github.happyviet2003.betterairplay.core.airplay.AudioFormatInfo
import io.github.happyviet2003.betterairplay.core.airplay.AudioSink
import io.github.happyviet2003.betterairplay.core.airplay.FairPlayKeyDecryptor
import io.github.happyviet2003.betterairplay.core.airplay.MediaSinkFactory
import io.github.happyviet2003.betterairplay.core.airplay.PlayoutClock
import io.github.happyviet2003.betterairplay.core.airplay.ReceiverConfig
import io.github.happyviet2003.betterairplay.core.airplay.ReceiverEvents
import io.github.happyviet2003.betterairplay.core.airplay.TrustedSenders
import io.github.happyviet2003.betterairplay.core.airplay.VideoFrame
import io.github.happyviet2003.betterairplay.core.airplay.VideoSink
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** Sammelt Abweichungen eines Szenarios. */
class Problems {
    private val list = Collections.synchronizedList(ArrayList<String>())
    private val details = AtomicInteger()

    fun add(text: String) { list += text }

    /** Für einzelne Bilder und Pakete: Nach den ersten Meldungen ist Schluss, sonst verdecken Folgefehler die Ursache. */
    fun detail(text: String) { if (details.incrementAndGet() <= 5) add(text) }

    fun check(condition: Boolean, text: () -> String) { if (!condition) add(text()) }
    fun all(): List<String> = list.toList()
}

/** Was eine Sitzung gesendet hat und wie viel davon unverändert und in der richtigen Reihenfolge ankam. */
class Session(private val problems: Problems) : SenderListener {
    lateinit var clock: SenderClock
    private val frames = ArrayList<SentFrame>()
    private val audio = ArrayList<SentAudio>()

    // Nächstes erwartetes Bild oder Paket. Springt über eine Lücke hinweg, damit nicht alles danach als falsch gilt.
    private var nextFrame = 0
    private var nextAudio = 0

    @Volatile var framesReceived = 0
        private set
    @Volatile var maxTransitNs = 0L
        private set
    @Volatile var audioReceived = 0
        private set
    @Volatile var syncs = 0
        private set
    @Volatile var gain = -1f

    @Synchronized override fun onVideoFrame(frame: SentFrame) { frames += frame }
    @Synchronized override fun onAudioPacket(packet: SentAudio) { audio += packet }

    @Synchronized
    private fun <T> find(list: List<T>, from: Int, matches: (T) -> Boolean) = (from until list.size).firstOrNull { matches(list[it]) }

    fun receiveFrame(frame: VideoFrame, width: Int, height: Int) {
        // Die Festkommazahl im Kopf rundet auf Bruchteile einer Nanosekunde.
        val index = find(frames, nextFrame) { abs(it.timeNs - frame.senderTimeNs) <= 10 }
            ?: return problems.detail("Bild mit Zeitstempel ${frame.senderTimeNs}: doppelt, vertauscht oder nie gesendet (erwartet: Bild $nextFrame)")
        if (index > nextFrame) problems.detail("Bild: ${index - nextFrame} fehlen ab Bild $nextFrame")
        nextFrame = index + 1
        framesReceived++
        val sent = synchronized(this) { frames[index] }
        val transit = frame.arrivalNs - clock.toNanoTime(sent.timeNs)
        maxTransitNs = maxOf(maxTransitNs, transit)
        if (transit !in 0..10_000_000_000) problems.detail("Bild $index: Ankunftszeit unplausibel ($transit ns nach der Aufnahme)")
        if (frame.keyframe != sent.keyframe) problems.detail("Bild $index: keyframe=${frame.keyframe}")
        if (width != sent.media.width || height != sent.media.height) problems.detail("Bild $index: Größe ${width}x$height gemeldet, ${sent.media.width}x${sent.media.height} gesendet")
        if (H264.picturesFromAnnexB(frame.data, frame.size) != H264.picturesFromAvcc(sent.avcc)) problems.detail("Bild $index: Daten verändert")
    }

    fun receiveAudio(payload: ByteArray, rtpTime: Long) {
        val rtp = rtpTime and 0xFFFFFFFFL // Ob der Empfänger den Überlauf ausrechnet, ist ihm überlassen.
        val index = find(audio, nextAudio) { it.rtpTime == rtp }
            ?: return problems.detail("Ton mit RTP-Zeit $rtp: doppelt, vertauscht oder nie gesendet (erwartet: Paket $nextAudio)")
        if (index > nextAudio) problems.detail("Ton: ${index - nextAudio} Pakete fehlen ab Paket $nextAudio")
        nextAudio = index + 1
        audioReceived++
        if (!payload.contentEquals(synchronized(this) { audio[index] }.payload)) problems.detail("Ton: Paket $index verändert")
    }

    fun receiveSync(rtpTime: Long, senderTimeNs: Long) {
        syncs++
        val first = synchronized(this) { audio.firstOrNull() } ?: return // Das erste Sync-Paket kommt vor dem ersten Ton.
        val samples = (rtpTime - first.rtpTime).toInt()
        val expected = first.timeNs + samples * 1_000_000_000L / Media.audio.sampleRate
        if (abs(senderTimeNs - expected) > 1_000_000) problems.detail("Ton-Sync liegt ${(senderTimeNs - expected) / 1_000_000} ms neben der Bilduhr")
    }
}

/** Der echte Empfänger aus :core mit prüfenden Ausgängen statt Decodern. */
class TestReceiver(private val problems: Problems, pinRequired: Boolean = false, private val audioEnabled: Boolean = true) :
    MediaSinkFactory, ReceiverEvents, TrustedSenders, AutoCloseable {

    val port = freePort()
    val pins = LinkedBlockingQueue<String>()
    val sessionsStarted = AtomicInteger()
    val sessionsEnded = AtomicInteger()
    private val openSinks = AtomicInteger()
    private val listening = CountDownLatch(1)
    private val trusted = Collections.synchronizedList(ArrayList<ByteArray>())
    @Volatile private lateinit var session: Session

    private val receiver = AirPlayReceiver(
        ReceiverConfig(
            name = "Selbsttest", deviceId = "02:AB:00:00:00:01", pairingId = "2e388006-13ba-4041-9a67-25dd4a43d536",
            identitySeed = randomBytes(32), pinRequired = pinRequired, audioEnabled = audioEnabled,
            controlPort = port, preferredMediaPort = port + 1,
        ),
        FairPlayKeyDecryptor { message, wrapped ->
            check(message.contentEquals(FairPlayTriple.MESSAGE3) && wrapped.contentEquals(FairPlayTriple.EKEY)) { "FairPlay-Daten verfälscht" }
            FairPlayTriple.AES_KEY.copyOf()
        },
        this, this, this, bufferNs = 100_000_000,
    )

    init {
        receiver.start()
        check(listening.await(5, TimeUnit.SECONDS)) { "Empfänger lauscht nach 5 s noch nicht" }
    }

    /** Lässt einen Sender laufen und prüft danach, ob alles ankam. */
    fun play(options: SenderOptions): Pair<Session, SenderResult> {
        val current = Session(problems).also { session = it }
        val sender = MacSender(options, current)
        current.clock = sender.clock
        val result = sender.run()
        result.errors.forEach { problems.add("Sender: $it") }
        val dropped = options.dropAfterSeconds != null
        waitUntil { openSinks.get() == 0 }

        // Ein harter Abbruch verwirft, was noch in den Puffern steckt.
        val minimum = if (dropped) result.framesSent * 8 / 10 else result.framesSent
        problems.check(result.framesSent > 0) { "Kein Bild gesendet" }
        problems.check(current.framesReceived in minimum..result.framesSent) { "Bild: ${current.framesReceived} von ${result.framesSent} angekommen" }
        problems.check(result.audioRefused == (options.audio && !audioEnabled)) { "Ton-Stream ${if (result.audioRefused) "abgelehnt" else "trotz Einstellung angenommen"}" }
        if (options.audio && !result.audioRefused) {
            val tolerance = if (dropped || options.audioLossPercent > 0) 10 else 0
            problems.check(current.audioReceived >= result.audioPacketsSent - tolerance) { "Ton: ${current.audioReceived} von ${result.audioPacketsSent} angekommen" }
            problems.check(current.syncs > 0) { "Ton: kein Sync weitergereicht" }
        }
        return current to result
    }

    /** Prüft das Ende: Jede begonnene Sitzung wurde gemeldet beendet und jeder Ausgang geschlossen. */
    fun expectSessions(count: Int) {
        waitUntil { sessionsEnded.get() == count && openSinks.get() == 0 }
        problems.check(sessionsStarted.get() == count) { "onSessionStarted ${sessionsStarted.get()}x statt ${count}x" }
        problems.check(sessionsEnded.get() == count) { "onSessionEnded ${sessionsEnded.get()}x statt ${count}x" }
        problems.check(openSinks.get() == 0) { "${openSinks.get()} Ausgänge nicht geschlossen" }
    }

    override fun close() {
        receiver.stop()
        problems.check(runCatching { ServerSocket(port).close() }.isSuccess) { "Port $port ist nach stop() noch belegt" }
    }

    override fun createVideoSink(clock: PlayoutClock): VideoSink = CheckingVideoSink(session)

    override fun createAudioSink(format: AudioFormatInfo, clock: PlayoutClock): AudioSink {
        problems.check(format == AudioFormatInfo(AudioCodec.AAC_ELD, 44100, 2, 480)) { "Tonformat falsch: $format" }
        return CheckingAudioSink(session)
    }

    private class HeldFrame(val frame: VideoFrame, val width: Int, val height: Int)

    private inner class CheckingVideoSink(private val session: Session) : VideoSink {
        private var width = 0
        private var height = 0
        // Bilder bleiben kurz liegen wie bei einem Decoder. So fällt auf, wenn der Empfänger einen Puffer zu früh neu benutzt.
        // Die Größe wird mit abgelegt, denn sie kann sich ändern, bevor das Bild geprüft ist.
        private val held = ArrayDeque<HeldFrame>()

        init { openSinks.incrementAndGet() }

        override fun onConfig(sps: ByteArray, pps: ByteArray, width: Int, height: Int) {
            this.width = width
            this.height = height
            val inSps = runCatching { H264.size(sps) }.getOrElse { return problems.add("SPS unlesbar: $it") }
            problems.check(inSps == width to height) { "SPS sagt $inSps, gemeldet ist ${width}x$height" }
            problems.check(pps.contentEquals(Media.video1080.pps) || pps.contentEquals(Media.video720.pps)) { "PPS verändert" }
        }

        override fun onFrame(frame: VideoFrame) {
            held.addLast(HeldFrame(frame, width, height))
            if (held.size > HELD_FRAMES) verify(held.removeFirst())
        }

        private fun verify(held: HeldFrame) {
            session.receiveFrame(held.frame, held.width, held.height)
            held.frame.release()
        }

        override fun close() {
            held.forEach(::verify)
            held.clear()
            openSinks.decrementAndGet()
        }
    }

    private inner class CheckingAudioSink(private val session: Session) : AudioSink {
        init { openSinks.incrementAndGet() }

        override fun onPacket(payload: ByteArray, rtpTime: Long) = session.receiveAudio(payload, rtpTime)
        override fun onSync(rtpTime: Long, senderTimeNs: Long) = session.receiveSync(rtpTime, senderTimeNs)
        override fun onFlush() = Unit
        override fun setVolume(gain: Float) { session.gain = gain }
        override fun close() { openSinks.decrementAndGet() }
    }

    override fun onListening(port: Int) {
        problems.check(port == this.port) { "onListening meldet Port $port statt ${this.port}" }
        listening.countDown()
    }

    override fun onSessionStarted(senderName: String) {
        problems.check(senderName == "Simulator") { "Sendername \"$senderName\" statt \"Simulator\"" }
        sessionsStarted.incrementAndGet()
    }

    override fun onVideoActive(active: Boolean) = Unit
    override fun onAudioActive(active: Boolean) = Unit
    override fun onSessionEnded() { sessionsEnded.incrementAndGet() }
    override fun onPinChanged(pin: String?) { pin?.let(pins::add) }
    override fun onError(message: String) = problems.add("Empfänger meldet: $message")

    override fun contains(publicKey: ByteArray) = synchronized(trusted) { trusted.any(publicKey::contentEquals) }
    override fun add(publicKey: ByteArray) { trusted += publicKey.copyOf() }

    companion object {
        private const val HELD_FRAMES = 6
        private const val PORTS = 6
        private val nextPort = AtomicInteger(27_000)

        /**
         * Ein eigener Block von Ports je Empfänger, damit die Szenarien gleichzeitig laufen können. Geprüft wird auch
         * 127.0.0.1 allein: Dort gewinnt sonst ein fremdes Programm (etwa ein Emulator) gegen unseren Server auf allen Adressen.
         */
        private fun freePort(): Int = generateSequence { nextPort.getAndAdd(10) }
            .first { first -> (first until first + PORTS).all { isFree(it, "0.0.0.0") && isFree(it, "127.0.0.1") } }

        private fun isFree(port: Int, address: String) =
            runCatching { ServerSocket(port, 1, InetAddress.getByName(address)).close() }.isSuccess

        fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
            val end = System.nanoTime() + timeoutMs * 1_000_000
            while (!condition() && System.nanoTime() < end) Thread.sleep(10)
        }
    }
}
