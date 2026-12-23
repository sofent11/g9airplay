package dev.carbridge.demo

import kotlin.math.PI
import kotlin.math.sin

/** 660 Hz, 160 ms every two seconds, -24 dBFS peak. PCM blocks are read-only. */
object TestSignal {
    const val BLOCK_MS = 20
    const val PERIOD_MS = 2000
    const val PULSE_MS = 160
    private const val SAMPLES = 48 * BLOCK_MS
    private val silence = ByteArray(SAMPLES * 4)
    private val pulse = Array(PULSE_MS / BLOCK_MS) { block ->
        ByteArray(SAMPLES * 4).apply {
            for (i in 0 until SAMPLES) {
                val sample = block * SAMPLES + i
                // 5 ms ramps suppress clicks at both ends of each pulse.
                val gain = minOf(sample, PULSE_MS * 48 - 1 - sample, 240) / 240.0
                val value = (sin(2 * PI * 660 * sample / 48000) * 2048 * gain).toInt()
                this[i * 4] = value.toByte()
                this[i * 4 + 1] = (value shr 8).toByte()
                this[i * 4 + 2] = value.toByte()
                this[i * 4 + 3] = (value shr 8).toByte()
            }
        }
    }

    fun block(number: Long, enabled: Boolean): ByteArray {
        val index = (number % (PERIOD_MS / BLOCK_MS)).toInt()
        return if (enabled && index < pulse.size) pulse[index] else silence
    }
}
