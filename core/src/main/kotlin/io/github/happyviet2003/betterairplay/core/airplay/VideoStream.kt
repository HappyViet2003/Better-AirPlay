// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

import io.github.happyviet2003.betterairplay.core.Log
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import javax.crypto.Cipher
import kotlin.concurrent.thread

/**
 * Empfängt den Bildstrom: 128 Bytes Kopf, dann die Nutzlast. Liest, entschlüsselt und wandelt jedes Bild in einem
 * einzigen wiederverwendeten Puffer um.
 *
 * Der Schlüsselstrom gehört zum Stream und nicht zur Verbindung, er läuft über eine neue Verbindung hinweg weiter.
 */
internal class VideoStream(
    private val server: ServerSocket,
    private val sender: InetAddress,
    private val cipher: Cipher,
    private val sinks: MediaSinkFactory,
    private val clock: PlayoutClock,
    private val onActivity: () -> Unit,
    /** Der Strom ist von selbst zu Ende gegangen, also nicht durch [close]. */
    private val onEnded: (VideoStream, failure: Exception?) -> Unit,
) : Closeable {
    val port = server.localPort

    private val pool = FramePool()
    private val converter = AnnexBConverter()
    private val header = ByteArray(HEADER_BYTES)
    private val discard = ByteArray(16 * 1024)
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var brokenFrames = 0

    @Volatile private var client: Socket? = null
    @Volatile private var closed = false
    private val worker = thread(start = false, isDaemon = true, name = "airplay-video", priority = Thread.MAX_PRIORITY) { run() }

    fun start() = worker.start()

    override fun close() {
        closed = true
        server.closeQuietly()
        client?.closeQuietly()
        worker.awaitEnd()
    }

    private fun run() {
        var sink: VideoSink? = null
        var failure: Exception? = null
        try {
            sink = sinks.createVideoSink(clock)
            var connection = accept(timeoutMs = 0)
            while (connection != null) {
                receive(connection, sink)
                connection = accept(RECONNECT_WAIT_MS)
            }
        } catch (e: Exception) {
            if (!closed) failure = e
        } finally {
            server.closeQuietly()
            client?.closeQuietly()
            sink?.close()
        }
        if (!closed) onEnded(this, failure)
    }

    /** @return null nach Ablauf der Zeit oder nach [close]. */
    private fun accept(timeoutMs: Int): Socket? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!closed) {
            if (timeoutMs > 0) {
                server.soTimeout = ((deadline - System.nanoTime()) / 1_000_000).toInt().coerceAtLeast(1)
            }
            val socket = try {
                server.accept()
            } catch (e: SocketTimeoutException) {
                Log.i("Bildstrom: Sender hat sich nicht neu verbunden")
                return null
            }
            if (!socket.inetAddress.isSameHostAs(sender)) {
                Log.w("Bildstrom: fremde Verbindung abgewiesen")
                socket.closeQuietly()
                continue
            }
            client = socket
            if (closed) socket.closeQuietly()
            return socket
        }
        return null
    }

    private fun receive(socket: Socket, sink: VideoSink) {
        try {
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            Log.i("Bildstrom verbunden, Empfangspuffer ${socket.receiveBufferSize / 1024} KB")
            while (input.readFully(header, HEADER_BYTES)) {
                onActivity()
                val size = header.i32LittleEndian(0)
                if (size !in 0..MAX_PAYLOAD_BYTES) {
                    Log.w("Bildstrom: unmögliche Paketgröße $size")
                    return
                }
                StreamStats.bytesReceived.addAndGet(HEADER_BYTES + size.toLong())
                val complete = when (header[4].toInt()) {
                    TYPE_FRAME -> readFrame(input, size, sink)
                    TYPE_CONFIG -> readConfig(input, size, sink)
                    // Lebenszeichen (Typ 2, oft leer), Berichte (Typ 5) und Unbekanntes sind unverschlüsselt.
                    else -> skip(input, size)
                }
                if (!complete) return
            }
        } catch (e: IOException) {
            if (!closed) Log.i("Bildstrom getrennt: ${e.message}")
        } finally {
            socket.closeQuietly()
        }
    }

    private fun readFrame(input: InputStream, size: Int, sink: VideoSink): Boolean {
        if (size == 0) return true
        val frame = pool.obtain(size)
        var complete = false
        try {
            complete = input.readFully(frame.data, size)
        } finally {
            // Auch ein abgerissenes Bild zählt voll, der Sender hat es ganz verschlüsselt.
            frame.arrivalNs = System.nanoTime()
            cipher.update(frame.data, 0, size, frame.data, 0)
        }
        if (!complete) return false

        StreamStats.framesReceived.incrementAndGet()
        frame.size = converter.convert(frame.data, size)
        configure(converter.sps, converter.pps, sink)
        if (frame.size == 0 || sps == null || pps == null) {
            if (frame.size == 0 && converter.sps == null && converter.pps == null) reportBroken(size)
            frame.release()
            return true
        }
        frame.keyframe = converter.keyframe
        frame.senderTimeNs = ntpToNanos(header.i64LittleEndian(8))
        clock.onArrival(frame.senderTimeNs, frame.arrivalNs)
        sink.onFrame(frame)
        return true
    }

    private fun reportBroken(size: Int) {
        if (brokenFrames++ % 300 == 0) Log.w("Bildstrom: $brokenFrames unlesbare Bilder, zuletzt $size Bytes")
    }

    /** avcC-Datensatz: Länge und SPS ab Byte 6, danach die Anzahl der PPS und die erste PPS mit Länge. */
    private fun readConfig(input: InputStream, size: Int, sink: VideoSink): Boolean {
        if (size > MAX_CONFIG_BYTES) return skip(input, size)
        val record = ByteArray(size)
        if (!input.readFully(record, size)) return false
        try {
            val spsEnd = 8 + record.u16(6)
            val ppsStart = spsEnd + 3
            val ppsEnd = ppsStart + record.u16(spsEnd + 1)
            configure(record.copyOfRange(8, spsEnd), record.copyOfRange(ppsStart, ppsEnd), sink)
        } catch (e: IndexOutOfBoundsException) {
            Log.w("Bildstrom: Konfiguration mit $size Bytes nicht lesbar")
        }
        return true
    }

    private fun configure(newSps: ByteArray?, newPps: ByteArray?, sink: VideoSink) {
        val spsChanged = newSps != null && !newSps.contentEquals(sps)
        val ppsChanged = newPps != null && !newPps.contentEquals(pps)
        if (!spsChanged && !ppsChanged) return
        if (spsChanged) sps = newSps
        if (ppsChanged) pps = newPps
        val currentSps = sps ?: return
        val currentPps = pps ?: return
        val parsed = H264Sps.parse(currentSps)
        // Ersatzweise die Bildgröße aus dem Paketkopf.
        val width = parsed?.width ?: Float.fromBits(header.i32LittleEndian(16)).toInt()
        val height = parsed?.height ?: Float.fromBits(header.i32LittleEndian(20)).toInt()
        Log.i("Bildstrom: ${width}x$height")
        sink.onConfig(parsed?.lowLatency ?: currentSps, currentPps, width, height)
    }

    private fun skip(input: InputStream, size: Int): Boolean {
        var left = size
        while (left > 0) {
            val count = input.read(discard, 0, minOf(left, discard.size))
            if (count < 0) return false
            left -= count
        }
        return true
    }

    private companion object {
        const val HEADER_BYTES = 128
        const val TYPE_FRAME = 0
        const val TYPE_CONFIG = 1
        const val MAX_PAYLOAD_BYTES = 8 * 1024 * 1024
        const val MAX_CONFIG_BYTES = 64 * 1024
        const val RECONNECT_WAIT_MS = 3000
    }
}
