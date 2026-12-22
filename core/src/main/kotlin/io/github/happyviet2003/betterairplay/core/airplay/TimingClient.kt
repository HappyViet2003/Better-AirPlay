// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

import io.github.happyviet2003.betterairplay.core.Log
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/**
 * Beim Spiegeln fragt der Empfänger den Sender nach der Zeit. macOS wartet darauf und bricht ohne diese Anfragen ab.
 * Die Antworten dienen nur als Lebenszeichen, den Uhrenversatz bestimmt die [PlayoutClock] aus den Bildern.
 */
internal class TimingClient(
    private val socket: DatagramSocket,
    private val sender: InetAddress,
    private val senderPort: Int,
    private val onReply: () -> Unit,
    /** Kommt nach jeder Runde, also mindestens alle drei Sekunden. */
    private val onRound: () -> Unit,
) : Closeable {
    val port = socket.localPort
    private val worker = thread(start = false, isDaemon = true, name = "airplay-timing") { run() }

    fun start() = worker.start()

    override fun close() {
        socket.close()
        worker.awaitEnd()
    }

    private fun run() {
        val request = ByteArray(32)
        request[0] = 0x80.toByte()
        request[1] = 0xD2.toByte()
        request[3] = 7
        val reply = DatagramPacket(ByteArray(128), 128)
        var answered = false
        while (!socket.isClosed) {
            try {
                if (senderPort in 1..65535) {
                    request.putI64(24, millisToNtp(System.currentTimeMillis()))
                    socket.send(DatagramPacket(request, request.size, sender, senderPort))
                }
                // Bis zur ersten Antwort schneller, denn so lange kommt kein Bild.
                val deadline = System.nanoTime() + (if (answered) 3_000 else 1_000) * 1_000_000L
                while (true) {
                    val leftMs = (deadline - System.nanoTime()) / 1_000_000
                    if (leftMs <= 0) break
                    socket.soTimeout = leftMs.toInt()
                    socket.receive(reply)
                    if (reply.address.isSameHostAs(sender)) {
                        answered = true
                        onReply()
                    }
                }
            } catch (e: SocketTimeoutException) {
                // Nächste Runde.
            } catch (e: IOException) {
                if (socket.isClosed) return
                Log.d("Zeitabgleich gestört: ${e.message}")
                Thread.sleep(500)
            }
            onRound()
        }
    }
}
