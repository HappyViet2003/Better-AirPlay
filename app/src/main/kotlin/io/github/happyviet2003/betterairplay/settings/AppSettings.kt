package io.github.happyviet2003.betterairplay.settings

enum class Resolution(val width: Int, val height: Int) { HD(1280, 720), FULL_HD(1920, 1080), QHD(2560, 1440) }

/** Zusätzliche Verzögerung gegen WLAN-Schwankungen. */
enum class BufferMode(val millis: Int) { DIRECT(0), BALANCED(50), SMOOTH(120) }

data class AppSettings(
    val name: String,
    val startOnBoot: Boolean = true,
    val resolution: Resolution = Resolution.FULL_HD,
    val maxFps: Int = 60,
    val audioEnabled: Boolean = true,
    val pinRequired: Boolean = false,
    val bufferMode: BufferMode = BufferMode.BALANCED,
    val showStats: Boolean = false,
) {
    /** Autostart und Statistik betreffen den laufenden Empfänger nicht, alles andere gilt erst nach seinem Neustart. */
    fun sameReceiver(other: AppSettings) = copy(startOnBoot = other.startOnBoot, showStats = other.showStats) == other
}
