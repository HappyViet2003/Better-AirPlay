// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

import io.github.happyviet2003.betterairplay.core.Log
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.Locale
import kotlin.concurrent.thread

/** Eine Steuerverbindung. Kopplung und FairPlay gelten je Verbindung, eine Sitzung gehört der, die sie aufgebaut hat. */
internal class RtspConnection(private val server: ReceiverServer, private val socket: Socket) : Closeable {
    val localAddress: InetAddress = socket.localAddress
    private val remoteAddress: InetAddress = socket.inetAddress
    private val pairing = PairingSession(server.identity, server::isSenderAllowed)
    private val fairPlay = FairPlaySession(server.decryptor)
    private var session: MirrorSession? = null
    private val worker = thread(start = false, isDaemon = true, name = "airplay-rtsp") { run() }

    fun start() = worker.start()

    override fun close() = socket.closeQuietly()

    fun awaitEnd(timeoutMs: Long) = worker.awaitEnd(timeoutMs)

    private fun run() {
        try {
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            while (true) {
                // Solange eine Sitzung läuft, wacht sie selbst über Lebenszeichen, auch auf den Medienports.
                socket.soTimeout = if (activeSession() != null) 0 else IDLE_TIMEOUT_MS
                val request = RtspReader.read(input) ?: break
                session?.touch()
                val response = try {
                    handle(request)
                } catch (e: Exception) {
                    Log.w("${request.method} ${request.path} fehlgeschlagen", e)
                    RtspResponse.BAD_REQUEST
                }
                if (response.status != 200) Log.i("${request.method} ${request.path}: ${response.status}")
                output.write(response.encodeFor(request))
            }
        } catch (e: IOException) {
            Log.d("Steuerverbindung getrennt: ${e.message}")
        } finally {
            close()
            session?.end("Steuerverbindung geschlossen")
            server.onConnectionClosed(this)
        }
    }

    private fun activeSession() = session?.takeIf { it.isActive }

    private fun handle(request: RtspRequest): RtspResponse = when (request.method) {
        "GET" -> if (request.path == "/info") server.info.respond(request) else RtspResponse.NOT_FOUND
        "POST" -> handlePost(request)
        "SETUP" -> setup(request)
        "RECORD" -> RtspResponse(200, "OK", headers = mapOf("Audio-Latency" to "0"))
        "FLUSH" -> flush(request)
        "TEARDOWN" -> teardown(request)
        "GET_PARAMETER" -> getParameter(request)
        "SET_PARAMETER" -> setParameter(request)
        "OPTIONS" -> RtspResponse(200, "OK", headers = mapOf("Public" to METHODS))
        // Steuerung für gepufferten Ton. Ein Fehler würde manche Sender zum Abbruch bewegen.
        "PAUSE", "SETPEERS", "SETPEERSX", "SETRATEANCHORTIME", "SETRATEANCHORTIM", "FLUSHBUFFERED" -> RtspResponse.OK
        else -> RtspResponse.NOT_IMPLEMENTED
    }

    private fun handlePost(request: RtspRequest): RtspResponse = when (request.path) {
        "/pair-setup" -> RtspResponse.binary(pairing.setup(request.body))
        "/pair-verify" -> pairing.verify(request.body)?.let { RtspResponse.binary(it) } ?: RtspResponse.PAIRING_REQUIRED
        "/pair-pin-start" -> when {
            !server.config.pinRequired -> RtspResponse.NOT_FOUND
            server.isBusyFor(remoteAddress) -> RtspResponse.BUSY
            else -> if (server.pin.begin()) RtspResponse.OK else RtspResponse.PAIRING_REQUIRED
        }
        "/pair-setup-pin" -> when {
            !server.config.pinRequired -> RtspResponse.NOT_FOUND
            server.isBusyFor(remoteAddress) -> RtspResponse.BUSY
            else -> server.pin.handle(request.body)?.let { RtspResponse.plist(it) } ?: RtspResponse.PAIRING_REQUIRED
        }
        "/fp-setup" -> RtspResponse.binary(fairPlay.handle(request.body))
        "/feedback", "/command", "/audioMode" -> RtspResponse.OK
        else -> RtspResponse.NOT_FOUND
    }

    /** Das erste SETUP bringt die Schlüssel, spätere fügen Ströme hinzu. */
    private fun setup(request: RtspRequest): RtspResponse {
        if (server.config.pinRequired && !pairing.verified) return RtspResponse.PAIRING_REQUIRED
        val message = PlistCodec.decode(request.body)
        val answer = LinkedHashMap<String, Any>()

        val wrappedKey = message["ekey"] as? ByteArray
        if (wrappedKey != null) {
            val started = startSession(message, wrappedKey) ?: return RtspResponse.BUSY
            answer["eventPort"] = started.eventPort
            answer["timingPort"] = started.timingPort
        }

        val streams = message["streams"] as? List<*>
        if (streams != null) {
            val current = activeSession() ?: return RtspResponse.WRONG_STATE
            val opened = streams.filterIsInstance<Map<*, *>>().mapNotNull { openStream(current, it) }
            if (opened.isEmpty() && streams.isNotEmpty() && !onlyMutedAudio(streams)) return RtspResponse.BAD_REQUEST
            answer["streams"] = opened
        }
        return RtspResponse.plist(answer)
    }

    private fun startSession(message: Map<String, Any?>, wrappedKey: ByteArray): MirrorSession? {
        val secret = checkNotNull(pairing.sharedSecret) { "SETUP vor pair-verify" }
        val aesKey = try {
            fairPlay.unwrapKey(wrappedKey)
        } catch (e: LinkageError) {
            // Fehlt die native Bibliothek, ist das kein Exception, sondern ein Error.
            server.events.post { onError("Dieses Gerät kann den Bildschlüssel nicht entpacken.") }
            throw IllegalStateException("FairPlay-Bibliothek fehlt", e)
        }
        val iv = message["eiv"] as? ByteArray ?: ByteArray(16)
        require(iv.size == 16) { "eiv mit ${iv.size} Bytes" }
        val name = (message["name"] ?: message["model"]) as? String
        val sender = SenderInfo(
            id = message["deviceID"] as? String ?: remoteAddress.hostAddress.orEmpty(),
            name = name?.filterNot { it.isISOControl() }?.trim()?.take(64)?.ifEmpty { null } ?: "Mac",
            address = remoteAddress,
            timingPort = (message["timingPort"] as? Long)?.toInt() ?: 0,
        )
        return server.startSession(this, sender, SessionKeys(aesKey, secret, iv))?.also { session = it }
    }

    /** Ein Strom, der sich nicht öffnen lässt, fehlt nur in der Antwort. So kostet ein Tonfehler nie das Bild. */
    private fun openStream(session: MirrorSession, stream: Map<*, *>): Map<String, Any>? {
        val type = (stream["type"] as? Long)?.toInt()
        return try {
            when (type) {
                STREAM_VIDEO -> {
                    val port = session.startVideo(stream["streamConnectionID"] as? Long ?: 0)
                    mapOf("type" to STREAM_VIDEO, "dataPort" to port)
                }
                STREAM_AUDIO -> {
                    if (!server.config.audioEnabled) return null
                    val controlPort = (stream["controlPort"] as? Long)?.toInt() ?: 0
                    val audio = session.startAudio(AudioStream.formatOf(stream), controlPort)
                    mapOf("type" to STREAM_AUDIO, "dataPort" to audio.dataPort, "controlPort" to audio.controlPort)
                }
                else -> {
                    Log.w("Stromtyp $type wird nicht unterstützt")
                    null
                }
            }
        } catch (e: Exception) {
            Log.e("Strom vom Typ $type konnte nicht starten", e)
            null
        }
    }

    private fun onlyMutedAudio(streams: List<*>) = !server.config.audioEnabled && streamTypes(streams).all { it == STREAM_AUDIO }

    private fun streamTypes(streams: List<*>) = streams.map { ((it as? Map<*, *>)?.get("type") as? Long)?.toInt() }

    private fun teardown(request: RtspRequest): RtspResponse {
        val current = session ?: return RtspResponse.OK
        val streams = if (request.body.isEmpty()) null else PlistCodec.decode(request.body)["streams"] as? List<*>
        if (streams.isNullOrEmpty()) {
            current.end("vom Sender beendet")
            session = null
        } else {
            val types = streamTypes(streams)
            if (STREAM_VIDEO in types) current.stopVideo()
            if (STREAM_AUDIO in types) current.stopAudio()
        }
        return RtspResponse.OK
    }

    private fun flush(request: RtspRequest): RtspResponse {
        // Etwa "seq=1234;rtptime=56789": ab hier gilt der Ton wieder.
        val sequence = request.header("RTP-Info")?.substringAfter("seq=", "")?.takeWhile { it.isDigit() }?.toIntOrNull()
        session?.flushAudio(sequence?.takeIf { it in 0..0xFFFF } ?: -1)
        return RtspResponse.OK
    }

    private fun getParameter(request: RtspRequest): RtspResponse {
        if (!String(request.body).trim().startsWith("volume")) return RtspResponse.OK
        // Ohne festes Gebietsschema stünde auf einem deutschen Gerät ein Komma in der Zahl.
        val volume = String.format(Locale.ROOT, "volume: %.6f\r\n", session?.volumeDb ?: 0f)
        return RtspResponse(200, "OK", volume.toByteArray(), "text/parameters")
    }

    private fun setParameter(request: RtspRequest): RtspResponse {
        // Fortschritt, Titel und Cover braucht ein gespiegelter Bildschirm nicht.
        if (request.header("Content-Type")?.startsWith("text/parameters") != false) {
            String(request.body).lineSequence().firstOrNull { it.startsWith("volume:") }
                ?.substringAfter(':')?.trim()?.toFloatOrNull()
                ?.let { session?.setVolume(it) }
        }
        return RtspResponse.OK
    }

    private companion object {
        const val STREAM_VIDEO = 110
        const val STREAM_AUDIO = 96
        const val IDLE_TIMEOUT_MS = 120_000
        const val METHODS = "SETUP, RECORD, PAUSE, FLUSH, TEARDOWN, OPTIONS, GET_PARAMETER, SET_PARAMETER, GET, POST"
    }
}
