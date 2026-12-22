package io.github.happyviet2003.betterairplay.core.airplay

import java.io.Closeable
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** macOS verlangt einen Ereigniskanal. Vom Empfänger gibt es nichts zu melden, also wird nur angenommen und geleert. */
internal class EventChannel(private val server: ServerSocket) : Closeable {
    val port = server.localPort
    @Volatile private var client: Socket? = null
    private val worker = thread(start = false, isDaemon = true, name = "airplay-event") { run() }

    fun start() = worker.start()

    override fun close() {
        server.closeQuietly()
        client?.closeQuietly()
        worker.awaitEnd()
    }

    private fun run() {
        val buffer = ByteArray(1024)
        while (!server.isClosed) {
            try {
                server.accept().use { socket ->
                    client = socket
                    if (server.isClosed) return
                    val input = socket.getInputStream()
                    while (input.read(buffer) >= 0) Unit
                }
            } catch (e: IOException) {
                // Verbindung oder Server geschlossen, die Schleife entscheidet.
            }
        }
    }
}
