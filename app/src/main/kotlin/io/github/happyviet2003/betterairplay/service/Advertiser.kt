// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.service

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import io.github.happyviet2003.betterairplay.core.Log
import io.github.happyviet2003.betterairplay.core.airplay.Advertisement
import io.github.happyviet2003.betterairplay.core.airplay.Advertisements
import io.github.happyviet2003.betterairplay.core.airplay.ReceiverConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Macht den Empfänger per mDNS im Netz sichtbar. */
class Advertiser(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)

    // Ohne diese Sperre verwirft der WLAN-Chip im Stromsparmodus die Anfragen des Macs.
    private val multicastLock = context.applicationContext.getSystemService(WifiManager::class.java)
        .createMulticastLock("BetterAirPlay:mdns")
        .apply { setReferenceCounted(false) }

    /**
     * Wirbt, bis die Coroutine abgebrochen wird, und kehrt erst zurück, wenn alles abgemeldet ist. Sonst stößt die
     * nächste Anmeldung mit der alten zusammen und das Gerät erscheint als "Name (2)".
     */
    suspend fun advertise(config: ReceiverConfig, port: Int, onVisible: (name: String) -> Unit, onFailing: () -> Unit): Nothing {
        val active = mutableListOf<Registration>()
        try {
            multicastLock.acquire()
            val nameAttempts = IntArray(Advertisements.forConfig(config).size)
            var pending = nameAttempts.indices.toList()
            var round = 0
            while (true) {
                // Nacheinander, weil mdnsd gleichzeitige Anmeldungen teils verwirft.
                pending = pending.filterNot { index ->
                    val advertisement = Advertisements.forConfig(config, nameAttempts[index])[index]
                    val registration = Registration().also { active += it }
                    val name = register(advertisement, port, registration)
                    if (name == null) {
                        active -= registration
                        unregister(registration)
                        // Android 14 meldet einen vergebenen Namen nur als internen Fehler.
                        if (registration.errorCode != NsdManager.FAILURE_ALREADY_ACTIVE) nameAttempts[index]++
                    } else if (advertisement.serviceType.startsWith("_airplay")) {
                        onVisible(name)
                    }
                    name != null
                }
                if (pending.isEmpty()) awaitCancellation()
                // Ohne _raop findet der Mac den Fernseher trotzdem.
                val hidden = pending.any { Advertisements.forConfig(config)[it].serviceType.startsWith("_airplay") }
                if (round == RETRY_DELAYS_MS.size && hidden) onFailing()
                delay(RETRY_DELAYS_MS.getOrElse(round++) { SLOW_RETRY_MS })
            }
        } finally {
            withContext(NonCancellable) { active.forEach { unregister(it) } }
            multicastLock.release()
        }
    }

    /** @return der tatsächlich vergebene Name oder null bei einem Fehler. */
    private suspend fun register(advertisement: Advertisement, port: Int, registration: Registration): String? {
        try {
            val info = NsdServiceInfo().apply {
                serviceName = advertisement.instanceName
                serviceType = advertisement.serviceType
                setPort(port)
                advertisement.txt.forEach { (key, value) -> setAttribute(key, value) }
            }
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration)
        } catch (e: IllegalArgumentException) {
            Log.w("mDNS ${advertisement.serviceType}: Eintrag abgelehnt", e)
            return null
        }
        val name = withTimeoutOrNull(CALLBACK_TIMEOUT_MS) { registration.name.await() }
        if (name == null) {
            Log.w("mDNS ${advertisement.serviceType}: Anmeldung gescheitert, Code ${registration.errorCode}")
        } else {
            Log.i("mDNS ${advertisement.serviceType}: angemeldet als \"$name\"")
        }
        return name
    }

    private suspend fun unregister(registration: Registration) {
        if (registration.gone.isCompleted) return
        try {
            nsd.unregisterService(registration)
        } catch (_: IllegalArgumentException) {
            return // Wurde nie angenommen, also kommt auch keine Bestätigung.
        }
        withTimeoutOrNull(CALLBACK_TIMEOUT_MS) { registration.gone.await() }
    }

    private class Registration : NsdManager.RegistrationListener {
        val name = CompletableDeferred<String?>()
        val gone = CompletableDeferred<Unit>()
        @Volatile var errorCode: Int? = null

        override fun onServiceRegistered(info: NsdServiceInfo) {
            name.complete(info.serviceName)
        }

        override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
            errorCode = code
            name.complete(null)
            gone.complete(Unit)
        }

        override fun onServiceUnregistered(info: NsdServiceInfo) {
            gone.complete(Unit)
        }

        override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {
            gone.complete(Unit)
        }
    }

    private companion object {
        val RETRY_DELAYS_MS = longArrayOf(1_000, 3_000, 6_000)
        const val SLOW_RETRY_MS = 30_000L
        const val CALLBACK_TIMEOUT_MS = 5_000L
    }
}
