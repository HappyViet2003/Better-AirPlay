package io.github.happyviet2003.betterairplay.simulator

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.random.Random

class SenderOptions(
    val host: String = "127.0.0.1",
    val port: Int = 7000,
    /** Wird auf jeden vom Empfänger gemeldeten Port addiert, für Weiterleitungen in den Emulator. */
    val portOffset: Int = 0,
    val seconds: Double = 10.0,
    val audio: Boolean = true,
    /** Andere Werte als 60 spielen dieselben Bilder langsamer oder schneller ab, Blitz und Piep passen dann nicht zusammen. */
    val fps: Int = 60,
    val jitterMs: Int = 0,
    val audioLossPercent: Int = 0,
    /** Wird erst gefragt, wenn der Empfänger seine PIN schon anzeigt. */
    val pin: () -> String = { error("Der Empfänger verlangt eine PIN") },
    /** Nach einem und zwei Dritteln der Zeit auf 720p und zurück. */
    val resolutionSwitch: Boolean = false,
    /** Bricht nach dieser Zeit alles ohne TEARDOWN ab. */
    val dropAfterSeconds: Double? = null,
    /** Sendet ab dieser Zeit weder Bild noch Ton, nur noch feedback. */
    val idleAfterSeconds: Double? = null,
    /** Das Bild steht unterwegs einmal so lange still, der Ton läuft weiter. Ganze Sekunden, damit Blitz und Piep passen. */
    val pauseSeconds: Int = 0,
    /** Trennt zur Hälfte nur den Bild-Socket und verbindet ihn neu. */
    val mirrorReconnect: Boolean = false,
    val volumeDb: Double = 0.0,
    val identity: SenderIdentity = SenderIdentity(),
    val streamConnectionId: Long = Random.nextLong(),
    /** Wie macOS. Ohne liegt die Zeit der Ton-Sync-Pakete direkt in der Uhr der Bildstempel. */
    val syncWithNtpEpoch: Boolean = true,
)

class SentFrame(val timeNs: Long, val avcc: ByteArray, val keyframe: Boolean, val media: VideoMedia)

class SentAudio(val rtpTime: Long, val timeNs: Long, val payload: ByteArray)

/** Erfährt von jedem Paket, kurz bevor es gesendet wird. Aufrufe kommen von den Sende-Threads. */
interface SenderListener {
    fun onVideoFrame(frame: SentFrame) = Unit
    fun onAudioPacket(packet: SentAudio) = Unit
}

data class SenderResult(
    val framesSent: Int,
    val audioPacketsSent: Int,
    val audioPacketsDropped: Int,
    /** Der Empfänger hat den Ton-Stream abgelehnt, etwa weil Ton in den Einstellungen aus ist. */
    val audioRefused: Boolean,
    /** Vom ersten Bild bis zum Ende. */
    val seconds: Double,
    val ntpRequests: Int,
    val resendRequests: Int,
    val audioPacketsResent: Int,
    /** Größter Rückstand eines Bildes gegenüber seinem Sendezeitpunkt, also Stau zum Empfänger. */
    val maxSendDelayMs: Double,
    val errors: List<String>,
) {
    fun toJson(): String {
        fun text(value: String) = value.asSequence().joinToString("", "\"", "\"") {
            if (it == '"' || it == '\\') "\\$it" else if (it < ' ') "\\u%04x".format(it.code) else it.toString()
        }
        return listOf(
            "framesSent" to framesSent, "audioPacketsSent" to audioPacketsSent, "audioPacketsDropped" to audioPacketsDropped,
            "audioRefused" to audioRefused, "seconds" to "%.2f".format(java.util.Locale.ROOT, seconds), "ntpRequests" to ntpRequests,
            "resendRequests" to resendRequests, "audioPacketsResent" to audioPacketsResent,
            "maxSendDelayMs" to "%.1f".format(java.util.Locale.ROOT, maxSendDelayMs), "errors" to errors.joinToString(",", "[", "]", transform = ::text),
        ).joinToString(",", "{", "}") { (name, value) -> "\"$name\":$value" }
    }
}

/**
 * Simulierter Mac: baut dieselbe Spiegelsitzung auf wie macOS und sendet eine Testschleife in Echtzeit.
 * Eine Instanz steht für genau eine Verbindung.
 */
class MacSender(private val options: SenderOptions, private val listener: SenderListener = object : SenderListener {}) {
    val clock = SenderClock()
    private val errors = CopyOnWriteArrayList<String>()
    private val ntp = NtpServer(clock)
    private var rtsp: RtspConnection? = null
    private var eventSocket: Socket? = null
    private var video: VideoStream? = null
    private var audio: AudioStream? = null
    private var audioRefused = false
    private var mediaStartNs = 0L
    private var sessionUri = ""
    private lateinit var jitter: Jitter

    /** Läuft bis zum Ende der eingestellten Zeit. Fehler stehen im Ergebnis, es fliegt keine Ausnahme. */
    fun run(): SenderResult {
        var hard = true
        try {
            stream(connect())
            hard = options.dropAfterSeconds != null
        } catch (e: Exception) {
            errors += e.message ?: e.toString()
        }
        val endNs = clock.now()
        close(hard)
        return SenderResult(
            framesSent = video?.framesSent ?: 0,
            audioPacketsSent = audio?.packetsSent ?: 0,
            audioPacketsDropped = audio?.packetsDropped ?: 0,
            audioRefused = audioRefused,
            seconds = if (video == null) 0.0 else (endNs - mediaStartNs) / 1e9,
            ntpRequests = ntp.requests.get(),
            resendRequests = audio?.resendRequests?.get() ?: 0,
            audioPacketsResent = audio?.packetsResent?.get() ?: 0,
            maxSendDelayMs = (video?.maxDelayNs ?: 0) / 1e6,
            errors = errors.toList(),
        )
    }

    /** Alles bis zum laufenden Bild. */
    private fun connect(): RtspConnection {
        val rtsp = RtspConnection(options.host, options.port).also { rtsp = it }
        val receiverKey = readInfo(rtsp)
        val sharedSecret = pair(rtsp, receiverKey)
        fairPlay(rtsp)
        val crypto = StreamCrypto(sharedSecret)

        sessionUri = "rtsp://${rtsp.localAddress}/${Random.nextLong(1, Long.MAX_VALUE)}"
        val ports = setup(
            rtsp,
            "deviceID" to "02:00:00:5E:ED:01", "macAddress" to "02:00:00:5E:ED:02", "sessionUUID" to UUID.randomUUID().toString().uppercase(),
            "name" to "Simulator", "model" to "Mac16,10", "osName" to "macOS", "osVersion" to "15.5", "osBuildVersion" to "24F74",
            "sourceVersion" to "870.14.1", "isScreenMirroringSession" to true, "timingProtocol" to "NTP", "timingPort" to ntp.port,
            "et" to 32, "ekey" to FairPlayTriple.EKEY, "eiv" to crypto.audioIv,
        )
        openEventChannel(ports.port("eventPort"))
        check(ports.port("timingPort", withOffset = false) > 0) { "SETUP: timingPort fehlt" }

        val volume = rtsp.requireOk("GET_PARAMETER", sessionUri, "volume\r\n".toByteArray(), "text/parameters").body.decodeToString()
        check(Regex("""volume: -?\d+(\.\d+)?\s*""").matches(volume)) { "GET_PARAMETER volume: unerwartete Antwort \"${volume.trim()}\"" }
        rtsp.requireOk("RECORD", sessionUri)
        rtsp.requireOk("SET_PARAMETER", sessionUri, "volume: ${options.volumeDb}\r\n".toByteArray(), "text/parameters")

        startVideo(rtsp, crypto)
        if (options.audio) startAudio(rtsp, crypto)
        return rtsp
    }

    private fun readInfo(rtsp: RtspConnection): ByteArray {
        val txt = rtsp.requireOk("GET", "/info", plist("qualifier" to listOf("txtAirPlay")), PLIST).plist()
        check((txt["txtAirPlay"] as? ByteArray)?.isNotEmpty() == true) { "/info: txtAirPlay fehlt" }
        val info = rtsp.requireOk("GET", "/info").plist()
        for (key in listOf("deviceID", "features", "statusFlags", "model", "name", "sourceVersion", "pi", "vv")) {
            check(key in info) { "/info: $key fehlt" }
        }
        val display = (info["displays"] as? Array<*>)?.firstOrNull() as? Map<*, *> ?: error("/info: displays fehlt")
        for (key in listOf("uuid", "width", "height", "widthPixels", "heightPixels", "maxFPS", "features")) {
            check(key in display) { "/info: displays[0].$key fehlt" }
        }
        return (info["pk"] as? ByteArray)?.takeIf { it.size == 32 } ?: error("/info: pk fehlt oder ist nicht 32 Bytes lang")
    }

    /** @return gemeinsames Geheimnis der Sitzung */
    private fun pair(rtsp: RtspConnection, receiverKey: ByteArray): ByteArray {
        val key = rtsp.requireOk("POST", "/pair-setup", options.identity.publicKey, BINARY).body
        check(key.contentEquals(receiverKey)) { "pair-setup: Schlüssel passt nicht zu pk aus /info" }
        var verify = PairVerify(options.identity)
        var reply = rtsp.request("POST", "/pair-verify", verify.message1(), BINARY)
        if (reply.status == 470) {
            pairWithPin(rtsp, receiverKey)
            verify = PairVerify(options.identity)
            reply = rtsp.request("POST", "/pair-verify", verify.message1(), BINARY)
        }
        check(reply.status == 200) { "pair-verify M1: Status ${reply.status}" }
        val done = rtsp.requireOk("POST", "/pair-verify", verify.message2(reply.body, receiverKey), BINARY)
        check(done.body.isEmpty()) { "pair-verify M2: leere Antwort erwartet" }
        return verify.sharedSecret
    }

    private fun pairWithPin(rtsp: RtspConnection, receiverKey: ByteArray) {
        rtsp.requireOk("POST", "/pair-pin-start")
        val user = "02:00:00:5E:ED:01"
        val pairing = PinPairing(user, options.pin())
        fun step(vararg entries: Pair<String, Any>): Map<String, Any?> {
            val reply = rtsp.request("POST", "/pair-setup-pin", plist(*entries), PLIST)
            check(reply.status == 200) { "PIN abgelehnt (Status ${reply.status})" }
            return reply.plist()
        }
        fun Map<String, Any?>.bytes(name: String) = this[name] as? ByteArray ?: error("pair-setup-pin: $name fehlt")

        val challenge = step("method" to "pin", "user" to user)
        val (public, proof) = pairing.prove(challenge.bytes("salt"), challenge.bytes("pk"))
        pairing.checkProof(step("pk" to public, "proof" to proof).bytes("proof"))
        val (encrypted, tag) = pairing.sealIdentity(options.identity)
        val sealed = step("epk" to encrypted, "authTag" to tag)
        check(pairing.openReceiverIdentity(sealed.bytes("epk"), sealed.bytes("authTag")).contentEquals(receiverKey)) {
            "PIN-Kopplung: Empfänger nennt einen anderen Schlüssel als in /info"
        }
    }

    private fun fairPlay(rtsp: RtspConnection) {
        val first = rtsp.requireOk("POST", "/fp-setup", FairPlayTriple.MESSAGE1, BINARY).body
        check(first.size == 142 && first[13].toInt() == FairPlayTriple.MODE) { "fp-setup 1: falsche Antwort (${first.size} Bytes)" }
        val second = rtsp.requireOk("POST", "/fp-setup", FairPlayTriple.MESSAGE3, BINARY).body
        val expected = "46504c590301040000000014".unhex() + FairPlayTriple.MESSAGE3.copyOfRange(144, 164)
        check(second.contentEquals(expected)) { "fp-setup 2: falsche Antwort (${second.size} Bytes)" }
    }

    private fun setup(rtsp: RtspConnection, vararg entries: Pair<String, Any>) =
        rtsp.requireOk("SETUP", sessionUri, plist(*entries), PLIST).plist()

    /** @return der bestätigte Stream oder null, wenn der Empfänger ihn auslässt */
    private fun setupStream(rtsp: RtspConnection, type: Int, vararg entries: Pair<String, Any>): Map<*, *>? {
        val reply = setup(rtsp, "streams" to listOf(mapOf("type" to type, *entries)))
        return (reply["streams"] as? Array<*>)?.map { it as Map<*, *> }?.firstOrNull { it["type"] == type.toLong() || it["type"] == type }
    }

    private fun Map<*, *>.port(name: String, withOffset: Boolean = true): Int {
        val port = (this[name] as? Number)?.toInt() ?: 0
        check(port in 1..65535) { "SETUP: $name fehlt" }
        return if (withOffset) port + options.portOffset else port
    }

    /** Der Empfänger könnte hier Ereignisse schicken. macOS hält die Verbindung während der ganzen Sitzung offen. */
    private fun openEventChannel(port: Int) {
        val socket = Socket().also { eventSocket = it }
        socket.connect(InetSocketAddress(options.host, port), 5_000)
        thread(name = "sim-events", isDaemon = true) { runCatching { socket.getInputStream().readAllBytes() } }
    }

    private fun startVideo(rtsp: RtspConnection, crypto: StreamCrypto) {
        val id = options.streamConnectionId
        val stream = setupStream(rtsp, VIDEO, "streamConnectionID" to id) ?: error("SETUP: Empfänger lehnt den Bild-Stream ab")
        Media.video1080 // Vorab laden, sonst zählt das Einlesen als Stau beim ersten Bild.
        if (options.resolutionSwitch) Media.video720
        mediaStartNs = clock.now() + 20_000_000
        jitter = Jitter(options.jitterMs, mediaStartNs)
        video = VideoStream(
            InetSocketAddress(options.host, stream.port("dataPort")), crypto.videoCipher(id), options, clock, jitter, mediaStartNs, listener, errors::add,
        )
    }

    private fun startAudio(rtsp: RtspConnection, crypto: StreamCrypto) {
        val audio = AudioStream(InetAddress.getByName(options.host), options, clock, crypto, listener, errors::add).also { audio = it }
        val media = Media.audio
        val stream = setupStream(
            rtsp, AUDIO,
            "ct" to 8, "audioFormat" to 0x1000000, "spf" to media.framesPerPacket, "sr" to media.sampleRate, "channels" to media.channels,
            "controlPort" to audio.controlPort, "latencyMin" to 11025, "latencyMax" to 88200, "redundantAudio" to 2,
            "isMedia" to true, "usingScreen" to true, "audioMode" to "default",
        )
        audioRefused = stream == null
        if (stream != null) audio.start(stream.port("dataPort"), stream.port("controlPort"), jitter, mediaStartNs)
    }

    /** Hält die Sitzung am Leben und beendet sie so, wie es die Optionen verlangen. */
    private fun stream(rtsp: RtspConnection) {
        val endNs = mediaStartNs + (options.seconds * 1e9).toLong()
        val dropNs = options.dropAfterSeconds?.let { mediaStartNs + (it * 1e9).toLong() }
        val idleNs = options.idleAfterSeconds?.let { mediaStartNs + (it * 1e9).toLong() }
        // Der Ton endet früher als das Bild, damit auffällt, wenn sein TEARDOWN auch das Bild beendet.
        val audioEndNs = endNs - 500_000_000
        val streaming = { errors.isEmpty() }

        var nextFeedbackNs = clock.now() + FEEDBACK_NS
        var audioOpen = audio != null && !audioRefused
        var idle = false
        while (true) {
            val stopNs = minOf(dropNs ?: endNs, endNs)
            val next = listOfNotNull(stopNs, nextFeedbackNs, idleNs?.takeIf { !idle }, audioEndNs.takeIf { audioOpen }).min()
            if (!clock.sleepUntil(next, streaming)) return
            when (next) {
                stopNs -> break
                nextFeedbackNs -> {
                    rtsp.requireOk("POST", "/feedback")
                    nextFeedbackNs += FEEDBACK_NS
                }
                idleNs -> {
                    idle = true
                    stopVideo()
                    audio?.stop()
                }
                audioEndNs -> {
                    audioOpen = false
                    audio?.stop()
                    Thread.sleep(DRAIN_MS) // Letzte Nachforderungen noch beantworten.
                    teardown(rtsp, AUDIO)
                }
            }
        }
        if (dropNs != null) return
        stopVideo()
        Thread.sleep(DRAIN_MS)
        teardown(rtsp, VIDEO)
        // Nach dem letzten Stream darf der Empfänger die Verbindung schon selbst geschlossen haben.
        runCatching { rtsp.request("TEARDOWN", sessionUri) }.getOrNull()?.let { check(it.status == 200) { "TEARDOWN: Status ${it.status}" } }
        checkNtp()
    }

    private fun stopVideo() = check(video!!.stop()) { "Bildversand hängt: Der Empfänger liest nicht mehr" }

    private fun teardown(rtsp: RtspConnection, type: Int) {
        rtsp.requireOk("TEARDOWN", sessionUri, plist("streams" to listOf(mapOf("type" to type))), PLIST)
    }

    private fun checkNtp() {
        if (ntp.malformed.get() > 0) errors += "${ntp.malformed} NTP-Anfragen mit falschem Aufbau"
        // Über eine Portweiterleitung findet der Empfänger unseren NTP-Port nicht unbedingt, das wäre kein Fehler von ihm.
        if (options.seconds >= 5 && options.portOffset == 0 && ntp.requests.get() == 0) {
            errors += "Keine NTP-Anfrage vom Empfänger, ein echter Mac würde abbrechen"
        }
    }

    private fun close(hard: Boolean) {
        video?.close(hard)
        audio?.close()
        eventSocket?.closeQuietly(hard)
        rtsp?.close(hard)
        ntp.close()
    }

    private companion object {
        const val VIDEO = 110
        const val AUDIO = 96
        const val BINARY = "application/octet-stream"
        const val FEEDBACK_NS = 2_000_000_000L
        const val DRAIN_MS = 150L
    }
}
