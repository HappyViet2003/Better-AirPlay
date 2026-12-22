package io.github.happyviet2003.betterairplay.core.airplay

import io.github.happyviet2003.betterairplay.core.Log
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Nimmt Steuerverbindungen an und entscheidet, wessen Sitzung läuft. Beliebig viele Geräte dürfen verbunden sein und
 * `/info` abfragen, aber nur eines überträgt. Lebt genau von [start] bis [stop].
 */
internal class ReceiverServer(
    val config: ReceiverConfig,
    val decryptor: FairPlayKeyDecryptor,
    private val sinks: MediaSinkFactory,
    receiverEvents: ReceiverEvents,
    private val trustedSenders: TrustedSenders,
    private val bufferNs: Long,
) {
    val identity = Identity(config.identitySeed)
    val events = EventQueue(receiverEvents)
    val pin = PinPairing(identity, trustedSenders, events)
    val info = InfoResponder(config, identity)

    @Volatile private var running = true
    private val listeners = CopyOnWriteArrayList<ServerSocket>()
    private val connections = ConcurrentHashMap.newKeySet<RtspConnection>()
    private val sessionLock = Any()
    private var session: MirrorSession? = null
    private val acceptor = thread(start = false, isDaemon = true, name = "airplay-accept") { listen() }

    fun start() = acceptor.start()

    fun stop() {
        running = false
        acceptor.interrupt()
        listeners.forEach { it.closeQuietly() }
        disconnectSender()
        connections.forEach { it.close() }
        val deadline = System.nanoTime() + STOP_WAIT_MS * 1_000_000
        fun left() = ((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(1)
        acceptor.awaitEnd(left())
        connections.forEach { it.awaitEnd(left()) }
        pin.clear() // Bis hierher konnte ein Sender noch eine neue anfordern.
        events.close()
    }

    /** Trennt den Sender und bricht eine offene Kopplung ab. */
    fun disconnectSender() {
        pin.clear()
        endSession()
    }

    private fun endSession() = synchronized(sessionLock) {
        val current = session ?: return
        session = null
        current.end("vom Empfänger getrennt")
        current.owner.close()
    }

    fun isSenderAllowed(senderKey: ByteArray) = !config.pinRequired || trustedSenders.contains(senderKey)

    /** Gerade überträgt ein anderes Gerät. */
    fun isBusyFor(address: InetAddress): Boolean = synchronized(sessionLock) {
        val current = session
        current != null && current.isActive && current.sender.address != address && current.silentForMs() < ALIVE_MS
    }

    /** @return die neue Sitzung oder null, wenn ein anderer Sender gerade wirklich überträgt. */
    fun startSession(owner: RtspConnection, sender: SenderInfo, keys: SessionKeys): MirrorSession? = synchronized(sessionLock) {
        if (!running) return null
        session?.let { current ->
            // Derselbe Mac darf seine eigene, hängengebliebene Sitzung sofort ersetzen.
            if (current.isActive && current.sender.id != sender.id && current.silentForMs() < ALIVE_MS) {
                Log.i("Sitzung abgelehnt, ein anderer Sender überträgt gerade")
                return null
            }
            session = null
            current.end("neue Sitzung")
            if (current.owner !== owner) current.owner.close()
        }
        // Eine PIN, auf die niemand mehr wartet, läge sonst bis zu zwei Minuten über dem Bild.
        pin.clear()
        MirrorSession(owner, sender, keys, config, sinks, events, bufferNs).also {
            session = it
            it.start()
        }
    }

    fun onConnectionClosed(connection: RtspConnection) {
        connections.remove(connection)
    }

    private fun listen() {
        val sockets = bind() ?: return
        listeners.addAll(sockets)
        if (!running) return sockets.forEach { it.closeQuietly() }
        val port = sockets.first().localPort
        Log.i("Empfänger lauscht auf Port $port")
        events.post { onListening(port) }
        sockets.drop(1).forEach { socket -> thread(isDaemon = true, name = "airplay-accept-ipv4") { accept(socket) } }
        accept(sockets.first())
    }

    /** Versucht es, bis der Port frei ist. Kurz nach einem Neustart hält ihn oft noch die alte Instanz. */
    private fun bind(): List<ServerSocket>? {
        var attempts = 0
        while (running) {
            // Manche Geräte nehmen auf dem IPv6-Socket kein IPv4 an. Meist scheitert der zweite, dann reicht der erste.
            val sockets = listOfNotNull(tryBind("::", config.controlPort)).let { ipv6 ->
                ipv6 + listOfNotNull(tryBind("0.0.0.0", ipv6.firstOrNull()?.localPort ?: config.controlPort))
            }
            if (sockets.isNotEmpty()) return sockets
            if (++attempts == QUICK_ATTEMPTS) {
                Log.e("Port ${config.controlPort} ist belegt")
                events.post { onError("Port ${config.controlPort} ist belegt. Vermutlich läuft schon ein anderer AirPlay-Empfänger.") }
            }
            try {
                Thread.sleep(if (attempts < QUICK_ATTEMPTS) 250 else 3_000)
            } catch (e: InterruptedException) {
                return null
            }
        }
        return null
    }

    private fun tryBind(address: String, port: Int): ServerSocket? {
        val socket = ServerSocket()
        return try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(address), port))
            socket
        } catch (e: IOException) {
            socket.closeQuietly()
            null
        }
    }

    private fun accept(listener: ServerSocket) {
        while (running) {
            try {
                val socket = listener.accept()
                if (connections.size >= MAX_CONNECTIONS) {
                    Log.w("Zu viele Verbindungen, neue abgewiesen")
                    socket.closeQuietly()
                    continue
                }
                val connection = RtspConnection(this, socket)
                connections.add(connection)
                connection.start()
                if (!running) connection.close()
            } catch (e: IOException) {
                if (!running) return
                Log.w("Verbindung nicht angenommen", e)
                try {
                    Thread.sleep(200)
                } catch (e: InterruptedException) {
                    return // stop() weckt den Thread.
                }
            }
        }
    }

    private companion object {
        const val QUICK_ATTEMPTS = 12
        const val STOP_WAIT_MS = 2_000L
        const val MAX_CONNECTIONS = 16
        /** Ein lebender Sender meldet sich alle zwei bis drei Sekunden. */
        const val ALIVE_MS = 8_000L
    }
}
