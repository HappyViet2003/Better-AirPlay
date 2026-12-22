// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

/**
 * FairPlay-Handshake einer Verbindung. Die Antworten auf fp-setup sind feste Mitschnitte,
 * nur das Entpacken des Stream-Schlüssels braucht die native Bibliothek.
 */
internal class FairPlaySession(private val decryptor: FairPlayKeyDecryptor) {
    private var keyMessage: ByteArray? = null

    fun handle(body: ByteArray): ByteArray = when (body.size) {
        16 -> phase1(body)
        164 -> phase2(body)
        else -> throw IllegalArgumentException("fp-setup mit ${body.size} Bytes")
    }

    fun unwrapKey(wrappedKey: ByteArray): ByteArray {
        val message = checkNotNull(keyMessage) { "SETUP vor fp-setup" }
        require(wrappedKey.size == 72) { "ekey mit ${wrappedKey.size} Bytes" }
        return decryptor.decrypt(message, wrappedKey).also { check(it.size == 16) { "Stream-Schlüssel mit ${it.size} Bytes" } }
    }

    private fun phase1(body: ByteArray): ByteArray {
        val mode = body.u8(14)
        require(mode in 0..3) { "Unbekannter FairPlay-Modus $mode" }
        return when (val version = body.u8(4)) {
            3 -> REPLIES_V3[mode].copyOf()
            2 -> REPLY_V2.copyOf().also { it[13] = body[14] }
            else -> throw IllegalArgumentException("Unbekannte FairPlay-Version $version")
        }
    }

    private fun phase2(body: ByteArray): ByteArray {
        // Die native Bibliothek benutzt den Modus ungeprüft als Index.
        require(body.u8(12) in 0..3) { "Unbekannter FairPlay-Modus ${body.u8(12)}" }
        keyMessage = body
        val header = PHASE2_HEADER.copyOf().also { it[4] = body[4] }
        return header + body.copyOfRange(144, 164)
    }

    private companion object {
        val PHASE2_HEADER = hexToBytes("46504c590301040000000014")

        /** Spiegeln: eine Antwort je Modus. */
        val REPLIES_V3 = arrayOf(
            hexToBytes(
                "46504c59030102000000008202000f9f3f9e0a2521dbdf312ab2bfb29e8d232b6376a8c818701d22ae93d82737feaf9db4fd" +
                "f41c2dba9d1f49caaabf6591ac1f7bc6f7e0663d21afe01565953eab81f418ceed095adb7c3d0e254909a79831d49c398297" +
                "3434facb42c63a1cd911a6fe941a8a6d4a743b46c3a7649e44c78955e49d8155009549c4e2f7a3f6d5ba",
            ),
            hexToBytes(
                "46504c5903010200000000820201cf32a25714b2524f8aa0ad7af164e37bcf4424e200047efc0ad67afcd95ded1c2730bb59" +
                "1b962ed63a9c4ded88ba8fc78de64d91ccfd5c7b56da88e31f5cceafc7431995a01665a54e1939d25b94db64b9e45d8d063e" +
                "1e6af07e9656162b0efa404275ea5a44d9591c7256b9fbe6513898b80227721988571650942ad946688a",
            ),
            hexToBytes(
                "46504c5903010200000000820202c169a352eeed35b18cdd9c58d64f16c1519a89eb5317bd0d4336cd68f638ff9d016a5b52" +
                "b7fa9216b2b65482c78444118121a2c7fed83db7119e9182aad7d18c7063e2a457555910af9e0efc76347d164043807f581e" +
                "e4fbe42ca9dedc1b5eb2a3aa3d2ecd59e7eee70b3629f22afd161d877353ddb99adc8e07006e56f850ce",
            ),
            hexToBytes(
                "46504c59030102000000008202039001e1727e0f57f9f5880db104a6257a23f5cfff1abbe1e93045251afb97eb9fc0011ebe" +
                "0f3a81df5b691d76acb2f7a5c708e3d328f56bb39dbde5f29c8a17f481487e3ae863c678325422e6f78e166d18aa7fd63625" +
                "8bce28726f661f738893ce44311e4be6c0535193e5ef72e8686233729c227d820c999445d89246c8c359",
            ),
        )

        /** Music.app: eine Antwort, Byte 13 trägt den Modus. */
        val REPLY_V2 = hexToBytes(
            "46504c59020102000000008202022f7b69e6b27ebbf0685f98547f37cecf8706996e7e6b0fb2fa712053e39483da22c783a0" +
            "72404ddd41aa3d4c6e302255aaa2da1eb477838c79d56517c3fa0154339ee3829f30f0a48f76df77117e569ef395e8e213b3" +
            "1eb670ec5a8af26afcbc8931e67ee8b9c5f2c71d78f3ef8d61f73bcc17c34023524a8b9cb1750566e6b3",
        )
    }
}
