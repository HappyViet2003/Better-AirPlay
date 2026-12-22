// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

import io.github.happyviet2003.betterairplay.core.Log
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** Empfängt den Ton per RTP, entschlüsselt ihn und reicht ihn geordnet weiter. */
internal class AudioStream(
    private val data: DatagramSocket,
    private val control: DatagramSocket,
    private val sender: InetAddress,
    senderControlPort: Int,
    private val format: AudioFormatInfo,
    keys: SessionKeys,
    holdNs: Long,
    private val sink: AudioSink,
    private val onActivity: () -> Unit,
    private val onSync: (senderTimeNs: Long) -> Unit,
) : Closeable {
    val dataPort = data.localPort
    val controlPort = control.localPort

    private val key = SecretKeySpec(keys.audioKey, "AES")
    private val iv = IvParameterSpec(keys.audioIv)
    private val cipher = Cipher.getInstance("AES/CBC/NoPadding")

    /** Schützt alles Folgende und die Aufrufe an [sink]: Datenport, Steuerport und RTSP laufen auf eigenen Threads. */
    private val lock = Any()
    private val reorder = AudioReorderBuffer(holdNs, ::requestResend, ::deliver)
    private var lastRtpTime = -1L
    private var senderControl: SocketAddress? =
        if (senderControlPort in 1..65535) InetSocketAddress(sender, senderControlPort) else null
    private var requestNumber = 0

    @Volatile private var closed = false
    private val workers = listOf(
        thread(start = false, isDaemon = true, name = "airplay-audio", priority = Thread.MAX_PRIORITY - 1) {
            receive(data) { packet -> synchronized(lock) { handleRtp(packet.data, 0, packet.length) } }
        },
        thread(start = false, isDaemon = true, name = "airplay-audio-control") {
            receive(control) { packet -> synchronized(lock) { handleControl(packet) } }
        },
    )

    fun start() = workers.forEach { it.start() }

    override fun close() {
        closed = true
        data.close()
        control.close()
        workers.forEach { it.awaitEnd() }
        synchronized(lock) { sink.close() }
    }

    fun setVolume(gain: Float) = synchronized(lock) { if (!closed) sink.setVolume(gain) }

    fun flush(nextSequence: Int) = synchronized(lock) {
        if (closed) return
        reorder.flush(nextSequence)
        sink.onFlush()
    }

    private fun receive(socket: DatagramSocket, handle: (DatagramPacket) -> Unit) {
        val packet = DatagramPacket(ByteArray(MAX_PACKET_BYTES), MAX_PACKET_BYTES)
        while (!closed) {
            try {
                packet.length = MAX_PACKET_BYTES
                socket.receive(packet)
                if (!packet.address.isSameHostAs(sender)) continue
                onActivity()
                handle(packet)
            } catch (e: IOException) {
                if (closed) return
                Log.w("Ton: Empfang gestört", e)
                Thread.sleep(200)
            } catch (e: RuntimeException) {
                Log.e("Ton: Paket nicht verarbeitet", e)
            }
        }
    }

    private fun handleRtp(packet: ByteArray, offset: Int, length: Int) {
        if (closed || length < RTP_HEADER_BYTES || packet.u8(offset) and 0xC0 != 0x80) return
        if (packet.u8(offset + 1) and 0x7F != TYPE_AUDIO) return
        val payload = packet.copyOfRange(offset + RTP_HEADER_BYTES, offset + length)
        // Jedes Paket beginnt wieder mit demselben IV, ein Rest unter 16 Bytes ist unverschlüsselt.
        val encrypted = payload.size and 0xF.inv()
        if (encrypted > 0) {
            cipher.init(Cipher.DECRYPT_MODE, key, iv)
            cipher.doFinal(payload, 0, encrypted, payload, 0)
        }
        reorder.add(packet.u16(offset + 2), extendRtpTime(packet.i32(offset + 4)), payload, System.nanoTime())
    }

    private fun handleControl(packet: DatagramPacket) {
        if (closed || packet.length < 8) return
        senderControl = packet.socketAddress
        val data = packet.data
        when (data.u8(1) and 0x7F) {
            TYPE_RESENT -> handleRtp(data, RESENT_HEADER_BYTES, packet.length - RESENT_HEADER_BYTES)
            TYPE_SYNC -> if (packet.length >= 20) {
                val senderTimeNs = ntpToNanos(data.i64(8))
                onSync(senderTimeNs)
                sink.onSync(extendRtpTime(data.i32(4)), senderTimeNs)
            }
        }
    }

    private fun deliver(payload: ByteArray, rtpTime: Long) {
        // Am Anfang schickt der Mac Pakete ohne Ton: leer, mit vier festen Bytes oder bei ALAC nur mit dem Format.
        if (payload.isEmpty() || payload.contentEquals(NO_AUDIO)) return
        if (format.codec == AudioCodec.ALAC && payload.size == 32) return
        sink.onPacket(payload, rtpTime)
    }

    private fun requestResend(first: Int, count: Int) {
        val target = senderControl ?: return
        val request = ByteArray(8)
        request[0] = 0x80.toByte()
        request[1] = 0xD5.toByte()
        request.putU16(2, requestNumber++)
        request.putU16(4, first)
        request.putU16(6, count)
        try {
            control.send(DatagramPacket(request, request.size, target))
        } catch (e: IOException) {
            Log.d("Ton: Nachforderung nicht gesendet: ${e.message}")
        }
    }

    /** Die RTP-Zeit läuft nach 32 Bit über. Hier zählt sie einfach weiter, für Pakete und Sync gleich. */
    private fun extendRtpTime(raw: Int): Long {
        lastRtpTime = if (lastRtpTime < 0) raw.toLong() and 0xFFFFFFFFL else lastRtpTime + (raw - lastRtpTime.toInt())
        return lastRtpTime
    }

    companion object {
        private const val MAX_PACKET_BYTES = 4096
        private const val RTP_HEADER_BYTES = 12
        private const val RESENT_HEADER_BYTES = 4
        private const val TYPE_AUDIO = 0x60
        private const val TYPE_SYNC = 0x54
        private const val TYPE_RESENT = 0x56
        private val NO_AUDIO = byteArrayOf(0x00, 0x68, 0x34, 0x00)

        /** Liest das Tonformat aus der Stream-Beschreibung im SETUP. */
        fun formatOf(stream: Map<*, *>): AudioFormatInfo {
            val (codec, defaultFrames) = when (val type = (stream["ct"] as? Long)?.toInt() ?: 8) {
                2 -> AudioCodec.ALAC to 352
                4 -> AudioCodec.AAC_LC to 1024
                8 -> AudioCodec.AAC_ELD to 480
                else -> throw IllegalArgumentException("Tonformat $type wird nicht unterstützt")
            }
            return AudioFormatInfo(
                codec = codec,
                sampleRate = (stream["sr"] as? Long)?.toInt()?.takeIf { it in 8_000..96_000 } ?: 44_100,
                channels = (stream["channels"] as? Long)?.toInt()?.takeIf { it in 1..2 } ?: 2,
                framesPerPacket = (stream["spf"] as? Long)?.toInt()?.takeIf { it in 1..4096 } ?: defaultFrames,
            )
        }
    }
}
