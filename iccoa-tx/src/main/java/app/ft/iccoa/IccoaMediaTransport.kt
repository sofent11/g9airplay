// Modified for CarBridge: isolate source callbacks, expose post-write counters, cancel interrupted taps.
package app.ft.iccoa

import android.net.Network
import dev.carbridge.core.MediaSink
import dev.carbridge.core.PcmMeter
import dev.carbridge.core.NowPlaying
import dev.carbridge.core.Surround51
import dev.carbridge.core.SpeakerTestSink
import app.ft.core.DiagLog
import app.ft.projection.CarTouch
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Owns only WFD sockets and bounded media queues; no CarLife service or framing. */
internal class IccoaMediaTransport(
    private val network: Network,
    private val peer: String,
    private val decryptInput: (ByteArray) -> ByteArray,
    private val onPlay: (IccoaVideoConfig) -> Unit,
    private val onPause: () -> Unit,
    private val onKeyframe: () -> Unit,
    private val onTouch: (CarTouch, IccoaVideoConfig) -> Unit,
    private val onKey: (CarKey?) -> Unit,
    private val onClosed: (String, IccoaCloseReason) -> Unit,
    private val audio: IccoaAudioNegotiation = IccoaAudioNegotiation()
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val rtpPacketCount = AtomicLong(0)
    private val rtpVideoFrames = AtomicLong(0)
    private val rtpAudioFrames = AtomicLong(0)
    private val audioBytes = AtomicLong(0)
    private val discreteBlocks = AtomicLong()
    private val downmixedBlocks = AtomicLong()
    val audioPath get() = audio.path
    @Volatile private var surroundFailure = false
    private val rtpKeyFrames = AtomicLong(0)
    @Volatile private var longestWriteMs = 0L
    @Volatile private var slowWrites = 0L
    fun stats() = StreamStats(rtpVideoFrames.get(), rtpAudioFrames.get(), rtpKeyFrames.get(), rtpPacketCount.get(),
        aac?.delayUs ?: 0L, aac?.droppedFrames ?: 0L,
        queue.videoOverflows, queue.audioEvictions, longestWriteMs, slowWrites, audio.path, audioBytes.get(),
        discreteBlocks.get(), downmixedBlocks.get(), surroundFailure, encoderLevel = feed?.encoderLevel(),
        audioTiming = muxer?.audioTiming)

    private val executor = Executors.newCachedThreadPool { Thread(it, "ICCOA-media") }
    private val watchdog = Executors.newSingleThreadScheduledExecutor { Thread(it, "ICCOA-RTP-watch") }
    private val queue = IccoaStreamQueue()
    private var rtspServer: ServerSocket? = null
    private var inputServer: IccoaInputServer? = null
    @Volatile private var rtsp: IccoaRtsp? = null
    @Volatile private var videoSocket: Socket? = null
    @Volatile private var muxer: IccoaTsMuxer? = null
    @Volatile private var feed: IccoaMediaFeed? = null
    @Volatile private var writingAt = 0L
    @Volatile private var aac: IccoaAacEncoder? = null
    @Volatile private var videoConfig: IccoaVideoConfig? = null

    fun queryPlayback(done: (PlaybackSample) -> Unit) {
        val current = rtsp
        if (current == null) return done(PlaybackSample(PlaybackResult.NOT_SENT))
        try {
            executor.execute { current.queryPlayback(done) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            done(PlaybackSample(PlaybackResult.NOT_SENT))
        }
    }

    /** Must complete before AuthConfirm tells the car our ports are ready. */
    fun start() {
        try {
            rtspServer = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(7236), 2) }
            inputServer = IccoaInputServer(InetSocketAddress(4321), InetAddress.getByName(peer),
                ::input, { DiagLog.i("ICCOA", it) })
            executor.execute {
                accept(rtspServer!!) { socket ->
                    val session = IccoaRtsp(socket, ::play, { onPause() }, onKeyframe, ::fail, audio, ::prepare51)
                    synchronized(this) {
                        if (closed.get()) {
                            session.close()
                            return@accept
                        }
                        rtsp = session
                    }
                    session.run()
                }
            }
            executor.execute {
                try { inputServer!!.run() }
                catch (e: Exception) { if (!closed.get()) fail("UIBC 4321: ${e.javaClass.simpleName}", IccoaFailurePolicy.channel(e)) }
            }
            executor.execute { output() }
            watchdog.scheduleWithFixedDelay({
                val started = writingAt
                // Break blocked TCP socket writes after 5s so the media output thread cannot wedge.
                if (started > 0 && System.nanoTime() - started > TimeUnit.SECONDS.toNanos(5)) {
                    runCatching { videoSocket?.close() }
                    fail("车机媒体发送超时（RTP）", IccoaCloseReason.TRANSPORT_FAILURE)
                }
            }, 1, 1, TimeUnit.SECONDS)
        } catch (e: Exception) { close(); throw e }
    }

    /** Accepts a single RTSP connection from [peer] and drives its session loop. */
    private fun accept(server: ServerSocket, handler: (Socket) -> Unit) {
        try {
            while (!closed.get()) {
                val socket = server.accept()
                if (socket.inetAddress.hostAddress != peer) { socket.close(); continue }
                DiagLog.i("ICCOA", "Car connected to WFD RTSP control server | port=7236 peer=$peer")
                // RTSP owns one connection; a fresh session creates a fresh listener.
                try { handler(socket) } finally { runCatching { socket.close() } }
                return
            }
        } catch (e: Exception) { if (!closed.get()) fail("RTSP listener 7236: ${e.javaClass.simpleName}", IccoaFailurePolicy.channel(e)) }
    }

    /** Reserve the actual encoder before M4. No six-channel offer if setup fails locally. */
    private fun prepare51(): Boolean {
        val encoder = try {
            IccoaAacEncoder(queue::audio, { reason ->
                if (audio.path?.surround == true) {
                    surroundFailure = true
                    fail("5.1 编码失败 · $reason", IccoaCloseReason.TRANSPORT_FAILURE)
                }
            }, surround = true)
        } catch (_: Exception) { return false }
        synchronized(this) {
            if (closed.get()) { encoder.close(); return false }
            aac = encoder
        }
        return true
    }

    /**
     * Handles RTSP `PLAY` by opening the TCP RTP/TS socket over [network] and initializing
     * the muxer and AAC encoder on first play, or requesting an immediate keyframe on resume.
     */
    private fun play(config: IccoaVideoConfig) {
        if (closed.get()) return
        videoConfig = config
        // CarLinkSender handles duplicate PLAY and fresh PLAY separately.
        if (muxer != null) { onPlay(config); return }
        var socket: Socket? = null
        try {
            // Bind the outbound RTP socket to the Wi-Fi P2P/softAP network rather than default routes.
            val pinned = network.socketFactory.createSocket()
            socket = pinned
            synchronized(this) {
                if (closed.get()) { pinned.close(); return }
                videoSocket = pinned
            }
            pinned.tcpNoDelay = true
            pinned.sendBufferSize = 512 * 1024
            pinned.connect(InetSocketAddress(config.host, config.rtpPort), 4000)
            if (closed.get()) { pinned.close(); return }
            val surround = audio.path?.surround == true
            val sender = IccoaTsMuxer(BufferedOutputStream(pinned.getOutputStream(), 65536), audio.trial, surround)
            val encoder = when {
                audio.trial != null -> null
                surround -> requireNotNull(aac)
                else -> {
                    // A rejected 5.1 M4 leaves a reserved but unused encoder.
                    aac?.close()
                    IccoaAacEncoder(queue::audio, ::fail)
                }
            }
            synchronized(this) {
                if (closed.get()) { encoder?.close(); pinned.close(); return }
                aac = encoder
                muxer = sender
            }
            DiagLog.i("ICCOA", "Car started WFD media playback over RTP/TCP | width=${config.width} height=${config.height} fps=${config.fps} rtpPort=${config.rtpPort}")
            onPlay(config)
        } catch (e: Exception) {
            runCatching { socket?.close() }
            synchronized(this) { if (videoSocket === socket) videoSocket = null }
            if (!closed.get()) fail("RTP: ${e.javaClass.simpleName}", IccoaFailurePolicy.channel(e))
        }
    }

    fun pause() {
        feed?.close()
        feed = null
    }

    /** Keep RTSP, RTP sequence, TS continuity and the AAC encoder alive across source changes. */
    fun resume(onMusic: (NowPlaying?) -> Unit = {}): MediaSink {
        check(!closed.get() && feed == null)
        val encode = if (audio.trial == null) requireNotNull(aac)::pcm else null
        return IccoaMediaFeed(queue, encode, onKeyframe, aac?.surround == true, onMusic) { discrete ->
            if (discrete) discreteBlocks.incrementAndGet() else downmixedBlocks.incrementAndGet()
        }.also { feed = it }
    }

    /** Dedicated writer loop that drains [queue], muxes into MPEG-TS/RTP, and logs periodic stats. */
    private fun output() {
        var sentFirstFrame = false
        var sentFirstAudio = false
        var appliedConfig: ByteArray? = null
        var lastSlowWrite = 0L
        var reportAt = System.nanoTime()
        var videoFrames = 0
        var videoBytes = 0L
        var maxVideoAgeMs = 0L
        var maxWriteMs = 0L
        try {
            while (!closed.get()) {
                val frame = queue.poll(100) ?: continue
                // Skip frames belonging to a pre-pause epoch.
                if (!queue.current(frame)) continue
                val sender = muxer ?: continue
                writingAt = System.nanoTime()
                val beforePackets = sender.writtenRtpPackets
                if (frame.video) {
                    val config = requireNotNull(frame.config)
                    // Compare by reference so configure() triggers a single re-apply on the writer thread.
                    if (appliedConfig !== config) {
                        sender.configure(config)
                        appliedConfig = config
                    }
                    sender.video(frame.data, frame.key, frame.pts)
                } else {
                    // Filter stale inputs on capture time first. ADTS cannot signal AAC priming,
                    // so compensate only in the timestamp written to the transport stream.
                    sender.audio(frame.data, frame.pts - (aac?.delayUs ?: 0L), frame.epoch)
                }
                val finished = System.nanoTime()
                rtpPacketCount.addAndGet(sender.writtenRtpPackets - beforePackets)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(finished - writingAt)
                writingAt = 0
                if (elapsedMs > longestWriteMs) longestWriteMs = elapsedMs
                if (elapsedMs >= 100) slowWrites++
                maxWriteMs = maxOf(maxWriteMs, elapsedMs)
                if (frame.video) {
                    rtpVideoFrames.incrementAndGet()
                    if (frame.key && rtpKeyFrames.incrementAndGet() == 1L)
                        DiagLog.i("ICCOA", "Wrote first H.264 keyframe to RTP/TS stream | event=FIRST_KEY_FRAME_WRITTEN packets=${rtpPacketCount.get()} bytes=${frame.data.size}")
                    videoFrames++
                    videoBytes += frame.data.size
                    maxVideoAgeMs = maxOf(maxVideoAgeMs, (finished / 1000 - frame.pts) / 1000)
                } else {
                    audioBytes.addAndGet(frame.data.size.toLong())
                    rtpAudioFrames.incrementAndGet()
                }
                val reportMs = TimeUnit.NANOSECONDS.toMillis(finished - reportAt)
                if (reportMs >= 10_000) {
                    DiagLog.i("ICCOA", "Periodic RTP media stream stats | windowMs=$reportMs fps=${videoFrames * 1000L / reportMs} kbps=${videoBytes * 8 / reportMs} maxAgeMs=$maxVideoAgeMs maxWriteMs=$maxWriteMs packetsTotal=${rtpPacketCount.get()} videoTotal=${rtpVideoFrames.get()} audioTotal=${rtpAudioFrames.get()} keyTotal=${rtpKeyFrames.get()}")
                    reportAt = finished
                    videoFrames = 0; videoBytes = 0; maxVideoAgeMs = 0; maxWriteMs = 0
                }
                if (elapsedMs >= 100 && finished - lastSlowWrite > TimeUnit.SECONDS.toNanos(5)) {
                    lastSlowWrite = finished
                    DiagLog.i("ICCOA", "Slow RTP socket write detected for ${if (frame.video) "video" else "audio"} frame | elapsedMs=$elapsedMs bytes=${frame.data.size} video=${frame.video}")
                }
                if (frame.video && !sentFirstFrame) {
                    sentFirstFrame = true
                    DiagLog.i("ICCOA", "Wrote first video frame to RTP/TS stream | bytes=${frame.data.size} key=${frame.key}")
                }
                if (!frame.video && !sentFirstAudio) {
                    sentFirstAudio = true
                    DiagLog.i("ICCOA", "Wrote first audio frame to RTP/TS stream | bytes=${frame.data.size}")
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) { if (!closed.get()) fail("Media output: ${e.javaClass.simpleName}", IccoaFailurePolicy.channel(e)) }
    }

    /** Reads UIBC touch/key events from [socket] and releases any held touch on clean EOF. */
    private fun input(socket: Socket) {
        socket.soTimeout = 0
        var lastTouch: Pair<CarTouch, IccoaVideoConfig>? = null
        val gesture = IccoaInputGesture {
            lastTouch?.let { (touch, video) -> onTouch(touch.copy(action = CarTouch.CANCEL), video) }
            DiagLog.i("ICCOA", "UIBC input stream closed cleanly; released active touch gesture")
        }
        val json = IccoaInputJson { event ->
            if (event.optInt("type") == 1) {
                val video = videoConfig ?: return@IccoaInputJson
                val touch = IccoaInputEvent.touch(event, video) ?: return@IccoaInputJson
                if (touch.action != CarTouch.MOVE) DiagLog.i("ICCOA",
                    "Received car UIBC touch ${touchActionName(touch.action)} | action=${touch.action} x=${touch.x} y=${touch.y} dst=${video.width}x${video.height}" +
                        " source=${event.optInt("width")}x${event.optInt("height")} raw=${event.optDouble("x0")},${event.optDouble("y0")}")
                gesture.accept(touch.action)
                lastTouch = touch to video
                onTouch(touch, video)
            } else if (event.has("keycode")) {
                onKey(CarKey.uibc(event))
            }
        }
        IccoaInputReader.read(socket.getInputStream(), decryptInput, json) { DiagLog.i("ICCOA", it) }
        gesture.finish()
    }

    private fun touchActionName(action: Int): String = when (action) {
        CarTouch.DOWN -> "DOWN"
        CarTouch.UP -> "UP"
        CarTouch.MOVE -> "MOVE"
        CarTouch.POINTER_DOWN -> "POINTER_DOWN"
        CarTouch.POINTER_UP -> "POINTER_UP"
        else -> "UNKNOWN"
    }

    /** Propagates the first transport failure once via [onClosed]. */
    private fun fail(reason: String, cause: IccoaCloseReason = IccoaCloseReason.FAILED) {
        if (!closed.get()) onClosed(reason, cause)
    }

    /** Closes all WFD servers/sockets, stops audio encoding, and shuts down worker pools. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        DiagLog.i("ICCOA", "Closed ICCOA media transport | packets=${rtpPacketCount.get()} videoFrames=${rtpVideoFrames.get()} keyFrames=${rtpKeyFrames.get()} audioFrames=${rtpAudioFrames.get()}")
        runCatching { rtspServer?.close() }; runCatching { inputServer?.close() }
        runCatching { rtsp?.close() }; runCatching { videoSocket?.close() }
        synchronized(this) { aac?.close(); aac = null }
        muxer = null; pause()
        watchdog.shutdownNow(); executor.shutdownNow()
    }
}

/** Each PLAY owns a short-lived sink. A stopped producer cannot write into its successor. */
internal class IccoaMediaFeed(
    private val queue: IccoaStreamQueue,
    private val encode: ((ByteArray, Long, Long) -> Unit)?,
    private val onKeyframe: () -> Unit,
    private val surround: Boolean = false,
    private val onMusic: (NowPlaying?) -> Unit = {},
    private val routed51: (Boolean) -> Unit = {}
) : SpeakerTestSink, AutoCloseable {
    private var config = byteArrayOf()
    private var active = true
    private val level = PcmMeter()
    @Synchronized fun encoderLevel() = level.snapshot()

    init { queue.resume(System.nanoTime() / 1000) }

    @Synchronized override fun nowPlaying(track: NowPlaying?) {
        if (active) onMusic(track)
    }

    @Synchronized override fun configure(bytes: ByteArray) {
        if (active) config = bytes.copyOf()
    }

    @Synchronized override fun frame(data: ByteArray, key: Boolean, ptsUs: Long) {
        if (active && queue.video(data, key, ptsUs, config)) onKeyframe()
    }

    private fun submit(pcm: ByteArray, ptsUs: Long, epoch: Long) {
        level.accept(pcm, if (surround) Surround51.CHANNELS else 2, 48_000)
        checkNotNull(encode).invoke(pcm, ptsUs, epoch)
    }

    @Synchronized override fun audio(pcm: ByteArray, ptsUs: Long) {
        if (active) queue.audioEpoch()?.let {
            submit(if (surround) Surround51.frontOnly(pcm) else pcm, ptsUs, it)
        }
    }

    @Synchronized override fun audio51(pcm: ByteArray, ptsUs: Long) {
        if (active) queue.audioEpoch()?.let {
            submit(if (surround) pcm else Surround51.downmix(pcm), ptsUs, it)
            routed51(surround)
        }
    }

    @Synchronized override fun testFrame(data: ByteArray, ptsUs: Long) {
        check(encode == null)
        if (active) queue.audioEpoch()?.let { queue.audio(data, ptsUs, it) }
    }

    @Synchronized override fun close() {
        if (!active) return
        active = false
        queue.pause()
    }
}

/** Balanced JSON objects can span TCP records; quoted braces do not delimit an object. */
internal class IccoaInputJson(private val emit: (JSONObject) -> Unit) {
    private val buffer = StringBuilder()

    /** Verifies no trailing partial JSON object remained buffered when the stream closed. */
    fun finish() {
        if (buffer.isNotBlank()) throw java.io.EOFException("Incomplete UIBC JSON")
    }

    /** Appends UTF-8 [bytes] and emits every complete top-level JSON object found. */
    fun accept(bytes: ByteArray) {
        buffer.append(bytes.toString(Charsets.UTF_8))
        require(buffer.length <= 65536) { "UIBC object too large" }
        var depth = 0; var quoted = false; var escaped = false; var start = -1; var consumed = 0
        for (i in buffer.indices) {
            val c = buffer[i]
            if (quoted) {
                // Ignore escaped quotes and braces inside JSON string literals.
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{' -> { if (depth++ == 0) start = i }
                '}' -> if (depth > 0 && --depth == 0) {
                    emit(JSONObject(buffer.substring(start, i + 1))); consumed = i + 1
                }
            }
        }
        if (consumed > 0) buffer.delete(0, consumed)
        // Drop accumulated whitespace/garbage between objects if the buffer grows past 4 KiB.
        if (depth == 0 && buffer.length > 4096) buffer.clear()
    }
}
