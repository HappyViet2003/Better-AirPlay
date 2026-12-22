package io.github.happyviet2003.betterairplay.simulator

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import kotlin.concurrent.thread

/** Sendet die Bildschleife im echten Takt über den Bild-Socket. */
internal class VideoStream(
    private val address: InetSocketAddress,
    private val cipher: Cipher,
    private val options: SenderOptions,
    private val clock: SenderClock,
    private val jitter: Jitter,
    private val mediaStartNs: Long,
    private val listener: SenderListener,
    private val onError: (String) -> Unit,
) {
    @Volatile var framesSent = 0
        private set
    @Volatile var maxDelayNs = 0L
        private set
    @Volatile private var running = true
    @Volatile private var socket = connect()
    private var media = Media.video1080

    private val thread = thread(name = "sim-video", isDaemon = true) {
        try {
            run()
        } catch (e: Exception) {
            if (running) onError("Bildversand: $e")
        }
    }

    /** Hört nach dem laufenden Bild auf, die Verbindung bleibt offen. @return false, wenn der Versand hängt */
    fun stop(): Boolean {
        running = false
        thread.join(2_000)
        return !thread.isAlive
    }

    fun close(hard: Boolean) {
        running = false
        socket.closeQuietly(hard)
    }

    private fun connect() = Socket().apply {
        tcpNoDelay = true
        connect(address, 5_000)
    }

    private fun run() {
        // Wechsel nur zur vollen Mediensekunde: Dort beginnt eine Schleife, ohne dass Blitz und Piep auseinanderlaufen.
        val middle = (options.seconds / 2).toInt().coerceAtLeast(1) * 60
        val third = (options.seconds / 3).toInt().coerceAtLeast(1) * 60
        var loopStart = 0
        var frame = 0
        var pausedNs = 0L
        sendConfig(mediaStartNs)
        while (true) {
            // Mitten in der Schleife, danach geht es wie beim Mac ohne neues Keyframe weiter.
            if (frame == third + 45) pausedNs = options.pauseSeconds * 1_000_000_000L
            val captureNs = mediaStartNs + pausedNs + frame * 1_000_000_000L / options.fps
            val sendAt = jitter.release(captureNs)
            if (!clock.sleepUntil(sendAt) { running }) return
            if (options.resolutionSwitch && (frame == third || frame == 2 * third)) {
                media = if (frame == third) Media.video720 else Media.video1080
                loopStart = frame
                sendConfig(captureNs)
            }
            if (options.mirrorReconnect && frame == middle) {
                socket.close()
                socket = connect()
                loopStart = frame
                sendConfig(captureNs)
            }
            if (frame % options.fps == 0) sendReport()

            val index = (frame - loopStart) % media.frames.size
            val data = media.frames[index]
            listener.onVideoFrame(SentFrame(captureNs, data, index == 0, media))
            send(if (index == 0) TYPE_KEYFRAME else TYPE_FRAME, captureNs, cipher.update(data))
            framesSent++
            maxDelayNs = maxOf(maxDelayNs, clock.now() - sendAt)
            frame++
        }
    }

    /** Unverschlüsselte avcC-Box mit SPS und PPS. */
    private fun sendConfig(timeNs: Long) {
        val sps = media.sps
        val pps = media.pps
        val payload = ByteArrayOutputStream()
        payload.write(byteArrayOf(1, sps[1], sps[2], sps[3], 0xFF.toByte(), 0xE1.toByte(), (sps.size shr 8).toByte(), sps.size.toByte()))
        payload.write(sps)
        payload.write(byteArrayOf(1, (pps.size shr 8).toByte(), pps.size.toByte()))
        payload.write(pps)
        payload.write(byteArrayOf(0xFD.toByte(), 0xF8.toByte(), 0xF8.toByte(), 0)) // Zusatz des High-Profils: 4:2:0, 8 Bit
        send(TYPE_CONFIG, timeNs, payload.toByteArray())
    }

    /** Neuere Macs schicken jede Sekunde einen unverschlüsselten Bericht. Der Empfänger muss ihn überlesen. */
    private fun sendReport() = send(TYPE_REPORT, 0, plist("frames" to framesSent))

    private fun send(type: Int, timeNs: Long, payload: ByteArray) {
        // Kopf und Nutzlast in einem Aufruf, sonst geht der Kopf als eigenes TCP-Paket raus.
        val packet = ByteBuffer.allocate(HEADER_BYTES + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        packet.putInt(0, payload.size).putInt(4, type).putLong(8, fixed32(timeNs))
        if (type == TYPE_CONFIG) {
            for (offset in intArrayOf(16, 40, 56)) {
                packet.putFloat(offset, media.width.toFloat()).putFloat(offset + 4, media.height.toFloat())
            }
        }
        payload.copyInto(packet.array(), HEADER_BYTES)
        socket.getOutputStream().write(packet.array())
    }

    private companion object {
        const val HEADER_BYTES = 128

        // Die ersten vier Bytes ab Position 4, Little Endian. Nur das unterste Byte ist der Typ.
        const val TYPE_FRAME = 0x0000
        const val TYPE_KEYFRAME = 0x1000
        const val TYPE_CONFIG = 0x0116_0001
        const val TYPE_REPORT = 0x0005
    }
}
