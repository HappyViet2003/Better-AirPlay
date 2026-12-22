package io.github.happyviet2003.betterairplay.core.airplay

/** AirPlay-Empfänger für die Bildschirmspiegelung eines Macs. */
class AirPlayReceiver(
    private val config: ReceiverConfig,
    private val decryptor: FairPlayKeyDecryptor,
    private val sinks: MediaSinkFactory,
    private val events: ReceiverEvents,
    private val trustedSenders: TrustedSenders,
    /** Pufferzeit für die [PlayoutClock] jeder Sitzung. */
    private val bufferNs: Long,
) {
    private var server: ReceiverServer? = null

    @Synchronized
    fun start() {
        if (server != null) return
        server = ReceiverServer(config, decryptor, sinks, events, trustedSenders, bufferNs).also { it.start() }
    }

    /** Beendet Sitzung und Server, wartet kurz auf die Threads. Mehrfachaufruf erlaubt. */
    @Synchronized
    fun stop() {
        server?.stop()
        server = null
    }

    /** Trennt nur den aktuellen Sender, der Server läuft weiter. */
    @Synchronized
    fun disconnectSender() {
        server?.disconnectSender()
    }
}
