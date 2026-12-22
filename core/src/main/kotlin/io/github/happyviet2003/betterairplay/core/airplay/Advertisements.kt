// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

/** Ein mDNS-Eintrag, den die App per NsdManager veröffentlicht. */
data class Advertisement(val instanceName: String, val serviceType: String, val txt: Map<String, String>)

object Advertisements {
    private const val MAX_NAME_BYTES = 63

    /** Liefert `_airplay._tcp` und `_raop._tcp`. [attempt] > 0 nach einem Namenskonflikt. */
    fun forConfig(config: ReceiverConfig, attempt: Int = 0): List<Advertisement> {
        // Android 14 vergleicht Instanznamen über alle Diensttypen hinweg, der Gerätename kann also schon vergeben sein.
        val suffix = when {
            attempt <= 0 -> ""
            attempt == 1 -> " (AirPlay)"
            else -> " (AirPlay $attempt)"
        }
        val name = config.name.filterNot { it.isISOControl() }.trim().ifEmpty { "Better AirPlay" }
        val prefix = config.deviceId.replace(":", "").uppercase() + "@"
        val publicKey = Identity(config.identitySeed).publicKey.toHex()
        return listOf(
            Advertisement(fit("", name, suffix), "_airplay._tcp", airplayTxt(config, publicKey)),
            Advertisement(fit(prefix, name, suffix), "_raop._tcp", raopTxt(config, publicKey)),
        )
    }

    private fun airplayTxt(config: ReceiverConfig, publicKey: String) = linkedMapOf(
        "deviceid" to config.deviceId,
        "features" to FEATURES_TXT,
        "flags" to "0x4",
        "model" to MODEL,
        "pi" to config.pairingId,
        "pk" to publicKey,
        "pw" to config.pinRequired.toString(),
        "srcvers" to SOURCE_VERSION,
        "vv" to "2",
    )

    private fun raopTxt(config: ReceiverConfig, publicKey: String) = linkedMapOf(
        "am" to MODEL,
        "cn" to "0,1,2,3",
        "da" to "true",
        "et" to "0,3,5",
        "ft" to FEATURES_TXT,
        "md" to "0,1,2",
        "pk" to publicKey,
        "pw" to config.pinRequired.toString(),
        "sf" to if (config.pinRequired) "0x8c" else "0x4",
        "sv" to "false",
        "tp" to "UDP",
        "vn" to "65537",
        "vs" to SOURCE_VERSION,
        "vv" to "2",
    )

    /** Kürzt den Namen (nie Präfix oder Zusatz) auf die 63 Bytes, die DNS-SD erlaubt. */
    private fun fit(prefix: String, name: String, suffix: String): String {
        var end = name.length
        while (end > 0 && (prefix + name.substring(0, end) + suffix).toByteArray().size > MAX_NAME_BYTES) {
            end = name.offsetByCodePoints(end, -1)
        }
        return prefix + name.substring(0, end).trim() + suffix
    }
}

internal const val MODEL = "AppleTV5,3"
internal const val SOURCE_VERSION = "220.68"
/** Niedrige und hohe 32 Bit, wie sie im TXT-Eintrag stehen. */
private const val FEATURES_TXT = "0x5A7FFFF7,0x1E"
internal const val FEATURES = 0x1E5A7FFFF7L
