package io.github.happyviet2003.betterairplay.core.airplay

import io.github.happyviet2003.betterairplay.core.Log
import java.security.SecureRandom
import java.util.Locale
import kotlin.concurrent.thread

/**
 * PIN-Kopplung über Verbindungen hinweg: macOS holt die PIN auf einer Verbindung und schickt die Antwort auf der nächsten.
 * Vier Ziffern sind schnell geraten, deshalb schützt vor allem die Sperre nach [MAX_FAILURES] Fehlversuchen.
 */
internal class PinPairing(
    private val identity: Identity,
    private val trustedSenders: TrustedSenders,
    private val events: EventQueue,
) {
    private var exchange: SrpPinServer? = null
    private var expiry: Thread? = null
    private var failures = 0

    /** Die letzte PIN lief ab oder wurde abgebrochen, bevor eine Antwort kam. */
    private var withdrawn = false

    /** Zeigt eine neue PIN an. False, wenn gesperrt. */
    @Synchronized
    fun begin(): Boolean {
        if (isLocked()) {
            events.post { onPinRejected(locked = true) }
            return false
        }
        clear()
        val pin = String.format(Locale.ROOT, "%04d", SecureRandom().nextInt(10_000))
        val current = SrpPinServer(pin, identity.publicKey)
        exchange = current
        withdrawn = false
        events.post { onPinChanged(pin) }
        expiry = thread(name = "airplay-pin", isDaemon = true) {
            try {
                Thread.sleep(PIN_LIFETIME_MS)
                expire(current)
            } catch (e: InterruptedException) {
                // Die PIN wurde schon anders beendet.
            }
        }
        return true
    }

    /** @return die Antwort oder null, wenn der Sender abgewiesen wird. */
    @Synchronized
    fun handle(body: ByteArray): Map<String, Any>? {
        if (exchange == null) {
            // Die eingetippte PIN kann nicht mehr passen und zählt deshalb nicht als Fehlversuch.
            if (withdrawn) {
                withdrawn = false
                return null
            }
            if (!begin()) return null
        }
        return when (val result = exchange!!.handle(PlistCodec.decode(body))) {
            is SrpPinServer.Result.Reply -> result.values
            is SrpPinServer.Result.Paired -> {
                failures = 0
                finish()
                trustedSenders.add(result.senderKey)
                Log.i("PIN-Kopplung abgeschlossen")
                result.values
            }
            SrpPinServer.Result.WrongPin -> {
                failures++
                finish()
                Log.w("Falsche PIN, Fehlversuch $failures von $MAX_FAILURES")
                val locked = failures >= MAX_FAILURES
                events.post { onPinRejected(locked) }
                null
            }
        }
    }

    /** Nimmt eine PIN zurück, auf die noch keine Antwort kam. */
    @Synchronized
    fun clear() {
        if (exchange == null) return
        withdrawn = true
        finish()
    }

    private fun finish() {
        exchange = null
        expiry?.interrupt()
        expiry = null
        events.post { onPinChanged(null) }
    }

    @Synchronized
    private fun expire(expired: SrpPinServer) {
        if (exchange === expired) clear()
    }

    private fun isLocked(): Boolean {
        if (failures < MAX_FAILURES) return false
        Log.w("PIN-Kopplung nach $MAX_FAILURES Fehlversuchen gesperrt, bis der Empfänger neu startet")
        return true
    }

    private companion object {
        const val MAX_FAILURES = 10
        const val PIN_LIFETIME_MS = 120_000L
    }
}
