package dev.carbridge

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.carbridge.core.SpeakerTest
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assume.assumeTrue
import org.junit.Test

/** SDK emulator only. Change receiver initialization independently of the bundled ADTS bytes.
 * Record how this decoder handles a mismatch. Other sinks can legitimately behave differently.
 * No AudioTrack, phone input, pairing or car connection is involved. */
class AacSinkTest {
    @Test fun compareStereoAndStreamSpecificConfig() {
        assumeTrue(Build.HARDWARE == "ranchu")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        File(context.cacheDir, "aac-sink.txt").bufferedWriter().use { report ->
            for (test in SpeakerTest.entries.filterNot { it.isAc3 }) {
                val adts = context.assets.open("speakers/${test.name}.aac").use { it.readBytes() }
                val layout = ((adts[2].toInt() and 1) shl 2) or ((adts[3].toInt() and 255) ushr 6)
                check(layout == test.adtsConfiguration)
                for (channels in setOf(2, test.channels)) for (config in setOf(2, layout)) {
                    val mime = MediaFormat.MIMETYPE_AUDIO_AAC
                    val format = MediaFormat.createAudioFormat(mime, 48_000, channels).apply {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_IS_ADTS, 1)
                        // AudioSpecificConfig for AAC-LC, 48 kHz, selected channelConfiguration.
                        setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0x11, (0x80 or (config shl 3)).toByte())))
                    }
                    val decoder = MediaCodec.createDecoderByType(mime)
                    try {
                        decoder.configure(format, null, null, 0)
                        decoder.start()
                        val result = decoder.measure(adts)
                        report.appendLine("${test.name} ${decoder.name} declared=$channels config=$config $result")
                        if (channels == test.channels && config == layout) {
                            check(result.channels == test.channels && result.peak > 600 && result.samples > 0)
                        }
                    } finally {
                        decoder.release()
                    }
                }
            }
        }
    }

    private data class Pcm(val inputs: Int, val samples: Long, val channels: Int, val peak: Int)

    private fun MediaCodec.measure(adts: ByteArray): Pcm {
        val info = MediaCodec.BufferInfo()
        val deadline = SystemClock.elapsedRealtime() + 30_000
        var offset = 0
        var inputs = 0
        var ended = false
        var samples = 0L
        var channels = 0
        var peak = 0
        while (SystemClock.elapsedRealtime() < deadline) {
            val input = if (ended) -1 else dequeueInputBuffer(1_000)
            if (input >= 0) {
                val pts = inputs * 1024_000_000L / 48_000
                if (offset == adts.size) {
                    queueInputBuffer(input, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    ended = true
                } else {
                    fun byte(i: Int) = adts[offset + i].toInt() and 255
                    check(byte(0) == 255 && byte(1) and 0xf7 == 0xf1)
                    val size = ((byte(3) and 3) shl 11) or (byte(4) shl 3) or (byte(5) ushr 5)
                    check(size in 7..(adts.size - offset))
                    checkNotNull(getInputBuffer(input)).put(adts, offset, size)
                    queueInputBuffer(input, 0, size, pts, 0)
                    offset += size
                    inputs++
                }
            }
            val output = dequeueOutputBuffer(info, 1_000)
            if (output < 0) continue
            if (info.size > 0) {
                val actual = getOutputFormat(output)
                channels = actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                check(actual.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 48_000)
                check(actual.getInteger(MediaFormat.KEY_PCM_ENCODING, 2) == AudioFormat.ENCODING_PCM_16BIT)
                val pcm = checkNotNull(getOutputBuffer(output)).order(ByteOrder.nativeOrder()).asShortBuffer()
                samples += pcm.remaining()
                while (pcm.hasRemaining()) peak = maxOf(peak, abs(pcm.get().toInt()))
            }
            releaseOutputBuffer(output, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                check(ended)
                return Pcm(inputs, samples, channels, peak)
            }
        }
        error("Timed out waiting for AAC end of stream")
    }
}
