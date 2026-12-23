package dev.carbridge.rx

import android.content.res.AssetManager
import android.media.MediaExtractor
import android.media.MediaFormat
import app.ft.projection.VideoPlan
import com.shilapi.xcertplay.airplay.AudioStreamCodec
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.ScreenCodec
import com.shilapi.xcertplay.airplay.currentScreenListener
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/** Replays our own M2 capture at the *decrypted* DiPlay boundary. No network or authentication. */
class M2Recording(private val assets: AssetManager, private val source: CarPlaySource) {
    private val screen = currentScreenListener(CarPlaySource.SCREEN, source) { !Thread.currentThread().isInterrupted }
    private val music = AudioStreamId(102, "media")
    private val format = musicFormat
    private var sequence = 0

    fun playOnce(beforePlayback: () -> Unit = {}) {
        val file = MediaExtractor()
        try {
            assets.openFd(ASSET).use { file.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            val video = file.track(MediaFormat.MIMETYPE_VIDEO_AVC)
            val audio = file.track(MediaFormat.MIMETYPE_AUDIO_AAC)
            val metadata = file.getTrackFormat(video)
            val durationUs = metadata.getLong(MediaFormat.KEY_DURATION, 0L)
            val (codec, record) = ScreenCodec.detectConfig(config(metadata))
            screen.onCodec(codec)
            screen.onConfig(record)
            beforePlayback()
            val buffer = ByteBuffer.allocate(1024 * 1024)
            var first = true
            val start = System.nanoTime()
            while (!Thread.currentThread().isInterrupted) {
                val track = file.sampleTrackIndex
                if (track < 0) break
                val us = file.sampleTime
                val due = start + us * 1000
                buffer.clear()
                val size = file.readSampleData(buffer, 0)
                if (size < 0) break
                val bytes = ByteArray(size)
                buffer.position(0)
                buffer.get(bytes)
                TimeUnit.NANOSECONDS.sleep(due - System.nanoTime())
                when (track) {
                    // Both ends of this synthetic stream share the local clock. A late first read
                    // must not shift all later pictures ahead of the next live source.
                    video -> screen.onFrame(ScreenCodec.lengthPrefixedToAnnexB(bytes), due, due)
                    audio -> {
                        val sample = (us * format.rtpClockRate / 1_000_000L).toInt()
                        if (first) {
                            source.startStream(music, format, sample, due / 1000)
                            first = false
                        }
                        val rtp = ByteBuffer.allocate(12 + bytes.size)
                            .put(0x80.toByte()).put(96).putShort((sequence++).toShort())
                            .putInt(sample).putInt(1).put(bytes).array()
                        source.onAudioRtp(music, format, rtp, sample)
                    }
                }
                if (!file.advance()) break
            }
            if (!Thread.currentThread().isInterrupted) {
                source.finishRecording()
                // The last PTS marks the start of a picture. Preserve its display time between laps.
                TimeUnit.NANOSECONDS.sleep(start + durationUs * 1000 - System.nanoTime())
            }
        } finally {
            file.release()
        }
    }

    private fun MediaExtractor.track(mime: String): Int = (0 until trackCount)
        .first { getTrackFormat(it).getString(MediaFormat.KEY_MIME) == mime }.also { selectTrack(it) }

    private fun config(video: MediaFormat): ByteArray {
        fun parameterSet(key: String): ByteArray {
            val source = requireNotNull(video.getByteBuffer(key)).duplicate()
            require(source.int == 1)
            return ByteArray(source.remaining()).also { source.get(it) }
        }
        val sps = parameterSet("csd-0")
        val pps = parameterSet("csd-1")
        return ByteBuffer.allocate(11 + sps.size + pps.size)
            .put(1).put(sps, 1, 3).put(0xff.toByte()).put(0xe1.toByte())
            .putShort(sps.size.toShort()).put(sps).put(1).putShort(pps.size.toShort()).put(pps).array()
    }

    companion object {
        val plan = VideoPlan(1920, 1080, 1920, 1080, 30, 6_000_000)
        internal const val ASSET = "receiver/g9-m2.mp4"
        internal val musicFormat = AudioStreamCodec.fromFormatBits(0x800000L, 102)
    }
}
