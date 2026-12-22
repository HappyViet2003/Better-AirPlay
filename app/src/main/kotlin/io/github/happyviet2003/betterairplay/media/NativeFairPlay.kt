package io.github.happyviet2003.betterairplay.media

import io.github.happyviet2003.betterairplay.core.airplay.FairPlayKeyDecryptor

/** Entpackt den Stream-Schlüssel mit der nativen Bibliothek "playfair". */
object NativeFairPlay : FairPlayKeyDecryptor {
    init {
        System.loadLibrary("playfair")
    }

    // playfair arbeitet mit globalen Tabellen, deshalb nie zwei Aufrufe gleichzeitig.
    @Synchronized
    override fun decrypt(keyMessage: ByteArray, wrappedKey: ByteArray): ByteArray =
        requireNotNull(nativeDecrypt(keyMessage, wrappedKey)) {
            "FairPlay-Nachricht ungültig (${keyMessage.size} und ${wrappedKey.size} Bytes)"
        }

    private external fun nativeDecrypt(keyMessage: ByteArray, wrappedKey: ByteArray): ByteArray?
}
