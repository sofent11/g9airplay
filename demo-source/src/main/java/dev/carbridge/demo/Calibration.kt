package dev.carbridge.demo

import app.ft.projection.VideoPlan
import com.shilapi.xcertplay.airplay.AudioStreamCodec
import com.shilapi.xcertplay.airplay.AudioStreamId
import dev.carbridge.core.MediaSink
import dev.carbridge.core.withSound
import dev.carbridge.rx.CarPlaySource
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.sin

/** Decrypted LPCM test packets exercise the same two stream callbacks used by wired CarPlay. */
internal class Calibration(private val audible: () -> Boolean) : AutoCloseable {
    val receiver = CarPlaySource { false }
    private val music = AudioStreamId(100, "media")
    private val guidance = AudioStreamId(101, "default")
    private val stereo = AudioStreamCodec.fromFormatBits(0x800, music.type, music.audioType)
    private val mono = AudioStreamCodec.fromFormatBits(0x40, guidance.type, guidance.audioType)
    private var ducked = false

    fun start(plan: VideoPlan, target: MediaSink, originUs: Long) {
        receiver.play(plan, target.withSound(audible))
        receiver.startStream(music, stereo, 0, originUs)
        receiver.startStream(guidance, mono, 0, originUs)
    }

    fun play(block: Long) {
        val ms = (block * TestSignal.BLOCK_MS % PERIOD).toInt()
        val prompt = ms in PROMPT
        if (ducked != prompt) {
            ducked = prompt
            receiver.onAudioDuck(prompt)
        }
        fun packet(rate: Int, channels: Int, type: Int): Pair<ByteArray, Int> {
            val frames = rate * TestSignal.BLOCK_MS / 1000
            val sample = (block * frames).toInt()
            val data = ByteBuffer.allocate(12 + frames * channels * 2).put(0x80.toByte())
                .put(type.toByte()).putShort(block.toShort()).putInt(sample).putInt(type)
            for (i in 0 until frames) {
                val time = ms + i * 1000.0 / rate
                fun tone(hz: Int, begin: Int, end: Int): Short {
                    if (time < begin || time >= end) return 0
                    val ramp = minOf(time - begin, end - time, 5.0) / 5.0
                    return (2048 * ramp * sin(2 * PI * hz * (time - begin) / 1000)).toInt().toShort()
                }
                if (channels == 1) {
                    data.putShort(if (ms < 3700) tone(880, 3000, 3650) else tone(1100, 3750, 4500))
                } else {
                    val common = when {
                        ms < 6000 -> tone(330, 2000, 5600)
                        ms < 7000 -> tone(660, 6000, 6160)
                        else -> tone(660, 7000, 7160)
                    }
                    data.putShort(if (ms < 2000) tone(440, 100, 850) else common)
                    data.putShort(if (ms < 2000) tone(550, 1100, 1850) else common)
                }
            }
            return data.array() to sample
        }
        val (mediaBytes, mediaSample) = packet(stereo.sampleRate, stereo.channels, music.type)
        val (promptBytes, promptSample) = packet(mono.sampleRate, mono.channels, guidance.type)
        receiver.onAudioRtp(music, stereo, mediaBytes, mediaSample)
        receiver.onAudioRtp(guidance, mono, promptBytes, promptSample)
    }

    override fun close() = receiver.close()

    companion object {
        const val PERIOD = 8000
        private val PROMPT = 3000 until 4500
        fun flash(ms: Long): Boolean = ms % PERIOD >= 6000 && ms % 1000 < 160
        fun cue(ms: Long, enabled: Boolean): TestCue {
            if (!enabled) return if (flash(ms)) TestCue.MUTED_FLASH else TestCue.MUTED
            return when ((ms % PERIOD).toInt()) {
                in 0..999 -> TestCue.LEFT
                in 1000..1999 -> TestCue.RIGHT
                in 2000..2999 -> TestCue.STEREO
                in PROMPT -> TestCue.GUIDANCE
                in 4500..5999 -> TestCue.RESTORE
                else -> if (flash(ms)) TestCue.FLASH else TestCue.SYNC
            }
        }
    }
}
