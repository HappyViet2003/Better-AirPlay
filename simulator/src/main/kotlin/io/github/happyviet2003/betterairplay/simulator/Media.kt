package io.github.happyviet2003.betterairplay.simulator

import java.nio.ByteBuffer

/** Eine Bildschleife: erstes Bild ist das Keyframe, der Rest baut darauf auf. Format siehe `tools/make-media.swift`. */
class VideoMedia(val width: Int, val height: Int, val fps: Int, val sps: ByteArray, val pps: ByteArray, val frames: List<ByteArray>)

/** Eine Tonschleife aus fertig kodierten AAC-ELD-Paketen. */
class AudioMedia(val sampleRate: Int, val channels: Int, val framesPerPacket: Int, val packets: List<ByteArray>)

object Media {
    val video1080: VideoMedia by lazy { video("1080p60.bapv") }
    val video720: VideoMedia by lazy { video("720p60.bapv") }
    val audio: AudioMedia by lazy { audio("stereo.bapa") }

    private fun video(name: String): VideoMedia {
        val data = open(name, "BAPV")
        val width = data.u16()
        val height = data.u16()
        val fps = data.u16()
        val count = data.int
        val sps = data.bytes(data.u16())
        val pps = data.bytes(data.u16())
        return VideoMedia(width, height, fps, sps, pps, List(count) { data.bytes(data.int) })
    }

    private fun audio(name: String): AudioMedia {
        val data = open(name, "BAPA")
        val sampleRate = data.int
        val channels = data.u16()
        val framesPerPacket = data.u16()
        val count = data.int
        data.bytes(data.u16()) // AudioSpecificConfig, der Empfänger leitet sie aus dem SETUP ab.
        return AudioMedia(sampleRate, channels, framesPerPacket, List(count) { data.bytes(data.u16()) })
    }

    private fun open(name: String, magic: String): ByteBuffer {
        val stream = checkNotNull(Media::class.java.getResourceAsStream("/media/$name")) { "Testmedium $name fehlt" }
        val data = ByteBuffer.wrap(stream.use { it.readBytes() })
        check(String(data.bytes(4), Charsets.US_ASCII) == magic) { "Testmedium $name hat ein falsches Format" }
        return data
    }

    private fun ByteBuffer.u16() = short.toInt() and 0xFFFF
    private fun ByteBuffer.bytes(count: Int) = ByteArray(count).also { get(it) }
}
