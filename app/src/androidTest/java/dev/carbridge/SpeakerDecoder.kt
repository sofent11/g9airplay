package dev.carbridge

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import dev.carbridge.core.SpeakerTest
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs

/** Decode the TS received by the simulated car. No AudioTrack or physical audio output. */
internal fun verifyAndroidSweep(capture: File, format: SpeakerTest) {
    val extractor = MediaExtractor()
    try {
        capture.inputStream().use { extractor.setDataSource(it.fd) }
        val mime = MediaFormat.MIMETYPE_AUDIO_AAC
        val track = (0 until extractor.trackCount).single {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == mime
        }
        extractor.selectTrack(track)
        val decoder = MediaCodec.createDecoderByType(mime)
        try {
            decoder.configure(extractor.getTrackFormat(track), null, null, 0)
            decoder.start()
            decoder.checkTones(extractor, format.channels)
        } finally {
            decoder.release()
        }
    } finally {
        extractor.release()
    }
}

private fun MediaCodec.checkTones(extractor: MediaExtractor, channels: Int) {
    val info = MediaCodec.BufferInfo()
    val energy = Array(channels) { LongArray(channels) }
    val deadline = SystemClock.elapsedRealtime() + 30_000
    var ended = false
    var lastPts = Long.MIN_VALUE
    var frame = 0
    var firstTone = -1
    while (true) {
        check(SystemClock.elapsedRealtime() < deadline) { "AAC decoder timed out" }
        val input = if (ended) -1 else dequeueInputBuffer(3_000)
        if (input >= 0) {
            val size = extractor.readSampleData(requireNotNull(getInputBuffer(input)), 0)
            if (size < 0) {
                queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                ended = true
            } else {
                check(extractor.sampleTime > lastPts)
                lastPts = extractor.sampleTime
                queueInputBuffer(input, 0, size, lastPts, 0)
                extractor.advance()
            }
        }
        val index = dequeueOutputBuffer(info, 3_000)
        if (index < 0) continue
        if (info.size > 0) {
            // On these Android images the extractor says 7 for configuration 7. Check actual PCM.
            val pcm = getOutputFormat(index)
            check(pcm.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == channels)
            check(pcm.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 48_000)
            check(pcm.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) == AudioFormat.ENCODING_PCM_16BIT)
            val samples = requireNotNull(getOutputBuffer(index)).order(ByteOrder.nativeOrder()).asShortBuffer()
            check(samples.remaining() % channels == 0)
            while (samples.hasRemaining()) {
                for (ch in 0 until channels) {
                    val value = samples.get().toInt()
                    if (firstTone < 0 && abs(value) >= 600) firstTone = frame
                    if (firstTone < 0) continue
                    // Test slots last 2.048 s. The first note starts 300 ms into each slot.
                    val slot = (frame - firstTone + 14_400) / 98_304
                    if (slot < channels) energy[slot][ch] += value.toLong() * value
                }
                frame++
            }
        }
        releaseOutputBuffer(index, false)
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
    }
    // Android PCM orders back speakers before side speakers. The screen cues the sides first.
    val order = if (channels == 8) listOf(0, 1, 2, 3, 6, 7, 4, 5) else (0 until channels).toList()
    for ((slot, expected) in order.withIndex()) {
        val signal = energy[slot][expected]
        check(signal > 98_304L * 80_000 && (energy[slot].sum() - signal) * 10_000 < signal) {
            "Slot $slot expected PCM channel $expected, energies ${energy[slot].contentToString()}"
        }
    }
}
