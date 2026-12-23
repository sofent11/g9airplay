package dev.carbridge.rx

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import app.ft.projection.VideoPlan
import dev.carbridge.core.MediaSink
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch

/** Local-only decoder and speaker. No Surface or AudioTrack is needed for the bridge itself. */
internal class PhonePreview(
    private val surface: Surface,
    private val plan: VideoPlan,
    private val source: CarPlaySource,
    private val recording: Boolean,
    private val fail: (String) -> Unit,
) : MediaSink, AutoCloseable {
    private class Frame(val config: ByteArray, val bytes: ByteArray, val pts: Long)
    private val ready = CountDownLatch(if (recording) 2 else 1)
    private val video = ArrayBlockingQueue<Frame>(if (recording) 24 else 8)
    private val audio = ArrayBlockingQueue<PcmBlock>(if (recording) 48 else 32)
    private var config: ByteArray? = null
    @Volatile private var running = true
    @Volatile private var track: AudioTrack? = null
    @Volatile var audible = false
        set(value) {
            field = value
            runCatching { track?.setVolume(if (value) VOLUME else 0f) }
        }
    @Volatile var rendered = 0L
        private set
    @Volatile var videoDrops = 0L
        private set
    @Volatile var playbackBytes = 0L
        private set
    @Volatile var audioDrops = 0L
        private set
    private val display = Thread(::show, "CarBridge-preview")
    private val speaker = Thread(::play, "CarBridge-speaker")

    fun start() {
        display.start()
        speaker.start()
    }

    override fun configure(bytes: ByteArray) {
        if (!bytes.contentEquals(config)) {
            video.clear()
            config = bytes
            video.offer(Frame(bytes, byteArrayOf(), 0))
        }
    }

    // Only the artificial file clock waits for cold codec initialization. Live sockets never wait.
    fun awaitPlayback() { check(ready.await(5, TimeUnit.SECONDS)) }

    override fun frame(data: ByteArray, key: Boolean, ptsUs: Long) {
        if (!running) return
        val frame = Frame(requireNotNull(config), data, ptsUs)
        if (!video.offer(frame)) {
            videoDrops += video.size
            video.clear()
            if (key) video.offer(frame) else {
                videoDrops++
                source.requestKeyframe()
            }
        }
    }

    private fun decoder(bytes: ByteArray): MediaCodec {
        val pps = (5..bytes.size - 5).first {
            bytes[it].toInt() == 0 && bytes[it+1].toInt() == 0 && bytes[it+2].toInt() == 0 &&
                bytes[it+3].toInt() == 1 && bytes[it+4].toInt() and 31 == 8
        }
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, plan.streamWidth, plan.streamHeight)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(bytes.copyOfRange(0, pps)))
        format.setByteBuffer("csd-1", ByteBuffer.wrap(bytes.copyOfRange(pps, bytes.size)))
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format, surface, null, 0)
            codec.start()
            return codec
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    private fun show() {
        var codec: MediaCodec? = null
        var active: ByteArray? = null
        val info = MediaCodec.BufferInfo()
        fun drain() {
            val current = codec ?: return
            while (running) {
                val index = current.dequeueOutputBuffer(info, 0)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                if (index < 0) break
                current.releaseOutputBuffer(index, true)
                rendered++
                if (!recording) source.rendered()
            }
        }
        try {
            while (running) {
                drain()
                val frame = video.poll(8, TimeUnit.MILLISECONDS) ?: continue
                if (active !== frame.config) {
                    codec?.release()
                    codec = null
                    active = frame.config
                    codec = decoder(frame.config)
                    ready.countDown()
                }
                if (frame.bytes.isEmpty()) continue
                val current = requireNotNull(codec)
                var index = current.dequeueInputBuffer(10_000)
                val deadline = System.nanoTime() + if (recording) 750_000_000L else 100_000_000L
                while (index < 0 && running && System.nanoTime() < deadline) {
                    drain()
                    index = current.dequeueInputBuffer(10_000)
                }
                if (!running) break
                if (index < 0) {
                    videoDrops += video.size + 1
                    video.clear()
                    source.requestKeyframe()
                    continue
                }
                checkNotNull(current.getInputBuffer(index)).put(frame.bytes)
                current.queueInputBuffer(index, 0, frame.bytes.size, frame.pts, 0)
            }
        } catch (e: Exception) {
            if (running) fail("本机视频预览失败 · ${e.javaClass.simpleName}")
        } finally {
            runCatching { codec?.release() }
        }
    }

    private fun pcm(block: PcmBlock) {
        if (!running) return
        if (!audio.offer(block)) {
            audio.poll()
            audioDrops++
            if (!audio.offer(block)) audioDrops++
        }
    }

    override fun audio(pcm: ByteArray, ptsUs: Long) = pcm(PcmBlock(pcm, 48_000, 2, ptsUs))

    private fun openTrack(rate: Int, channels: Int): AudioTrack {
        val mask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioTrack.getMinBufferSize(rate, mask, encoding)
        check(minimum > 0)
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                .setEncoding(encoding).setChannelMask(mask).build())
            .setBufferSizeInBytes(maxOf(minimum, rate * channels / 5))
            .build()
    }

    private fun startTrack(rate: Int, channels: Int): AudioTrack {
        track?.release()
        val output = openTrack(rate, channels)
        track = output
        output.setVolume(if (audible) VOLUME else 0f)
        output.play()
        return output
    }

    private fun play() {
        try {
            if (recording) {
                startTrack(M2Recording.musicFormat.sampleRate, M2Recording.musicFormat.channels)
                ready.countDown()
            }
            while (running) {
                val block = audio.take()
                var out = track
                if (out == null || out.sampleRate != block.sampleRate || out.channelCount != block.channels) {
                    out = startTrack(block.sampleRate, block.channels)
                }
                var offset = 0
                while (offset < block.pcm16le.size && running) {
                    val count = out.write(block.pcm16le, offset, block.pcm16le.size - offset, AudioTrack.WRITE_BLOCKING)
                    check(count > 0)
                    offset += count
                    playbackBytes += count
                }
            }
        } catch (e: Exception) {
            if (running) fail("本机音频播放失败 · ${e.javaClass.simpleName}")
        } finally {
            runCatching { track?.release() }
            track = null
        }
    }

    override fun close() {
        running = false
        display.interrupt()
        runCatching { track?.pause() }
        speaker.interrupt()
        audio.clear()
        video.clear()
    }

    private companion object { const val VOLUME = .3f }
}
