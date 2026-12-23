package dev.carbridge.core

/** Interleaved 48 kHz PCM16LE in MPEG 5.1 D order, also used by Android's C2 AAC encoder. */
object Surround51 {
    const val CHANNELS = 6
    const val STRIDE = 12
    const val CENTER = 0
    const val LEFT = 1
    const val RIGHT = 2
    const val LEFT_SURROUND = 3
    const val RIGHT_SURROUND = 4
    const val LFE = 5

    /** Keep stereo stereo inside a fixed 5.1 transport. Do not synthesize rear or height channels. */
    fun frontOnly(stereo: ByteArray): ByteArray {
        require(stereo.size % 4 == 0)
        val output = ByteArray(stereo.size * 3)
        for (i in stereo.indices step 4) stereo.copyInto(output, i * 3 + LEFT * 2, i, i + 4)
        return output
    }

    /** Fold center and the corresponding surround at -3 dB, normalize for headroom, omit LFE. */
    fun downmix(pcm: ByteArray): ByteArray {
        require(pcm.size % STRIDE == 0)
        val output = ByteArray(pcm.size / 3)
        for (i in pcm.indices step STRIDE) {
            fun sample(ch: Int): Int {
                val p = i + 2 * ch
                return (pcm[p].toInt() and 255) or (pcm[p+1].toInt() shl 8)
            }
            val center = sample(CENTER)
            for (j in 0..1) {
                val mixed = (sample(LEFT + j) * 1000 + (center + sample(LEFT_SURROUND + j)) * 707) / 2414
                val p = i / 3 + 2 * j
                output[p] = mixed.toByte()
                output[p + 1] = (mixed shr 8).toByte()
            }
        }
        return output
    }
}
