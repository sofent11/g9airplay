package dev.carbridge.rx

import com.shilapi.xcertplay.media.MediaCodecSupport

/** AVCDecoderConfigurationRecord from DiPlay. Downstream receives independent Annex B buffers. */
internal data class Avc(
    val width: Int, val height: Int, val profile: Int, val level: Int,
    val sps: ByteArray, val pps: ByteArray,
) {
    fun annexB(): ByteArray = start + sps + start + pps

    companion object {
        private val start = byteArrayOf(0, 0, 0, 1)

        fun parse(record: ByteArray): Avc? {
            if (record.size < 7 || record[0] != 1.toByte() || record[4].toInt() and 3 != 3) return null
            // A single set pair is what the receiver announces. Don't silently truncate extra sets.
            if (record[5].toInt() and 31 != 1) return null
            val (sps, pps) = MediaCodecSupport.avcParameterSets(record)
            if (sps.size < 5 || sps[0].toInt() and 31 != 7 || pps.size < 2 || pps[0].toInt() and 31 != 8 ||
                record[8 + sps.size].toInt() != 1) return null
            return try {
                val profile = sps[1].toInt() and 255
                val (width, height) = SpsReader(sps).dimensions(profile)
                Avc(width, height, profile, sps[3].toInt() and 255, sps, pps)
            } catch (_: IllegalArgumentException) { null }
        }
    }
}

/** Read the coded size and cropping from H.264 7.3.2.1.1 without instantiating a decoder. */
private class SpsReader(nal: ByteArray) {
    private val rbsp = ByteArray(nal.size)
    private var size = 0
    private var bit = 24 // skip profile_idc, constraints and level_idc

    init {
        var zeros = 0
        for (i in 1 until nal.size) {
            val value = nal[i]
            if (zeros == 2 && value == 3.toByte()) {
                zeros = 0
                continue
            }
            rbsp[size++] = value
            zeros = if (value == 0.toByte()) zeros + 1 else 0
        }
    }

    private fun read(): Int {
        require(bit < 8 * size)
        return (rbsp[bit / 8].toInt() ushr (7 - (bit++ % 8))) and 1
    }

    private fun ue(): Int {
        var count = 0
        while (read() == 0) require(++count <= 24)
        var value = 1
        repeat(count) { value = value * 2 + read() }
        return value - 1
    }

    private fun skipScalingList(length: Int) {
        var scale = 8
        repeat(length) {
            if (scale == 0) return
            val code = ue()
            scale = (scale + if (code % 2 == 1) (code + 1) / 2 else -code / 2) and 255
        }
    }

    fun dimensions(profile: Int): Pair<Int, Int> {
        ue() // seq_parameter_set_id
        var chroma = 1
        if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135, 144)) {
            val format = ue()
            require(format in 0..3)
            chroma = if (format == 3 && read() == 1) 0 else format
            ue(); ue(); read() // bit depths, transform bypass
            if (read() == 1) repeat(if (format == 3) 12 else 8) {
                if (read() == 1) skipScalingList(if (it < 6) 16 else 64)
            }
        }
        ue() // log2_max_frame_num_minus4
        when (ue()) {
            0 -> ue()
            1 -> {
                read(); ue(); ue()
                val offsets = ue()
                require(offsets <= 255)
                repeat(offsets) { ue() }
            }
            2 -> Unit
            else -> throw IllegalArgumentException()
        }
        ue(); read() // max_num_ref_frames, gaps_in_frame_num_value_allowed_flag
        var width = (ue() + 1) * 16
        val rows = ue() + 1
        val fields = 2 - read()
        var height = rows * fields * 16
        if (fields == 2) read()
        read() // direct_8x8_inference_flag
        if (read() == 1) {
            width -= (ue() + ue()) * if (chroma in 1..2) 2 else 1
            height -= (ue() + ue()) * fields * if (chroma == 1) 2 else 1
        }
        require(width in 1..16384 && height in 1..16384)
        return width to height
    }
}

/** iPhone time and Android monotonic time have different origins. Reset the anchor on discontinuities. */
internal class FrameTime {
    private var origin = 0L
    private var base = 0L
    private var last = Long.MIN_VALUE

    fun micros(senderNs: Long, arrivalNs: Long): Long {
        val now = arrivalNs / 1000
        val sender = senderNs / 1000
        val candidate = base + (sender - origin)
        val useSender = origin > 0 && sender > 0 && candidate > last && candidate in now - 500_000..now + 500_000
        if (!useSender) {
            base = maxOf(last + 1, now)
            origin = sender
        }
        last = if (useSender) candidate else base
        return last
    }
}
