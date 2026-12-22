package io.github.happyviet2003.betterairplay.simulator

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

/** Sendet die Tonschleife als RTP über UDP, dazu Sync-Pakete, und beantwortet Nachforderungen. */
internal class AudioStream(
    private val host: InetAddress,
    private val options: SenderOptions,
    private val clock: SenderClock,
    private val crypto: StreamCrypto,
    private val listener: SenderListener,
    private val onError: (String) -> Unit,
) {
    private val dataSocket = DatagramSocket()
    private val controlSocket = DatagramSocket()
    private val media = Media.audio
    private val history = arrayOfNulls<ByteArray>(HISTORY)
    private val random = Random(2)
    @Volatile private var running = true
    private var thread: Thread? = null

    /** Unser Port für Nachforderungen, geht im SETUP an den Empfänger. */
    val controlPort: Int get() = controlSocket.localPort
    @Volatile var packetsSent = 0
        private set
    @Volatile var packetsDropped = 0
        private set
    val resendRequests = AtomicInteger()
    val packetsResent = AtomicInteger()

    fun start(dataPort: Int, remoteControlPort: Int, jitter: Jitter, mediaStartNs: Long) {
        thread(name = "sim-audio-control", isDaemon = true) { runCatching { answerResends() } }
        thread = thread(name = "sim-audio", isDaemon = true) {
            try {
                run(dataPort, remoteControlPort, jitter, mediaStartNs)
            } catch (e: Exception) {
                if (running) onError("Tonversand: $e")
            }
        }
    }

    /** Hört auf zu senden, beantwortet aber weiter Nachforderungen. */
    fun stop() {
        running = false
        thread?.join(2_000)
    }

    fun close() {
        running = false
        dataSocket.close()
        controlSocket.close()
    }

    private fun run(dataPort: Int, remoteControlPort: Int, jitter: Jitter, mediaStartNs: Long) {
        fun packetTime(index: Long) = mediaStartNs + index * media.framesPerPacket * 1_000_000_000L / media.sampleRate

        // Der Ton startet etwas später als das Bild und steigt an der passenden Stelle der Schleife ein.
        val first = generateSequence(0L) { it + 1 }.first { packetTime(it) >= clock.now() }
        var nextSyncNs = 0L
        var previous: ByteArray? = null
        var index = first
        while (true) {
            val rtpTime = FIRST_RTP_TIME + (index - first) * media.framesPerPacket
            // Ein Paket ist erst fertig, wenn sein letztes Sample aufgenommen ist.
            if (!clock.sleepUntil(jitter.release(packetTime(index + 1))) { running }) return
            if (clock.now() >= nextSyncNs) {
                sendSync(rtpTime, packetTime(index), index == first, remoteControlPort)
                nextSyncNs = clock.now() + 1_000_000_000L
            }

            val payload = media.packets[(index % media.packets.size).toInt()]
            val sequence = (FIRST_SEQUENCE + index - first).toInt() and 0xFFFF
            val packet = ByteBuffer.allocate(12 + payload.size)
                .put(0x80.toByte()).put((if (index == first) 0xE0 else 0x60).toByte())
                .putShort(sequence.toShort()).putInt(rtpTime.toInt()).putInt(SSRC)
                .put(crypto.encryptAudio(payload)).array()
            synchronized(history) { history[sequence % HISTORY] = packet }
            listener.onAudioPacket(SentAudio(rtpTime and 0xFFFFFFFFL, packetTime(index), payload))

            // Der Verlust trifft beide Kopien, sonst würde die Doppelung ihn verdecken. Der Anfang kommt immer an,
            // weil der Empfänger ein fehlendes erstes Paket gar nicht bemerken kann.
            val lost = index - first >= 5 && random.nextInt(100) < options.audioLossPercent
            if (lost) packetsDropped++ else dataSocket.send(DatagramPacket(packet, packet.size, host, dataPort))
            // macOS sendet jedes Paket mehrfach (redundantAudio), hier versetzt um ein Paket.
            previous?.let { dataSocket.send(DatagramPacket(it, it.size, host, dataPort)) }
            previous = if (lost) null else packet
            packetsSent++
            index++
        }
    }

    /** Sagt dem Empfänger, zu welcher Senderzeit das Sample [rtpTime] gehört. */
    private fun sendSync(rtpTime: Long, timeNs: Long, first: Boolean, port: Int) {
        val packet = ByteBuffer.allocate(20)
            .putInt(if (first) 0x90D40004.toInt() else 0x80D40004.toInt())
            .putInt(rtpTime.toInt())
            .putLong(fixed32(timeNs) + if (options.syncWithNtpEpoch) NTP_EPOCH else 0)
            .putInt((rtpTime + media.framesPerPacket).toInt())
        controlSocket.send(DatagramPacket(packet.array(), 20, host, port))
    }

    private fun answerResends() {
        val packet = DatagramPacket(ByteArray(128), 128)
        while (true) {
            packet.length = 128
            controlSocket.receive(packet)
            val request = ByteBuffer.wrap(packet.data)
            if (packet.length < 8 || request.get(1) != 0xD5.toByte()) continue
            resendRequests.incrementAndGet()
            val first = request.getShort(4).toInt() and 0xFFFF
            val count = request.getShort(6).toInt() and 0xFFFF
            for (i in 0 until minOf(count, HISTORY)) {
                val sequence = (first + i) and 0xFFFF
                val original = synchronized(history) { history[sequence % HISTORY] } ?: continue
                if (ByteBuffer.wrap(original).getShort(2) != sequence.toShort()) continue
                val reply = byteArrayOf(0x80.toByte(), 0xD6.toByte(), 0, 1) + original
                controlSocket.send(DatagramPacket(reply, reply.size, packet.socketAddress))
                packetsResent.incrementAndGet()
            }
        }
    }

    private companion object {
        const val HISTORY = 1024
        const val SSRC = 0x5EED0001

        // Beide Zähler laufen kurz nach dem Start über, damit Fehler beim Überlauf sofort auffallen.
        const val FIRST_SEQUENCE = 65_500L
        const val FIRST_RTP_TIME = (1L shl 32) - 44_100
    }
}
