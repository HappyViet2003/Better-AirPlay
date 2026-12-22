package io.github.happyviet2003.betterairplay.core.airplay

import java.util.concurrent.atomic.AtomicLong

/** Laufende Messwerte der Übertragung für die Statistik-Anzeige und den Selbsttest. */
object StreamStats {
    val framesReceived = AtomicLong()
    val framesDecoded = AtomicLong()
    val framesRendered = AtomicLong()
    /** Dekodiert, aber wegen Verspätung nicht angezeigt. */
    val framesSkipped = AtomicLong()
    /** Vor dem Dekodieren verloren (Speichergrenze, Decoder-Neustart). */
    val framesDropped = AtomicLong()
    val bytesReceived = AtomicLong()
    val audioPackets = AtomicLong()
    val audioLost = AtomicLong()

    @Volatile var width = 0
    @Volatile var height = 0
    @Volatile var codecName = ""
    @Volatile var lowLatency = false
    /** Geglättet: Ankunft bis Ausgabe des Decoders. */
    @Volatile var decodeMs = 0f
    /** Geglättet: Ankunft bis geplante Anzeige. */
    @Volatile var latencyMs = 0f
    /** Ton minus Bild, positiv = Ton zu spät. */
    @Volatile var audioOffsetMs = 0f
    @Volatile var decoderQueue = 0

    fun reset() {
        listOf(framesReceived, framesDecoded, framesRendered, framesSkipped, framesDropped, bytesReceived, audioPackets, audioLost)
            .forEach { it.set(0) }
        width = 0; height = 0; codecName = ""; lowLatency = false
        decodeMs = 0f; latencyMs = 0f; audioOffsetMs = 0f; decoderQueue = 0
    }
}
