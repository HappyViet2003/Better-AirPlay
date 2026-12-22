package io.github.happyviet2003.betterairplay.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class NetworkState(val label: String, val ip: String)

data class ReceiverStatus(
    /** Der Server nimmt Verbindungen an. */
    val listening: Boolean = false,
    /** Name in der Liste des Macs. Null, solange die Anmeldung im Netz noch läuft. */
    val visibleName: String? = null,
    /** Null = kein Netz. */
    val network: NetworkState? = null,
    val connected: Boolean = false,
    val senderName: String = "",
    val videoActive: Boolean = false,
    val audioActive: Boolean = false,
    val pin: String? = null,
    val error: String? = null,
)

/** Gemeinsamer Zustand von Dienst und Oberfläche, beide laufen im selben Prozess. */
object ReceiverState {
    private val mutableStatus = MutableStateFlow(ReceiverStatus())
    val status: StateFlow<ReceiverStatus> = mutableStatus.asStateFlow()

    /** Messwerte der letzten Sekunde, null ohne Übertragung. */
    val stats = MutableStateFlow<StatsSnapshot?>(null)

    val mainVisible = MutableStateFlow(false)

    /** Sichtbare Seiten der App außer der Startseite. Nur vom Haupt-Thread. */
    var menuScreens = 0

    fun update(change: (ReceiverStatus) -> ReceiverStatus) = mutableStatus.update(change)
}
