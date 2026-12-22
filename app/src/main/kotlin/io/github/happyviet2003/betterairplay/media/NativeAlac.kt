// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.media

import java.nio.ByteBuffer

/** ALAC-Decoder von Apple. Nur von einem Thread benutzen, am Ende [close] rufen. */
internal class NativeAlac(sampleRate: Int, channels: Int, framesPerPacket: Int) : AutoCloseable {
    private var handle = nativeInit(magicCookie(sampleRate, channels, framesPerPacket))

    init {
        require(handle != 0L) { "ALAC $sampleRate Hz, $channels Kanäle, $framesPerPacket Samples nicht unterstützt" }
    }

    /** Dekodiert nach [pcm] (mindestens framesPerPacket * channels) und liefert die Samples je Kanal, -1 bei Fehler. */
    fun decode(packet: ByteArray, pcm: ShortArray): Int = nativeDecode(handle, packet, pcm)

    override fun close() {
        nativeRelease(handle)
        handle = 0
    }

    private external fun nativeInit(cookie: ByteArray): Long
    private external fun nativeDecode(handle: Long, packet: ByteArray, pcm: ShortArray): Int
    private external fun nativeRelease(handle: Long)

    private companion object {
        init {
            System.loadLibrary("alac")
        }

        /** ALACSpecificConfig, Big Endian. AirPlay legt alles außer Rate, Kanälen und Blocklänge fest. */
        fun magicCookie(sampleRate: Int, channels: Int, framesPerPacket: Int): ByteArray =
            ByteBuffer.allocate(24)
                .putInt(framesPerPacket)
                .put(0) // Version
                .put(16) // Bits
                .put(40).put(10).put(14) // pb, mb, kb
                .put(channels.toByte())
                .putShort(255) // maxRun
                .putInt(0).putInt(0) // größtes Paket, Bitrate: unbekannt
                .putInt(sampleRate)
                .array()
    }
}
