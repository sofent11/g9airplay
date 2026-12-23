// CarBridge: propagate capture time, align AAC access units and isolate audio after source changes.
package app.ft.iccoa

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CarAudioBus 48 kHz stereo or MPEG 5.1 D PCM16 -> raw AAC-LC access units for the WFD TS muxer.
 *
 * Encodes asynchronously on a dedicated worker thread (`ICCOA-AAC`) and forwards completed
 * frames with their presentation timestamp and originating bus [epoch] to [onFrame].
 */
internal class IccoaAacEncoder(
    private val onFrame: (ByteArray, Long, Long) -> Unit,
    private val onFailure: (String) -> Unit,
    val surround: Boolean = false,
) : AutoCloseable {
    private val channels = if (surround) 6 else 2
    private val stride = channels * 2
    private val pending = IccoaPcmQueue(stride)
    private val closed = AtomicBoolean(false)
    // The Android software encoder consumes MPEG order. Other vendors may expect WAVE order.
    private val codec = if (surround) MediaCodec.createByCodecName("c2.android.aac.encoder")
        else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val worker = Thread(::encode, "ICCOA-AAC")
    // The platform C2 encoder did not report encoder-delay on our API 34/36 runs.
    // The independent flash / decoded beep measurement showed two AAC-LC frames of priming.
    @Volatile private var delayFrames = if (codec.canonicalName == "c2.android.aac.encoder") 2048 else 0
    val delayUs get() = delayFrames * 1_000_000L / 48000
    val droppedFrames get() = pending.droppedFrames

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, if (surround) IccoaAudioPath.AAC_51_BITRATE else IccoaAudioPath.AAC_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2048 * stride)
                if (surround) setInteger(MediaFormat.KEY_CHANNEL_MASK, android.media.AudioFormat.CHANNEL_OUT_5POINT1)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            worker.start()
        } catch (e: Exception) {
            runCatching { codec.release() }
            throw e
        }
    }

    fun pcm(data: ByteArray, ptsUs: Long, epoch: Long) {
        if (!closed.get()) pending.offer(data, ptsUs, epoch)
    }

    /** Worker loop feeding queued PCM chunks into [codec] and draining encoded AAC access units. */
    private fun encode() {
        val info = MediaCodec.BufferInfo()
        val clock = IccoaPcmClock(stride)
        var validated = !surround
        val timeline = AacTimeline()
        var chunk: IccoaPcmQueue.Chunk? = null
        var offset = 0
        try {
            while (!closed.get()) {
                if (chunk == null) { chunk = pending.poll(10); offset = 0 }
                val current = chunk
                if (current != null) {
                    val index = codec.dequeueInputBuffer(10000)
                    if (index >= 0) {
                        val input = requireNotNull(codec.getInputBuffer(index))
                        input.clear()
                        // Never split one interleaved sample frame (4 or 12 bytes).
                        val count = minOf(input.remaining() / stride * stride, current.size - offset)
                        check(count > 0) { "AAC input buffer too small" }
                        input.put(current.data, offset, count)
                        val capturedAt = current.atUs + offset / stride * 1_000_000L / 48000
                        val pts = clock.take(count, capturedAt)
                        timeline.input(count / stride, pts, current.epoch)
                        codec.queueInputBuffer(index, 0, count, pts, 0)
                        offset += count
                        if (offset == current.size) chunk = null
                    }
                }
                while (!closed.get()) {
                    val index = codec.dequeueOutputBuffer(info, 0)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val actual = codec.outputFormat
                        if (surround) {
                            val asc = requireNotNull(actual.getByteBuffer("csd-0")).duplicate()
                            check(actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 6 &&
                                actual.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 48000 &&
                                asc.remaining() >= 2 && (asc.short.toInt() and 0xfff8) == 0x11b0)
                            validated = true
                        }
                        if (Build.VERSION.SDK_INT >= 30) {
                            delayFrames = actual.getInteger(MediaFormat.KEY_ENCODER_DELAY, delayFrames).coerceAtLeast(0)
                        }
                        continue
                    }
                    if (index < 0) break
                    try {
                        // Skip codec-config CSD frames; only emit encoded audio access units.
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            check(validated) { "AAC format missing" }
                            val output = requireNotNull(codec.getOutputBuffer(index))
                            output.position(info.offset); output.limit(info.offset + info.size)
                            val source = timeline.output(delayFrames)
                            if (source != null) {
                                onFrame(ByteArray(info.size).also { output.get(it) }, source.ptsUs, source.epoch)
                            }
                        }
                    } finally { codec.releaseOutputBuffer(index, false) }
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            if (!closed.get()) onFailure("AAC encoder: ${e.javaClass.simpleName}")
        } finally {
            runCatching { codec.stop() }; runCatching { codec.release() }
        }
    }

    /** Stops the encoder thread, clears queued PCM, and releases [MediaCodec]. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pending.close()
        worker.interrupt()
    }
}

/**
 * A codec may stamp 1024-sample AAC packets on 20 ms PCM input boundaries. Track the sample
 * at the start of each access unit instead, preserving real gaps and the owning source.
 */
internal class AacTimeline {
    data class Stamp(val ptsUs: Long, val epoch: Long, val sinceSwitch: Long)
    private val stamps = ArrayDeque<Stamp>()
    private var lastEpoch: Long? = null
    private var submitted = 0L
    private var switchedAt: Long? = null
    private var next = 0

    fun input(frames: Int, ptsUs: Long, epoch: Long) {
        if (lastEpoch != null && lastEpoch != epoch) switchedAt = submitted
        lastEpoch = epoch
        while (next < frames) {
            val age = switchedAt?.let { submitted + next - it } ?: Long.MAX_VALUE
            stamps.addLast(Stamp(ptsUs + next * 1_000_000L / 48000, epoch, age))
            check(stamps.size <= 128) { "AAC output stalled" }
            next += 1024
        }
        next -= frames
        submitted += frames
    }

    // A packet may still contain the previous source during the codec's priming interval.
    fun output(delayFrames: Int) = stamps.removeFirst().takeIf { it.sinceSwitch >= delayFrames }
}

/** Sample clock uses the same monotonic origin as SurfaceEncoder, rebasing after gaps/overruns. */
internal class IccoaPcmClock(private val stride: Int = 4) {
    private var origin = Long.MIN_VALUE
    private var samples = 0L

    /**
     * Returns the presentation timestamp (in microseconds) for [bytes] of 48 kHz PCM16
     * captured at [capturedAtUs], advancing the sample counter and rebasing on missing 20 ms blocks.
     */
    fun take(bytes: Int, capturedAtUs: Long): Long {
        require(bytes > 0 && bytes % stride == 0)
        val expected = if (origin == Long.MIN_VALUE) capturedAtUs else origin + samples * 1_000_000L / 48000
        // Bursts can carry an older capture estimate. Never rewind already queued AAC PTS.
        if (origin == Long.MIN_VALUE || capturedAtUs - expected >= 20_000) {
            origin = capturedAtUs
            samples = 0
        }
        val pts = origin + samples * 1_000_000L / 48000
        samples += bytes / stride
        return pts
    }
}
