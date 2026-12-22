package io.github.happyviet2003.betterairplay.core.airplay

import java.io.Closeable
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Öffnet die Medien-Sockets einer Sitzung: bevorzugt auf festen Ports, sonst auf einem freien. Gebunden wird in der
 * Adressfamilie, über die der Sender schon verbunden ist, denn nicht jedes Gerät nimmt auf einem IPv6-Socket auch IPv4 an.
 */
internal class MediaSockets(localAddress: InetAddress, private val firstPort: Int) {
    private val wildcard = InetAddress.getByAddress(ByteArray(localAddress.address.size))

    fun video(): ServerSocket {
        val server = tcp(0, VIDEO_BUFFER_BYTES)
        if (server.receiveBufferSize >= MIN_VIDEO_BUFFER_BYTES) return server
        // Der Kernel hat den Wunsch gedeckelt. Ohne feste Größe wächst der Puffer von selbst weiter als dieser Deckel.
        server.close()
        return tcp(0)
    }

    fun event(): ServerSocket = tcp(1)
    fun timing(): DatagramSocket = udp(2)
    fun audio(): DatagramSocket = udp(3).apply { receiveBufferSize = AUDIO_BUFFER_BYTES }
    fun audioControl(): DatagramSocket = udp(4)

    private fun tcp(index: Int, receiveBuffer: Int? = null): ServerSocket = open(index) { address ->
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            // Vor dem Binden, damit das TCP-Fenster schon beim Verbindungsaufbau dazu passt.
            if (receiveBuffer != null) server.receiveBufferSize = receiveBuffer
            server.bind(address, 4)
            server
        } catch (e: IOException) {
            server.close()
            throw e
        }
    }

    private fun udp(index: Int): DatagramSocket = open(index) { address -> DatagramSocket(address) }

    private fun <T> open(index: Int, bind: (InetSocketAddress) -> T): T {
        if (firstPort > 0) {
            try {
                return bind(InetSocketAddress(wildcard, firstPort + index))
            } catch (e: IOException) {
                // belegt
            }
        }
        return bind(InetSocketAddress(wildcard, 0))
    }

    private companion object {
        const val VIDEO_BUFFER_BYTES = 4 * 1024 * 1024
        const val MIN_VIDEO_BUFFER_BYTES = 1024 * 1024
        const val AUDIO_BUFFER_BYTES = 256 * 1024
    }
}

/** Bei IPv6 darf derselbe Mac mit mehreren Adressen auftreten, dort lässt sich ein Fremder so nicht erkennen. */
internal fun InetAddress.isSameHostAs(other: InetAddress) = this !is Inet4Address || other !is Inet4Address || this == other

internal fun Closeable.closeQuietly() {
    try {
        close()
    } catch (e: IOException) {
        // Beim Aufräumen egal.
    }
}

/** Wartet kurz auf den Thread, außer er räumt gerade selbst auf. */
internal fun Thread.awaitEnd(timeoutMs: Long = 1500) {
    if (this !== Thread.currentThread()) join(timeoutMs)
}
