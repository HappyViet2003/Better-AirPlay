package io.github.happyviet2003.betterairplay.simulator

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlin.random.Random

/** Uhr des Macs: Zeit seit dem Hochfahren. Sie liegt absichtlich weit neben [System.nanoTime] des Empfängers. */
class SenderClock {
    private val offsetNs = 123_456_000_000_000L - System.nanoTime()

    fun now() = System.nanoTime() + offsetNs
    fun toNanoTime(senderTimeNs: Long) = senderTimeNs - offsetNs

    /** @return false, wenn [running] vorher endet */
    fun sleepUntil(senderTimeNs: Long, running: () -> Boolean): Boolean {
        while (running()) {
            val wait = senderTimeNs - now()
            if (wait <= 0) return true
            LockSupport.parkNanos(minOf(wait, 50_000_000L))
        }
        return false
    }
}

/** Nanosekunden als 32.32-Festkommazahl. */
internal fun fixed32(timeNs: Long): Long = (timeNs / 1_000_000_000 shl 32) or ((timeNs % 1_000_000_000 shl 32) / 1_000_000_000)

/**
 * NTP zählt ab 1900. macOS addiert diesen Abstand in NTP-Antworten und Ton-Sync-Paketen auf seine Laufzeituhr,
 * bei den Bildstempeln aber nicht (siehe UxPlay, raop_ntp.c und raop_rtp_mirror.c).
 */
internal const val NTP_EPOCH = 2_208_988_800L shl 32

/** Beantwortet die Uhrzeit-Anfragen des Empfängers und zählt sie. Bleiben sie aus, bricht ein echter Mac ab. */
internal class NtpServer(private val clock: SenderClock) : AutoCloseable {
    private val socket = DatagramSocket()
    val port: Int get() = socket.localPort
    val requests = AtomicInteger()
    val malformed = AtomicInteger()

    init {
        thread(name = "sim-ntp", isDaemon = true) {
            val packet = DatagramPacket(ByteArray(128), 128)
            runCatching {
                while (true) {
                    packet.length = 128
                    socket.receive(packet)
                    val received = fixed32(clock.now()) + NTP_EPOCH
                    val request = ByteBuffer.wrap(packet.data)
                    if (packet.length != 32 || request.getInt(0) != 0x80D20007.toInt()) {
                        malformed.incrementAndGet()
                        continue
                    }
                    requests.incrementAndGet()
                    val reply = ByteBuffer.allocate(32).putInt(0x80D30007.toInt()).putInt(0)
                        .putLong(request.getLong(24)).putLong(received).putLong(fixed32(clock.now()) + NTP_EPOCH)
                    socket.send(DatagramPacket(reply.array(), 32, packet.socketAddress))
                }
            }
        }
    }

    override fun close() = socket.close()
}

/** Bildet WLAN-Schwankung nach: Die Leitung steht immer wieder bis zu [maxMs] still, danach kommt alles auf einmal. */
internal class Jitter(maxMs: Int, startNs: Long) {
    private val maxNs = maxMs * 1_000_000L
    private val random = Random(1)
    // Alle bisherigen Pausen: Bild und Ton fragen gemeinsam, aber nicht genau in zeitlicher Reihenfolge.
    private val stalls = mutableListOf(startNs..<startNs)

    /** Wann ein zur Zeit [timeNs] fertiges Paket wirklich losgeht. */
    @Synchronized
    fun release(timeNs: Long): Long {
        if (maxNs == 0L) return timeNs
        while (stalls.last().last < timeNs) {
            val start = stalls.last().last + random.nextLong(50_000_000L, 250_000_000L)
            stalls += start..start + random.nextLong(maxNs / 2, maxNs + 1)
        }
        return stalls.lastOrNull { timeNs in it }?.last ?: timeNs
    }
}
