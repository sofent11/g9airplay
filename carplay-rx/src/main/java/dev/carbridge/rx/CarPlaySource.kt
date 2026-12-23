package dev.carbridge.rx

import android.view.MotionEvent
import app.ft.projection.CarTouch
import app.ft.projection.VideoPlan
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.BufferedMusicUnit
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.CarPlayMediaEngine
import com.shilapi.xcertplay.airplay.MediaSink as DiPlaySink
import com.shilapi.xcertplay.airplay.VideoCodec
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.transport.Iap2ArtworkTransfer
import com.shilapi.xcertplay.media.CarPlayTouchMapper
import com.shilapi.xcertplay.media.CarPlayVideoLayout
import com.shilapi.xcertplay.media.MediaCodecSupport
import dev.carbridge.audio.StereoMixer
import dev.carbridge.audio.StereoMixer.Input
import dev.carbridge.core.MediaKey
import dev.carbridge.core.MediaSink
import dev.carbridge.core.PcmLevel
import dev.carbridge.core.PcmMeter
import dev.carbridge.core.ProjectionSource
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** A local preview or diagnostic consumer may take native PCM before mixing and ICCOA encoding. */
interface NativePcmOutput {
    fun pcm(block: PcmBlock)
}

data class ReceiverStats(
    val video: String = "等待主画面", val frames: Long = 0, val keys: Long = 0, val videoDrops: Long = 0,
    val firstVideoUs: Long = 0, val lastVideoUs: Long = 0,
    val audio: String = "等待媒体音频", val pcmBytes: Long = 0, val blocks: Long = 0,
    val audioDrops: Long = 0, val lastAudioUs: Long = 0,
    val pcmRate: Int = 0, val pcmChannels: Int = 0, val pcmChunk: Int = 0,
    val prompt: String = "", val promptBlocks: Long = 0, val duckCount: Int = 0,
    val ducking: Boolean = false, val mixedFrames: Long = 0, val clipped: Long = 0,
    val touches: Int = 0, val touchFailures: Int = 0,
    val mediaKeys: Int = 0, val mediaKeyFailures: Int = 0,
    val bufferedStatus: String = "", val apacFrames: Long = 0, val bufferedFailure: String = "",
    val bufferedPackets: Long = 0, val bufferedRejected: Long = 0, val bufferedRate: Int? = null,
    val musicInfo: String = "", val wiredTrust: String = "",
    val inputRoute: String = "", val setups: String = "", val mediaSetup: Boolean = false,
    val mediaPackets: Long = 0, val rejectedPackets: Long = 0, val firstPacketMs: Long? = null,
    val videoIssue: String = "", val audioIssue: String = "", val otherAudio: String = "",
    val decodedLevel: PcmLevel? = null,
) {
    val fps: Double get() = if (lastVideoUs > firstVideoUs) (frames - 1) * 1e6 / (lastVideoUs - firstVideoUs) else 0.0
}

/**
 * One instance per phone session. Video is taken before DiPlay's AndroidMediaSink and never
 * decoded here. Output owns every submitted buffer. Music and prompts are decoded independently.
 */
class CarPlaySource internal constructor(
    private val retryStereo: (String) -> Unit,
    sendTouch: (List<AirPlayContact>) -> Boolean,
    private val microphone: WiredUplink?,
    private val sendMedia: ((Int) -> Boolean)? = null,
) : DiPlaySink, ProjectionSource {
    constructor(sendTouch: (List<AirPlayContact>) -> Boolean) : this({}, sendTouch, null)
    constructor(retryStereo: (String) -> Unit, sendTouch: (List<AirPlayContact>) -> Boolean) :
        this(retryStereo, sendTouch, null)
    constructor(retryStereo: (String) -> Unit, sendTouch: (List<AirPlayContact>) -> Boolean, sendMedia: (Int) -> Boolean) :
        this(retryStereo, sendTouch, null, sendMedia)
    internal val engine = CarPlayMediaEngine(this, microphoneEnabled = microphone != null)
    private val setupStates = linkedMapOf<String, Boolean>()
    private var firstSetupNs = 0L
    private var time = FrameTime()
    private val pointerIds = PointerIds()
    private val uplink = TouchRoute(sendTouch)
    private val control = Executors.newSingleThreadExecutor { Thread(it, "CarBridge-control") }
    private var queuedKeys = 0
    private var sink: MediaSink? = null
    private var plan: VideoPlan? = null
    private var attachments = 0L
    private var closed = false
    private var codec: VideoCodec? = null
    private var avc: Avc? = null
    private var configured = false
    private var waitingForKey = true
    private var inputReady = false
    private var recovery: (() -> Unit)? = null
    private var diagnostic: ((String) -> Unit)? = null
    private var videoRejected: ((String) -> Unit)? = null
    private val music = PhoneMusic()
    private var stats = ReceiverStats()

    @Synchronized fun onIap2Frame(frame: Iap2Frame) {
        if (!closed && music.accept(frame)) sink?.nowPlaying(music.current)
    }

    @Synchronized fun onArtwork(transfer: Iap2ArtworkTransfer) {
        if (!closed) music.decode(transfer) { id, bytes ->
            synchronized(this) {
                if (!closed && music.artwork(id, bytes)) sink?.nowPlaying(music.current)
            }
        }
    }

    private class Stream(val id: AudioStreamId, var format: AudioFormat, var pump: AudioPump? = null)
    private val streams = mutableMapOf<Input, Stream>()
    // A realtime stream sends onAudioStarted only once. Keep its descriptor, never
    // its samples or decoder, while the buffered music renderer owns the media lane.
    private var suspendedMusic: Stream? = null
    private val mixClock = Executors.newSingleThreadScheduledExecutor { Thread(it, "CarBridge-mix") }

    // Each PLAY owns its mixer and timer. The bus lock protects conversion and mixing,
    // independent of the session lock used by screen, RTP and touch callbacks.
    private class Mix {
        val bus = StereoMixer()
        val decoded = PcmMeter()
        var tick: ScheduledFuture<*>? = null
        var retired = false

        fun stopClock() {
            tick?.cancel(false)
            tick = null
        }
    }

    private var mix = Mix()
    private val audioDrops = AtomicLong()

    @Synchronized internal fun onWiredTrust(state: WiredTrust) {
        stats = stats.copy(wiredTrust = state.label)
    }

    @Synchronized fun snapshot(): ReceiverStats = synchronized(mix.bus) {
        val mixer = mix.bus
        stats.copy(
            musicInfo = music.summary,
            decodedLevel = mix.decoded.snapshot(),
            inputRoute = microphone?.summary.orEmpty(),
            setups = setupStates.entries.joinToString("、") { (name, ready) -> "$name ${if (ready) "已建立" else "请求中或未接受"}" },
            touches = uplink.sent.get(), touchFailures = uplink.failed.get(), audioDrops = audioDrops.get() + mixer.drops,
            duckCount = stats.duckCount + mixer.duckCount, ducking = mixer.ducking,
            mixedFrames = stats.mixedFrames + mixer.mixedFrames, clipped = stats.clipped + mixer.clipped
        )
    }

    override fun play(plan: VideoPlan, sink: MediaSink) = play(plan, sink, null)

    @Synchronized fun play(plan: VideoPlan, sink: MediaSink, onVideoRejected: ((String) -> Unit)?) {
        check(!closed)
        require(plan.streamWidth > 0 && plan.streamHeight > 0)
        if (this.sink != null) pause()
        this.plan = plan
        this.sink = sink
        sink.nowPlaying(music.current)
        videoRejected = onVideoRejected
        attachments++
        publishConfig()
        if (avc != null) requestKeyframe()
    }

    @Synchronized override fun pause() {
        sink = null
        videoRejected = null
        plan = null
        streams.values.forEach { it.pump?.close(); it.pump = null }
        synchronized(mix.bus) {
            mix.retired = true
            mix.stopClock()
            val mixer = mix.bus
            audioDrops.addAndGet(mixer.drops)
            stats = stats.copy(duckCount = stats.duckCount + mixer.duckCount,
                mixedFrames = stats.mixedFrames + mixer.mixedFrames, clipped = stats.clipped + mixer.clipped)
        }
        mix = Mix()
        // Each pump re-anchors its RTP sample clock when PLAY resumes. The first
        // new IDR must use this output's arrival clock too, even if iPhone time
        // continued through the outage and buffering changed in the meantime.
        time = FrameTime()
        waitingForKey = true
        cancelInput()
    }

    @Synchronized override fun requestKeyframe() {
        if (sink == null) return
        waitingForKey = true
        recovery?.let { handler -> control.execute { runCatching { handler() } } }
    }

    @Synchronized override fun hasVideoOutput(type: Int) = type == SCREEN && sink != null
    @Synchronized override fun videoOutputAttachments(type: Int) = if (type == SCREEN) attachments else 0L

    @Synchronized override fun setVideoRecoveryHandler(type: Int, handler: () -> Unit) {
        if (type == SCREEN && !closed) recovery = handler
    }

    @Synchronized override fun setVideoDiagnosticHandler(type: Int, handler: (String) -> Unit) {
        if (type == SCREEN && !closed) diagnostic = handler
    }

    @Synchronized internal fun rendered() {
        val first = diagnostic ?: return
        diagnostic = null
        first("first frame rendered")
    }

    @Synchronized override fun onScreenStreamActive(type: Int, active: Boolean) {
        if (type != SCREEN || active) return
        avc = null
        codec = null
        stats = stats.copy(videoIssue = "")
        recovery = null
        diagnostic = null
        waitingForKey = true
        cancelInput()
    }

    @Synchronized override fun onVideoCodec(type: Int, codec: VideoCodec) {
        if (type != SCREEN || closed) return
        this.codec = codec
        avc = null
        configured = false
        waitingForKey = true
        stats = stats.copy(video = codec.name, videoIssue = "")
        if (codec != VideoCodec.H264) rejectVideo("HEVC 无法直通")
    }

    @Synchronized override fun onVideoConfig(type: Int, codecData: ByteArray) {
        if (type != SCREEN || closed || codec != VideoCodec.H264) return
        avc = Avc.parse(codecData)
        if (avc == null) return rejectVideo("缺少有效的 avcC、SPS 或 PPS")
        publishConfig()
    }

    private fun rejectVideo(reason: String) {
        configured = false
        waitingForKey = true
        cancelInput()
        stats = stats.copy(videoIssue = reason)
        videoRejected?.invoke(reason)
    }

    private fun publishConfig() {
        waitingForKey = true
        configured = false
        val format = avc
        if (format == null) {
            cancelInput()
            if (stats.videoIssue.isNotBlank()) videoRejected?.invoke(stats.videoIssue)
            return
        }
        val dimensions = "${format.width}×${format.height}"
        stats = stats.copy(video = "H.264  $dimensions  ·  Profile ${format.profile}  L${format.level}\n" +
            "Annex B  ·  SPS ${format.sps.size} B / PPS ${format.pps.size} B", videoIssue = "")
        val output = plan ?: return
        if (output.streamWidth != format.width || output.streamHeight != format.height) {
            return rejectVideo("iPhone 画面 $dimensions 与车机 ${output.streamWidth}×${output.streamHeight} 不匹配")
        }
        sink?.configure(format.annexB())
        configured = true
    }

    override fun onVideoFrame(type: Int, naluBytes: ByteArray) = onVideoFrame(type, naluBytes, 0, System.nanoTime())

    @Synchronized override fun onVideoFrame(type: Int, naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) {
        if (type != SCREEN) return
        val target = sink ?: return
        if (avc == null || !configured) return dropVideo()
        // ScreenStream has already converted wire lengths to Annex B. Do not mutate its buffers.
        val prefix = when {
            naluBytes.size < 4 || naluBytes[0].toInt() != 0 || naluBytes[1].toInt() != 0 -> 0
            naluBytes[2].toInt() == 1 -> 3
            naluBytes[2].toInt() == 0 && naluBytes[3].toInt() == 1 -> 4
            else -> 0
        }
        if (prefix == 0 || naluBytes.size <= prefix || naluBytes[prefix].toInt() and 0x80 != 0) {
            if (!waitingForKey) requestKeyframe()
            return dropVideo()
        }
        val key = MediaCodecSupport.isRandomAccess(naluBytes, VideoCodec.H264)
        if (waitingForKey && !key) return dropVideo()
        waitingForKey = false
        inputReady = true
        val pts = time.micros(senderNanos, arrivalNanos)
        target.frame(naluBytes.copyOf(), key, pts)
        stats = stats.copy(frames = stats.frames + 1, keys = stats.keys + if (key) 1 else 0,
            firstVideoUs = if (stats.frames == 0L) pts else stats.firstVideoUs, lastVideoUs = pts)
    }

    private fun dropVideo() { stats = stats.copy(videoDrops = stats.videoDrops + 1) }

    private fun input(id: AudioStreamId): Input? = when {
        id.audioType == "media" && id.type in MEDIA_STREAMS -> Input.MEDIA
        id.type == 102 && id.audioType == "default" -> Input.MEDIA
        id.audioType == "compatibility" && id.type == 100 -> Input.MEDIA
        id.audioType == "compatibility" && id.type == 101 -> Input.PROMPT
        id.type in 100..101 && id.audioType in PROMPT_TYPES -> Input.PROMPT
        else -> null
    }

    override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) =
        startStream(id, format, firstSample, System.nanoTime() / 1000)

    /** A file or generated source can provide the exact shared origin of both audio streams. */
    @Synchronized fun startStream(id: AudioStreamId, format: AudioFormat, firstSample: Int, startUs: Long) {
        if (closed) return
        val input = input(id)
        val supported = if (format.codec == AudioCodecKind.APAC)
            id.type == 103 && input == Input.MEDIA && format.channels == 6 && format.sampleRate == 48_000 &&
                format.rtpClockRate == 48_000
        else format.channels in 1..2 && format.sampleRate in 8000..48000
        if (input == null || id.audioType != format.audioType || format.rtpClockRate <= 0 || !supported) {
            stats = stats.copy(otherAudio = "未播放的音频流 ${id.type} · ${format.codec} · ${format.sampleRate} Hz · ${format.channels} 声道")
            return
        }
        if (input == Input.MEDIA) {
            val previous = streams[input]
            if (id.type != 103) suspendedMusic = null
            else if (previous != null && previous.id.type != 103)
                suspendedMusic = Stream(previous.id, previous.format)
        }
        removeStream(input)
        val stream = Stream(id, format)
        streams[input] = stream
        describeStream(id, input, format)
        if (sink != null) startAudio(input, stream, firstSample, startUs)
    }

    private fun describeStream(id: AudioStreamId, input: Input, format: AudioFormat) {
        val description = format.unrecognizedBits?.let {
            "${id.type} · 原始格式未知 (0x${it.toULong().toString(16)}) · 兼容解码"
        } ?: "${id.type} · ${format.codec} · ${format.sampleRate} Hz · ${format.channels} 声道 · RTP ${format.rtpClockRate} Hz"
        stats = if (input == Input.MEDIA) stats.copy(audio = "媒体 $description", audioIssue = "",
            pcmRate = 0, pcmChannels = 0, pcmChunk = 0)
            else stats.copy(prompt = "提示 $description")
    }

    private fun startAudio(input: Input, stream: Stream, firstSample: Int, startUs: Long) {
        stream.pump = AudioPump(stream.format, firstSample, startUs,
            { owner, block -> emitPcm(input, owner, block) }, { audioDrops.incrementAndGet() }) { message ->
            val buffered = synchronized(this) {
                if (streams[input] !== stream) return@AudioPump
                stats = stats.copy(audioIssue = message)
                stream.id.type == 103
            }
            if (buffered) onBufferedStatus(message, true)
        }.also { it.start() }
    }

    @Synchronized override fun onAudioSetup(id: AudioStreamId, ready: Boolean) {
        if (closed) return
        val media = input(id) == Input.MEDIA
        val kind = if (media) "音乐" else if (input(id) == Input.PROMPT) "提示" else "其他"
        setupStates["${id.type} $kind"] = ready
        if (media) {
            if (firstSetupNs == 0L) firstSetupNs = System.nanoTime()
            if (ready) stats = stats.copy(mediaSetup = true)
        }
    }

    @Synchronized override fun onAudioPacket(id: AudioStreamId, valid: Boolean) {
        if (!closed && input(id) == Input.MEDIA) mediaPacket(valid)
    }

    private fun mediaPacket(valid: Boolean) {
        stats = if (valid) stats.copy(mediaPackets = stats.mediaPackets + 1,
            firstPacketMs = stats.firstPacketMs ?: if (firstSetupNs != 0L)
                (System.nanoTime() - firstSetupNs) / 1_000_000 else null)
        else stats.copy(rejectedPackets = stats.rejectedPackets + 1)
    }

    @Synchronized override fun onMicrophoneStarted(id: AudioStreamId, config: com.shilapi.xcertplay.airplay.MicrophoneConfig) {
        if (!closed) microphone?.start(id, config)
    }

    override fun onMicrophoneStopped(id: AudioStreamId) { microphone?.stop(id) }

    @Synchronized override fun onBufferedPacket(valid: Boolean) {
        if (!closed) mediaPacket(valid)
        if (!closed) stats = if (valid) stats.copy(bufferedPackets = stats.bufferedPackets + 1)
            else stats.copy(bufferedRejected = stats.bufferedRejected + 1)
    }

    @Synchronized override fun onBufferedRate(rate: Int) {
        if (!closed) stats = stats.copy(bufferedRate = rate)
    }

    override fun onBufferedStatus(message: String, fallback: Boolean) {
        synchronized(this) {
            if (closed || stats.bufferedFailure.isNotEmpty()) return
            stats = stats.copy(bufferedStatus = message, bufferedFailure = if (fallback) message else "")
        }
        if (fallback) retryStereo(message)
    }

    @Synchronized private fun pumpFor(id: AudioStreamId, format: AudioFormat?, sample: Int): AudioPump? {
        val input = input(id) ?: return null
        if (sink == null) return null
        if (input == Input.MEDIA && streams[input] == null && format != null) {
            val previous = suspendedMusic ?: return null
            if (previous.id != id || previous.format != format) return null
            startStream(id, format, sample, System.nanoTime() / 1000)
        }
        val stream = streams[input] ?: return null
        if (stream.id != id || (format != null && stream.format != format)) return null
        if (stream.pump == null) startAudio(input, stream, sample, System.nanoTime() / 1000)
        return stream.pump
    }

    override fun onBufferedUnit(id: AudioStreamId, unit: BufferedMusicUnit, sample: Int) {
        if (id.type == 103) pumpFor(id, null, sample)?.acceptBuffered(unit, sample)
    }

    override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
        // Enqueue outside the lock. emitPcm checks ownership again before delivery.
        if (format.codec != AudioCodecKind.APAC) pumpFor(id, format, sample)?.accept(rtp, sample)
    }

    internal fun finishRecording() {
        val (session, pumps) = synchronized(this) { mix to streams.values.mapNotNull { it.pump } }
        pumps.forEach { it.finishRecording() }
        drain(session, end = true)
    }

    @Synchronized override fun onAudioDuck(ducked: Boolean) {
        if (sink != null) synchronized(mix.bus) { mix.bus.duck(ducked, System.nanoTime() / 1000) }
    }

    @Synchronized override fun onAudioStopped(id: AudioStreamId) {
        if (suspendedMusic?.id == id) suspendedMusic = null
        val input = input(id) ?: return
        if (streams[input]?.id != id) return
        removeStream(input)
    }

    private fun removeStream(input: Input) {
        val stream = streams.remove(input) ?: return
        stream.pump?.close()
        synchronized(mix.bus) { mix.bus.clear(input) }
    }

    private fun emitPcm(input: Input, owner: AudioPump, block: PcmBlock) {
        val target: MediaSink
        val session = synchronized(this) {
            target = sink ?: return
            val stream = streams[input] ?: return
            if (stream.pump !== owner) return
            // This buffer may later be zeroed in place by the user's mute switch.
            if (input == Input.MEDIA) mix.decoded.accept(block.pcm16le, block.channels, block.sampleRate)
            if (stream.format != owner.format) {
                stream.format = owner.format
                describeStream(stream.id, input, owner.format)
            }
            stats = if (input == Input.PROMPT) stats.copy(promptBlocks = stats.promptBlocks + 1)
                else stats.copy(pcmBytes = stats.pcmBytes + block.pcm16le.size,
                    apacFrames = stats.apacFrames + if (owner.format.codec == AudioCodecKind.APAC) 1 else 0,
                    blocks = stats.blocks + 1, lastAudioUs = block.ptsUs, pcmRate = block.sampleRate,
                    pcmChannels = block.channels, pcmChunk = block.pcm16le.size)
            mix
        }
        if (target is NativePcmOutput) {
            if (input == Input.MEDIA) target.pcm(block)
            return
        }
        val bus = session.bus
        synchronized(bus) {
            // A pump may have been replaced between lookup and acquiring the bus.
            if (!owner.running || session.retired) return
            bus.push(input, block.pcm16le, block.sampleRate, block.channels, block.ptsUs, System.nanoTime() / 1000)
            if (session.tick == null && bus.pending) {
                session.tick = mixClock.scheduleWithFixedDelay({ drain(session) }, 0, 10, TimeUnit.MILLISECONDS)
            }
        }
    }

    // Serialize the final recording flush with the scheduled tick. Never acquire the
    // session lock inside the bus lock, or hold either lock across a downstream write.
    private fun drain(session: Mix, end: Boolean = false): Unit = synchronized(session) {
        val target: MediaSink
        val both = synchronized(this) {
            if (mix !== session) return
            target = sink ?: return
            streams.size > 1
        }
        val bus = session.bus
        val now = System.nanoTime() / 1000
        val through = if (end) Long.MAX_VALUE else now - 40_000
        val soloThrough = if (end || !both) Long.MAX_VALUE else now - 20_000
        // A short scheduler stall can delay either the RTP socket or its decoder.
        // Extend the deadline only at a missing packet boundary, not for the whole song.
        val continuationThrough = if (end || !both) Long.MAX_VALUE else now - 100_000
        while (true) {
            val block = synchronized(bus) {
                if (session.retired) return
                val next = bus.read(through, soloThrough, continuationThrough)
                if (!bus.pending) session.stopClock()
                next
            } ?: return
            if (block.channels == 6) target.audio51(block.pcm, block.ptsUs)
            else target.audio(block.pcm, block.ptsUs)
        }
    }

    // Media reports do not depend on whether a video keyframe has arrived. Never let
    // an old command cross a PAUSE, car reconnect, or source switch.
    @Synchronized override fun mediaKey(key: MediaKey): Boolean {
        val send = sendMedia ?: return false
        if (closed || sink == null || queuedKeys >= 8) return false
        val epoch = attachments
        val received = System.nanoTime()
        queuedKeys++
        control.execute {
            val current = synchronized(this) { !closed && sink != null && epoch == attachments }
            val ok = current && System.nanoTime() - received < 1_000_000_000L &&
                runCatching { send(key.mediaIndex()) }.getOrDefault(false)
            synchronized(this) {
                queuedKeys--
                stats = if (ok) stats.copy(mediaKeys = stats.mediaKeys + 1)
                    else stats.copy(mediaKeyFailures = stats.mediaKeyFailures + 1)
            }
        }
        return true
    }

    // Indices into the Consumer Control usage array in AirPlayHid.mediaHidDevice.
    private fun MediaKey.mediaIndex() = when (this) {
        MediaKey.PLAY -> 1
        MediaKey.PAUSE -> 2
        MediaKey.TOGGLE -> 3
        MediaKey.NEXT -> 4
        MediaKey.PREVIOUS -> 5
    }

    @Synchronized override fun touch(event: CarTouch) {
        val output = plan ?: return
        if (!inputReady && event.action != CarTouch.CANCEL) return
        val contacts = pointerIds.translate(event, output.streamWidth, output.streamHeight) ?: return
        uplink.post(contacts, event.action == CarTouch.MOVE)
    }

    @Synchronized fun previewTouch(event: MotionEvent, width: Int, height: Int): Boolean {
        val output = plan ?: return false
        if (!inputReady) return false
        val layout = CarPlayVideoLayout.fit(output.streamWidth, output.streamHeight, width, height)
        if (event.actionMasked == MotionEvent.ACTION_DOWN && !layout.contains(event.x, event.y)) return false
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) uplink.release()
        else uplink.post(CarPlayTouchMapper.contacts(event, layout), event.actionMasked == MotionEvent.ACTION_MOVE)
        return true
    }

    private fun cancelInput() {
        inputReady = false
        pointerIds.clear()
        uplink.release()
    }

    @Synchronized override fun close() {
        if (closed) return
        pause()
        closed = true
        streams.clear()
        suspendedMusic = null
        mixClock.shutdownNow()
        onScreenStreamActive(SCREEN, false)
        music.close()
        microphone?.close()
        uplink.close()
        control.shutdownNow()
    }

    internal companion object {
        const val SCREEN = 110
        private val PROMPT_TYPES = setOf("default", "alert", "navigation", "guidance")
        private val MEDIA_STREAMS = setOf(100, 102, 103)
    }
}
