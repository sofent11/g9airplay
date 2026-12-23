package dev.carbridge.rx

import android.media.AudioFormat.ENCODING_PCM_16BIT
import android.media.MediaCodec
import android.media.MediaFormat
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.BufferedMusicUnit
import com.shilapi.xcertplay.media.MediaCodecSupport
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Original stream format after decoding, before any mixing, gain or resampling. */
data class PcmBlock(val pcm16le: ByteArray, val sampleRate: Int, val channels: Int, val ptsUs: Long)

internal class SampleTime(private val clock: Int, firstSample: Int, private var startUs: Long) {
    private var previous = firstSample
    private var ticks = 0L
    private var started = false

    fun micros(sample: Int, arrivalUs: Long): Long? {
        val delta = sample - previous // signed delta across a 32-bit RTP wrap
        if (delta < 0 || (started && delta == 0)) return null
        started = true
        ticks += delta
        previous = sample
        val pts = startUs + ticks * 1_000_000L / clock
        // The mixer holds at most one second. A sender clock discontinuity must not
        // leave all future audio waiting for an unreachable timestamp.
        if (pts in arrivalUs - 1_000_000..arrivalUs + 1_000_000) return pts
        startUs = arrivalUs
        ticks = 0
        return arrivalUs
    }
}

internal fun decodeLpcm(bytes: ByteArray, channels: Int): ByteArray? {
    if (bytes.isEmpty() || bytes.size % (2 * channels) != 0) return null
    for (i in bytes.indices step 2) {
        val high = bytes[i]
        bytes[i] = bytes[i + 1]
        bytes[i + 1] = high
    }
    return bytes
}

/**
 * RTP and buffered music both deliver one access unit. Do not block
 * the socket on Android codecs or local playback. Closing a stream discards its queued data.
 */
internal class AudioPump(
    format: AudioFormat,
    firstSample: Int,
    startUs: Long,
    private val deliver: (AudioPump, PcmBlock) -> Unit,
    private val dropped: () -> Unit,
    private val failure: (String) -> Unit,
) : AutoCloseable {
    private class Packet(val payload: ByteArray, val sample: Int, val unit: BufferedMusicUnit? = null)
    private val trims = linkedMapOf<Long, Pair<Int, Int>>()

    var format = format
        private set
    private val time = SampleTime(format.rtpClockRate, firstSample, startUs)
    private val packets = ArrayBlockingQueue<Packet>(48)
    @Volatile var running = true
        private set
    private val worker = Thread(::pump, "CarBridge-RTP")

    fun start() = worker.start()

    fun accept(rtp: ByteArray, sample: Int) {
        if (!running) return
        if (rtp.size !in 13..65548) return dropped()
        offer(Packet(rtp.copyOfRange(12, rtp.size), sample))
    }

    fun acceptBuffered(unit: BufferedMusicUnit, sample: Int) {
        if (running && unit.payload.isNotEmpty()) offer(Packet(unit.payload, sample, unit))
    }

    private fun offer(packet: Packet) {
        if (!packets.offer(packet)) {
            packets.poll()
            dropped()
            if (!packets.offer(packet)) dropped()
        }
    }

    // A finite recording has a real end of stream. A live stop instead cancels outstanding output.
    fun finishRecording() {
        if (!running) return
        check(packets.offer(Packet(ByteArray(0), 0), 1, TimeUnit.SECONDS))
        worker.join(2000)
        check(!worker.isAlive)
    }

    private fun pump() {
        var decoder: AudioDecoder? = null
        var apac: ApacDecoder? = null
        var config: ByteArray? = null
        var failures = 0
        try {
            if (format.codec == AudioCodecKind.AAC_LC || format.codec == AudioCodecKind.OPUS)
                decoder = AudioDecoder(format, ::output)
            while (running) {
                val packet = if (decoder == null) packets.take() else packets.poll(10, TimeUnit.MILLISECONDS)
                if (packet == null) {
                    decoder?.drain()
                    continue
                }
                if (packet.payload.isEmpty()) {
                    decoder?.finish()
                    return
                }
                val pts = time.micros(packet.sample, System.nanoTime() / 1000)
                if (pts == null) {
                    dropped()
                    continue
                }
                val unit = packet.unit
                if (unit != null && format != unit.format) {
                    // A song transition isn't a pause. Complete queued output on this worker
                    // before opening the next decoder, preserving the mixer's pending tail.
                    decoder?.finish()
                    decoder?.close()
                    decoder = null
                    apac?.close()
                    apac = null
                    config = null
                    failures = 0
                    trims.clear()
                    format = unit.format
                    if (format.codec == AudioCodecKind.AAC_LC) decoder = AudioDecoder(format, ::output)
                }
                if (unit != null && (unit.trimStart != 0 || unit.trimEnd != 0)) {
                    // Android AAC can return a previous packet while accepting this one.
                    if (trims.size == 48) trims.remove(trims.keys.first())
                    trims[pts] = unit.trimStart to unit.trimEnd
                }
                if (format.codec == AudioCodecKind.APAC) {
                    val next = requireNotNull(unit?.apacConfig)
                    if (!next.contentEquals(config)) {
                        apac?.close()
                        apac = ApacDecoder(next)
                        config = next
                    }
                    val pcm = checkNotNull(apac).decode(packet.payload)
                    if (pcm == null) {
                        dropped()
                        if (++failures >= 4) return failure("APAC 连续 4 帧解码失败")
                    } else {
                        failures = 0
                        output(PcmBlock(pcm, 48_000, 6, pts))
                    }
                } else if (decoder == null) {
                    val pcm = decodeLpcm(packet.payload, format.channels)
                    if (pcm == null) dropped() else output(PcmBlock(pcm, format.sampleRate, format.channels, pts))
                } else if (!decoder.submit(packet.payload, pts)) dropped()
            }
        } catch (_: InterruptedException) {
            // A stopped stream never drains old music into its successor.
        } catch (_: LinkageError) {
            if (running) failure("APAC 解码库不可用")
        } catch (e: Exception) {
            if (running) failure(if (format.codec == AudioCodecKind.APAC && e is IllegalArgumentException)
                "APAC 配置不支持，仅接受 48 kHz / 1024 / 5.1" else "音频解码失败 · ${e.javaClass.simpleName}")
        } finally {
            running = false
            apac?.close()
            decoder?.close()
        }
    }

    private fun output(block: PcmBlock) {
        if (!running) return
        val trim = trims.remove(block.ptsUs) ?: return deliver(this, block)
        val stride = 2 * block.channels
        val end = block.pcm16le.size / stride - trim.second
        if (end <= trim.first) return
        deliver(this, block.copy(pcm16le = block.pcm16le.copyOfRange(trim.first * stride, end * stride),
            ptsUs = block.ptsUs + trim.first * 1_000_000L / block.sampleRate))
    }

    override fun close() {
        running = false
        packets.clear()
        worker.interrupt()
    }
}

/** Uses DiPlay's AAC/Opus setup parameters with raw access units (no ADTS transport needed). */
private class AudioDecoder(format: AudioFormat, private val output: (PcmBlock) -> Unit) : AutoCloseable {
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var rate = format.sampleRate
    private var channels = format.channels

    init {
        val aac = format.codec == AudioCodecKind.AAC_LC
        val mime = if (aac) MediaFormat.MIMETYPE_AUDIO_AAC else MediaFormat.MIMETYPE_AUDIO_OPUS
        val config = MediaFormat.createAudioFormat(mime, rate, channels).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
            setInteger(MediaFormat.KEY_PCM_ENCODING, ENCODING_PCM_16BIT)
            if (aac) {
                val asc = (2 shl 11) or (MediaCodecSupport.aacFrequencyIndex(rate) shl 7) or (channels shl 3)
                setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf((asc shr 8).toByte(), asc.toByte())))
            } else {
                val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
                    .put("OpusHead".toByteArray()).put(1).put(channels.toByte()).putShort(312)
                    .putInt(rate).putShort(0).put(0).array()
                fun nanos(value: Long) = ByteBuffer.wrap(ByteBuffer.allocate(8)
                    .order(ByteOrder.nativeOrder()).putLong(value).array())
                setByteBuffer("csd-0", ByteBuffer.wrap(head))
                setByteBuffer("csd-1", nanos(6_500_000))
                setByteBuffer("csd-2", nanos(80_000_000))
            }
        }
        codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(config, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    // The decoder can hold every input while waiting for an output to be released.
    // Drain during cold starts and concurrent AAC/Opus bursts, off the socket thread.
    private fun nextInput(): Int {
        val deadline = System.nanoTime() + 100_000_000L
        do {
            drain()
            val index = codec.dequeueInputBuffer(5_000)
            if (index >= 0) return index
        } while (!Thread.currentThread().isInterrupted && System.nanoTime() < deadline)
        return -1
    }

    fun submit(payload: ByteArray, pts: Long): Boolean {
        val index = nextInput()
        if (index < 0) return false
        val input = checkNotNull(codec.getInputBuffer(index))
        val fits = payload.size <= input.remaining()
        if (fits) input.put(payload)
        codec.queueInputBuffer(index, 0, if (fits) payload.size else 0, pts, 0)
        drain()
        return fits
    }

    private var ended = false

    fun finish() {
        val index = nextInput()
        check(index >= 0)
        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        val limit = System.nanoTime() + 1_000_000_000L
        while (!ended && System.nanoTime() < limit && !Thread.currentThread().isInterrupted) drain(10_000)
        check(ended)
    }

    fun drain(timeout: Long = 0) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, timeout)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val actual = codec.outputFormat
                    check(actual.getInteger(MediaFormat.KEY_PCM_ENCODING, ENCODING_PCM_16BIT) == ENCODING_PCM_16BIT)
                    rate = actual.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
                index < 0 -> return
                else -> {
                    val pcm = try {
                        val data = ByteArray(info.size)
                        if (data.isNotEmpty()) checkNotNull(codec.getOutputBuffer(index)).apply {
                            position(info.offset)
                            get(data)
                        }
                        data
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (pcm.isNotEmpty() && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        output(PcmBlock(pcm, rate, channels, info.presentationTimeUs))
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        ended = true
                        return
                    }
                }
            }
        }
    }

    override fun close() = codec.release()
}
