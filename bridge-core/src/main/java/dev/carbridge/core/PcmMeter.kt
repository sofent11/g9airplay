package dev.carbridge.core

import kotlin.math.abs

/** Per-format signal statistics. A nonzero sample does not guarantee audible sound. */
data class PcmLevel(
    val peaks: List<Int>,
    val blocks: Long,
    val nonzeroBlocks: Long,
    val trailingZeroMs: Long,
)

/** Caller serializes capture and snapshot. Never retain audio buffers or identify a song. */
class PcmMeter {
    private var peaks = IntArray(0)
    private var rate = 0
    private var blocks = 0L
    private var nonzero = 0L
    private var zeroFrames = 0L

    fun accept(pcm: ByteArray, channels: Int, sampleRate: Int) {
        if (channels !in 1..8 || sampleRate <= 0 || pcm.isEmpty() || pcm.size % (channels * 2) != 0) return
        if (channels != peaks.size || rate != sampleRate) {
            peaks = IntArray(channels)
            rate = sampleRate
            blocks = 0
            nonzero = 0
            zeroFrames = 0
        }
        var peak = 0
        var i = 0
        var channel = 0
        while (i < pcm.size) {
            val value = abs((pcm[i].toInt() and 255) or (pcm[i + 1].toInt() shl 8))
            if (value > peaks[channel]) peaks[channel] = value
            if (value > peak) peak = value
            if (++channel == channels) channel = 0
            i += 2
        }
        blocks++
        if (peak == 0) zeroFrames += pcm.size / (2 * channels)
        else {
            nonzero++
            zeroFrames = 0
        }
    }

    fun snapshot(): PcmLevel? = if (blocks == 0L) null else
        PcmLevel(peaks.toList(), blocks, nonzero, zeroFrames * 1000 / rate)
}
