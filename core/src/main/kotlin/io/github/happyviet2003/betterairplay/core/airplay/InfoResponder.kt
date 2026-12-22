// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

/** Baut die Antwort auf `GET /info`, aus der der Sender liest, was der Empfänger kann. */
internal class InfoResponder(private val config: ReceiverConfig, private val identity: Identity) {
    fun respond(request: RtspRequest): RtspResponse {
        if (request.body.isNotEmpty()) {
            // Zuerst fragt macOS nur nach dem TXT-Eintrag: {qualifier: ["txtAirPlay"]}.
            val query = String(request.body, Charsets.ISO_8859_1)
            for ((qualifier, entry) in listOf("txtAirPlay", "txtRAOP").zip(Advertisements.forConfig(config))) {
                if (qualifier in query) return RtspResponse.plist(mapOf(qualifier to encodeTxt(entry.txt)))
            }
        }
        return RtspResponse.plist(capabilities())
    }

    private fun capabilities(): Map<String, Any> = mapOf(
        "deviceID" to config.deviceId,
        "macAddress" to config.deviceId,
        "features" to FEATURES,
        "statusFlags" to if (config.pinRequired) 68 or 0x8 else 68,
        "model" to MODEL,
        "name" to config.name,
        "sourceVersion" to SOURCE_VERSION,
        "pi" to config.pairingId,
        "pk" to identity.publicKey,
        "vv" to 2,
        "protovers" to "1.1",
        "keepAliveLowPower" to true,
        "keepAliveSendStatsAsBody" to true,
        "initialVolume" to 0.0,
        "audioFormats" to listOf(100, 101).map {
            mapOf("type" to it, "audioInputFormats" to AUDIO_FORMATS, "audioOutputFormats" to AUDIO_FORMATS)
        },
        "audioLatencies" to listOf(100, 101).map {
            mapOf("type" to it, "audioType" to "default", "inputLatencyMicros" to 0, "outputLatencyMicros" to 0)
        },
        "displays" to listOf(
            mapOf(
                "uuid" to "e0ff8a27-6738-3d56-8a16-cc53aacee925",
                "widthPhysical" to 0,
                "heightPhysical" to 0,
                "width" to config.width,
                "height" to config.height,
                "widthPixels" to config.width,
                "heightPixels" to config.height,
                "rotation" to false,
                "refreshRate" to 1.0 / config.maxFps,
                "maxFPS" to config.maxFps,
                "overscanned" to false,
                "features" to 14,
            ),
        ),
    )

    private fun encodeTxt(txt: Map<String, String>): ByteArray =
        txt.map { (key, value) -> "$key=$value".toByteArray() }
            .fold(ByteArray(0)) { all, entry -> all + entry.size.toByte() + entry }

    private companion object {
        /** Alle Bits für PCM, ALAC, AAC-LC und AAC-ELD. */
        const val AUDIO_FORMATS = 67_108_860
    }
}
