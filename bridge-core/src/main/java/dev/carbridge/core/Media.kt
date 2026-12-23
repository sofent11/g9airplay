package dev.carbridge.core

import app.ft.projection.CarTouch
import app.ft.projection.VideoPlan

/** Incremental phone updates are merged before delivery. The bounded JPEG is immutable after publication. */
data class NowPlaying(
    val title: String, val artist: String = "", val album: String = "",
    val durationMs: Long = 0, val positionMs: Long = 0, val playing: Boolean = false,
    val cover: ByteArray? = null
)

/** The source supplies encoded AVC. Each access unit is transferred once to the sink. */
interface MediaSink {
    /** null clears a previous track without pausing the audio transport. */
    fun nowPlaying(track: NowPlaying?) {}
    fun configure(bytes: ByteArray)
    fun frame(data: ByteArray, key: Boolean, ptsUs: Long)
    /** PCM16LE stereo at 48 kHz. PTS is the first sample on the same monotonic clock as video. */
    fun audio(pcm: ByteArray, ptsUs: Long)
    /** Only verified six-channel PCM in Surround51 order. Stereo sinks stay usable across reconnects. */
    fun audio51(pcm: ByteArray, ptsUs: Long) = audio(Surround51.downmix(pcm), ptsUs)
}

/** Mute owned PCM blocks without interrupting the audio clock or duplicating the video path. */
fun MediaSink.withSound(enabled: () -> Boolean): MediaSink = object : MediaSink by this {
    override fun audio(pcm: ByteArray, ptsUs: Long) {
        if (!enabled()) pcm.fill(0)
        this@withSound.audio(pcm, ptsUs)
    }

    override fun audio51(pcm: ByteArray, ptsUs: Long) {
        if (!enabled()) pcm.fill(0)
        this@withSound.audio51(pcm, ptsUs)
    }
}

enum class MediaKey { PREVIOUS, NEXT, PLAY, PAUSE, TOGGLE }

/** Control callbacks run on main. Media delivery may use separate audio and video threads. */
interface ProjectionSource : AutoCloseable {
    fun play(plan: VideoPlan, sink: MediaSink)
    fun pause()
    fun requestKeyframe()
    fun touch(event: CarTouch)
    /** True only when a live source accepted the command for delivery. */
    fun mediaKey(key: MediaKey): Boolean = false
}
