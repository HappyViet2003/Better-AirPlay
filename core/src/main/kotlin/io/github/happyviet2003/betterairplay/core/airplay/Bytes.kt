package io.github.happyviet2003.betterairplay.core.airplay

/** Sekunden zwischen 1900 (NTP) und 1970. */
internal const val NTP_EPOCH_SECONDS = 2_208_988_800L

/**
 * Zeitstempel im Format 32.32 → Nanosekunden. Der Mac zählt im Ton-Sync ab 1900, im Bildkopf nicht.
 * Ohne die Epoche laufen beide in derselben Uhr.
 */
internal fun ntpToNanos(raw: Long): Long {
    var seconds = raw ushr 32
    if (seconds >= NTP_EPOCH_SECONDS) seconds -= NTP_EPOCH_SECONDS
    val fraction = raw and 0xFFFFFFFFL
    return seconds * 1_000_000_000L + ((fraction * 1_000_000_000L) ushr 32)
}

internal fun millisToNtp(epochMillis: Long): Long =
    ((epochMillis / 1000 + NTP_EPOCH_SECONDS) shl 32) or ((epochMillis % 1000 shl 32) / 1000)

internal fun ByteArray.u8(offset: Int) = this[offset].toInt() and 0xFF

internal fun ByteArray.u16(offset: Int) = (u8(offset) shl 8) or u8(offset + 1)

internal fun ByteArray.i32(offset: Int) = (u16(offset) shl 16) or u16(offset + 2)

internal fun ByteArray.i64(offset: Int) = (i32(offset).toLong() shl 32) or (i32(offset + 4).toLong() and 0xFFFFFFFFL)

internal fun ByteArray.i32LittleEndian(offset: Int) = Integer.reverseBytes(i32(offset))

internal fun ByteArray.i64LittleEndian(offset: Int) = java.lang.Long.reverseBytes(i64(offset))

internal fun ByteArray.putU16(offset: Int, value: Int) {
    this[offset] = (value ushr 8).toByte()
    this[offset + 1] = value.toByte()
}

internal fun ByteArray.putI64(offset: Int, value: Long) {
    for (i in 0 until 8) this[offset + i] = (value ushr (56 - 8 * i)).toByte()
}
