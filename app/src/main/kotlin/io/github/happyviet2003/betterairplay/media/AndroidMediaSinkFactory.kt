package io.github.happyviet2003.betterairplay.media

import android.content.Context
import android.media.AudioManager
import io.github.happyviet2003.betterairplay.core.airplay.AudioFormatInfo
import io.github.happyviet2003.betterairplay.core.airplay.AudioSink
import io.github.happyviet2003.betterairplay.core.airplay.MediaSinkFactory
import io.github.happyviet2003.betterairplay.core.airplay.PlayoutClock
import io.github.happyviet2003.betterairplay.core.airplay.VideoSink

class AndroidMediaSinkFactory(private val context: Context) : MediaSinkFactory {
    override fun createVideoSink(clock: PlayoutClock): VideoSink = AndroidVideoSink(context, clock)
    override fun createAudioSink(format: AudioFormatInfo, clock: PlayoutClock): AudioSink =
        AndroidAudioSink(format, clock, context.getSystemService(AudioManager::class.java))
}
