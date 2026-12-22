package io.github.happyviet2003.betterairplay.service

import io.github.happyviet2003.betterairplay.core.airplay.StreamStats
import java.util.Locale
import kotlin.math.roundToInt

data class StatsSnapshot(
    val fpsReceived: Int,
    val fpsRendered: Int,
    val dropped: Long,
    val skipped: Long,
    val decodeMs: Float,
    val latencyMs: Float,
    val audioOffsetMs: Float,
    val audioLost: Long,
    val decoderQueue: Int,
    val width: Int,
    val height: Int,
    val codec: String,
    val lowLatency: Boolean,
    val megabitsPerSecond: Float,
    val displayHz: Float,
) {
    /** Feste Schlüssel, der automatische Selbsttest liest diese Zeile aus Logcat. */
    fun logLine(): String = String.format(
        Locale.ROOT,
        "STATS fps_in=%d fps_out=%d dropped=%d skipped=%d decode_ms=%.1f latency_ms=%.1f av_ms=%.1f " +
            "audio_lost=%d queue=%d size=%dx%d decoder=%s low_latency=%b mbit=%.2f display_hz=%.2f",
        fpsReceived, fpsRendered, dropped, skipped, decodeMs, latencyMs, audioOffsetMs,
        audioLost, decoderQueue, width, height, codec.ifEmpty { "-" }, lowLatency, megabitsPerSecond, displayHz,
    )
}

/** Bildet aus den laufenden Zählern Werte pro Sekunde. */
class StatsSampler(private var lastNs: Long) {
    private var lastReceived = StreamStats.framesReceived.get()
    private var lastRendered = StreamStats.framesRendered.get()
    private var lastBytes = StreamStats.bytesReceived.get()

    fun sample(nowNs: Long, displayHz: Float): StatsSnapshot {
        val seconds = (nowNs - lastNs) / 1e9f
        lastNs = nowNs
        val received = StreamStats.framesReceived.get()
        val rendered = StreamStats.framesRendered.get()
        val bytes = StreamStats.bytesReceived.get()
        val snapshot = StatsSnapshot(
            fpsReceived = (delta(received, lastReceived) / seconds).roundToInt(),
            fpsRendered = (delta(rendered, lastRendered) / seconds).roundToInt(),
            dropped = StreamStats.framesDropped.get(),
            skipped = StreamStats.framesSkipped.get(),
            decodeMs = StreamStats.decodeMs,
            latencyMs = StreamStats.latencyMs,
            audioOffsetMs = StreamStats.audioOffsetMs,
            audioLost = StreamStats.audioLost.get(),
            decoderQueue = StreamStats.decoderQueue,
            width = StreamStats.width,
            height = StreamStats.height,
            codec = StreamStats.codecName,
            lowLatency = StreamStats.lowLatency,
            megabitsPerSecond = delta(bytes, lastBytes) * 8 / seconds / 1e6f,
            displayHz = displayHz,
        )
        lastReceived = received
        lastRendered = rendered
        lastBytes = bytes
        return snapshot
    }

    /** Zu Beginn einer Sitzung springen die Zähler auf null zurück. */
    private fun delta(now: Long, last: Long) = if (now >= last) now - last else now
}
