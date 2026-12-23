package dev.carbridge.rx

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.MicrophoneCounters
import com.shilapi.xcertplay.airplay.MicrophonePacketizer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.util.concurrent.atomic.AtomicLong

/** One USB session. No recorder exists unless the user opted in AND iPhone requests input. */
internal class WiredUplink(private val capture: Boolean) : AutoCloseable {
    private val workers = mutableMapOf<AudioStreamId, Thread>()
    private var closed = false
    private val sent = AtomicLong()
    @Volatile private var state = "未请求"
    val summary get() = "输入能力 PCM · " + (if (capture) "麦克风已授权" else "仅听音乐") +
        " · $state · 已发 ${sent.get()} 包"

    @Synchronized fun start(id: AudioStreamId, cfg: MicrophoneConfig) {
        if (closed || workers.containsKey(id)) return
        if (cfg.codec != AudioCodecKind.LPCM || cfg.channels != 1 || cfg.sampleRate !in 8000..48000 ||
            cfg.frameMillis !in 5..60) {
            state = "不支持的上行格式 ${cfg.codec}"
            return
        }
        val worker = Thread({ send(id, cfg) }, "CarBridge-PCM-in")
        workers[id] = worker
        worker.start()
    }

    @Synchronized fun stop(id: AudioStreamId) {
        workers.remove(id)?.interrupt()
        if (workers.isEmpty()) state = "已停止"
    }

    @Synchronized override fun close() {
        closed = true
        workers.values.forEach { it.interrupt() }
        workers.clear()
    }

    // The foreground service checks RECORD_AUDIO and promotes itself before opting in.
    @android.annotation.SuppressLint("MissingPermission")
    private fun recorder(cfg: MicrophoneConfig): AudioRecord? {
        if (!capture) return null
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(cfg.sampleRate, channel, encoding)
        if (minimum <= 0) return null
        val audio = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, cfg.sampleRate,
            channel, encoding, maxOf(minimum, cfg.frameBytes * 4))
        try {
            audio.startRecording()
            if (audio.recordingState == AudioRecord.RECORDSTATE_RECORDING) return audio
        } catch (_: RuntimeException) {
            // Permission or capture device availability can change during a call.
        }
        audio.release()
        return null
    }

    private fun send(id: AudioStreamId, cfg: MicrophoneConfig) {
        val self = Thread.currentThread()
        fun update(value: String) = synchronized(this) {
            if (workers[id] === self) state = value
        }
        var input: AudioRecord? = null
        try {
            DatagramSocket().use { socket ->
                if (self.isInterrupted) return
                input = try { recorder(cfg) } catch (_: RuntimeException) { null }
                update(when {
                    input != null -> "采集中 ${cfg.sampleRate} Hz"
                    capture -> "采集不可用，发送静音"
                    else -> "发送静音"
                })
                val counters = MicrophoneCounters()
                val pcm = ByteArray(cfg.frameBytes)
                val period = cfg.frameMillis * 1_000_000L
                var next = System.nanoTime()
                while (!self.isInterrupted) {
                    val audio = input
                    if (audio != null) {
                        val n = try { audio.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING) }
                            catch (_: RuntimeException) { -1 }
                        if (n < pcm.size) pcm.fill(0, n.coerceAtLeast(0))
                        if (n <= 0) {
                            audio.release()
                            input = null
                            update("采集中断，发送静音")
                        }
                    }
                    if (self.isInterrupted) break
                    val body = if (input == null) pcm else MicrophonePacketizer.toWirePcm(pcm)
                    val packet = MicrophonePacketizer.sealPacket(cfg.key, cfg.payloadType, counters, body, cfg.rtpSamplesPerPacket)
                    socket.send(DatagramPacket(packet, packet.size, cfg.host, cfg.port))
                    sent.incrementAndGet()
                    if (input == null) {
                        val now = System.nanoTime()
                        next = if (next < now - period) now + period else next + period
                        java.util.concurrent.TimeUnit.NANOSECONDS.sleep(next - now)
                    }
                }
            }
        } catch (_: InterruptedException) {
            self.interrupt()
        } catch (e: Exception) {
            update("上行失败 ${e.javaClass.simpleName}")
        } finally {
            input?.release()
            synchronized(this) { if (workers[id] === self) workers.remove(id) }
        }
    }
}
