package app.ft.iccoa

import android.content.Context
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.ft.projection.VideoPlan
import dev.carbridge.core.ProjectionSource
import dev.carbridge.core.PcmLevel
import dev.carbridge.core.SpeakerTrial

/** Counts successful local socket writes, not playback acknowledgements from the head unit. */
data class StreamStats(
    val video: Long = 0, val audio: Long = 0, val keyframes: Long = 0, val packets: Long = 0,
    val aacDelayUs: Long = 0, val droppedPcmFrames: Long = 0,
    val videoOverflows: Long = 0, val audioEvictions: Long = 0,
    val longestWriteMs: Long = 0, val slowWrites: Long = 0,
    val audioPath: IccoaAudioPath? = null, val audioBytes: Long = 0,
    val discreteBlocks: Long = 0, val downmixedBlocks: Long = 0, val surroundFailure: Boolean = false,
    val musicWrites: Int = 0, val musicPending: Boolean = false,
    val keySummary: String = "",
    val playerWrite: PlayerWrite? = null, val playerPending: Boolean = false,
    val playerQueued: Int = 0, val remotePlayback: List<String> = emptyList(),
    val encoderLevel: PcmLevel? = null,
    val audioTiming: AudioPacketTiming? = null,
    val audioPortRequests: Int = 0,
    val incomingPlayerMessages: Int = 0,
    val playbackReport: PlaybackReport? = null,
)

/** Main-thread owner of one PIN or verified QUICK connection. Never reuse after close. */
class CarLinkSender(
    context: Context,
    private var source: ProjectionSource,
    private val status: (String) -> Unit,
    private val askPin: () -> Unit,
    private val ended: (String, IccoaCloseReason) -> Unit,
    private val verified: (quick: Boolean, remembered: Boolean) -> Unit = { _, _ -> },
    private val speakerTrial: SpeakerTrial? = null,
    private val prefer51: Boolean = false
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val music = IccoaMusicInfo()
    private val keys = IccoaMediaKeys()
    private val audio = IccoaAudioPlayerState(speakerTrial)
    private var audioPortRequests = 0
    private var incomingPlayerMessages = 0
    private var remotePlayback = emptyList<String>()
    private var transport: IccoaMediaTransport? = null
    private var video: IccoaVideoConfig? = null
    private var closed = false
    private var playing = false
    // Keep silent AAC flowing for timing, but only request car audio when the user enables it.
    var audioEnabled = true
        set(value) {
            if (field == value) return
            probe.interrupt()
            field = value
            if (streaming) syncPlayer()
        }
    val streaming get() = playing && !closed
    private var startedAt: Long? = null
    private var longestPlay = 0L
    // A stable PLAY still replenishes the retry budget if a PAUSE precedes the loss.
    val playingMillis get() = maxOf(longestPlay, startedAt?.let { SystemClock.elapsedRealtime() - it } ?: 0L)
    @Volatile private var generation = 0L
    val plan: VideoPlan? get() = video?.let(IccoaVideoPlan::from)
    private val timeout = Runnable { stopWith("连接超时，请检查车机互联页面和手机 Wi-Fi 提示") }
    private val retryControl = Runnable { flushControl() }
    private val session = IccoaSession(
        context, onStatus = { if (!closed) status(it) },
        onPinRequired = { if (!closed) askPin() },
        onReady = ::openMedia,
        onMessage = ::onMessage,
        onClosed = { reason, cause -> dispatch { stopWith(reason, cause) } },
        onControlReady = { dispatch { audio.controlReady(); music.controlReady(); flushControl() } },
        trustedCarName = IccoaQuickTrustPolicy.PRIMARY_TRUST_SCOPE,
        onVerified = { quick, remembered -> if (!closed) verified(quick, remembered) }
    )

    private val probe = IccoaPlaybackProbe(
        now = SystemClock::elapsedRealtime,
        after = { ms, action -> main.postDelayed({ action() }, ms) },
        send = session::sendControl,
        read = { done ->
            transport?.queryPlayback { sample -> dispatch { done(sample) } }
                ?: done(PlaybackSample(PlaybackResult.NOT_SENT))
        }
    )

    fun queryPlayback(round: Int?): Boolean = streaming && probe.start(round)
    fun endPlaybackQuery() = probe.interrupt()

    fun start(address: String, quick: Boolean = false) {
        main.postDelayed(timeout, 180_000)
        try {
            session.start(address, quick)
        } catch (e: Exception) {
            stopWith("启动连接失败 · ${e.javaClass.simpleName}")
        }
    }

    fun submitPin(pin: String) = session.submitPin(pin)
    fun stats() = (transport?.stats() ?: StreamStats()).copy(
        musicWrites = session.musicWrites, musicPending = music.pending, keySummary = keys.summary,
        playerWrite = session.playerWrite, playerPending = audio.pending, playbackReport = probe.report,
        playerQueued = audio.queuedCount, remotePlayback = remotePlayback,
        audioPortRequests = audioPortRequests, incomingPlayerMessages = incomingPlayerMessages
    )

    private fun dispatch(action: () -> Unit) {
        main.post { if (!closed) action() }
    }

    /** Never deliver a control already queued for a previous PLAY to a newly selected source. */
    private fun dispatchInput(action: () -> Unit) {
        val captured = generation
        dispatch { if (playing && generation == captured) action() }
    }

    internal fun onMessage(category: Int, method: Int, body: ByteArray) {
        if (category != 1) return
        if (method == CarKey.METHOD) key(IccoaMediaKeys.Lane.CONTROL, CarKey.control(body))
        else dispatch { control(method, body) }
    }

    private fun key(lane: IccoaMediaKeys.Lane, event: CarKey?) {
        val epoch = generation
        val received = SystemClock.elapsedRealtime()
        dispatch {
            if (epoch == generation) keys.receive(lane, event, received) { key ->
                playing && SystemClock.elapsedRealtime() - received < 1000 && source.mediaKey(key)
            }
        }
    }

    /** Main thread. A change while paused or pairing takes effect on the next PLAY. */
    fun switchSource(next: ProjectionSource) {
        check(!closed)
        check(speakerTrial == null) { "A channel check owns a dedicated WFD session" }
        if (next === source) return
        probe.interrupt()
        if (playing) transport?.pause()
        source.close()
        source = next
        generation++
        keys.reset()
        music.update(null)
        flushControl()
        if (playing) attach(requireNotNull(plan), requireNotNull(transport))
    }

    private fun attach(plan: VideoPlan, output: IccoaMediaTransport) {
        val epoch = generation
        source.play(plan, output.resume { track ->
            dispatch {
                if (playing && epoch == generation) {
                    music.update(track)
                    flushControl()
                }
            }
        })
    }

    // IccoaSession calls this synchronously on main before publishing the phone address.
    internal fun openMedia(network: Network, peer: String) {
        check(!closed && transport == null)
        val output = IccoaMediaTransport(network, peer,
            decryptInput = session::decryptInput,
            onPlay = { config -> dispatch { noteRemote("RTSP PLAY"); play(config) } },
            onPause = { dispatch { noteRemote("RTSP PAUSE"); pause("RTSP PAUSE") } },
            onKeyframe = { dispatchInput { source.requestKeyframe() } },
            onTouch = { touch, config -> dispatchInput {
                if (config == video) {
                    val plan = IccoaVideoPlan.from(config)
                    source.touch(IccoaInputEvent.toStream(touch, config, plan.streamWidth, plan.streamHeight))
                }
            } },
            onKey = { key(IccoaMediaKeys.Lane.UIBC, it) },
            onClosed = { reason, cause -> dispatch { stopWith(reason, cause) } },
            audio = IccoaAudioNegotiation(speakerTrial, prefer51)
        )
        output.start()
        transport = output
        status("媒体通道已就绪，等待车机请求画面")
    }

    private fun noteRemote(command: String) {
        remotePlayback = remotePlayback.takeLast(7) + command
    }

    private fun control(method: Int, body: ByteArray) {
        when (method) {
            IccoaPortNegotiation.REQUEST -> {
                if (IccoaPortNegotiation.requestsAudio(body)) audioPortRequests++
                IccoaPortNegotiation.responseFor(body)?.let {
                    session.sendControl(IccoaPortNegotiation.RESPONSE, it)
                }
            }
            4 -> {
                noteRemote("方法 4")
                video?.let(::play)
            }
            5, 41 -> {
                noteRemote("方法 $method")
                pause("控制方法 $method")
            }
            IccoaAudioPlayerState.METHOD -> incomingPlayerMessages++ // No known acknowledgement semantics.
            IccoaPlaybackProbe.CONFIG_RESPONSE -> probe.config(body)
            26 -> session.sendControl(27, byteArrayOf()) // no launchable apps
        }
    }

    private fun play(config: IccoaVideoConfig) {
        val output = transport ?: return
        if (playing && video == config) {
            source.requestKeyframe()
            return
        }
        if (playing) pause()
        video = config
        playing = true
        startedAt = SystemClock.elapsedRealtime()
        main.removeCallbacks(timeout)
        generation++
        keys.reset()
        val plan = IccoaVideoPlan.from(config)
        attach(plan, output)
        syncPlayer()
        status("正在发送 · ${plan.streamWidth}×${plan.streamHeight} / ${plan.fps} fps")
    }

    private fun pause(remoteCommand: String? = null) {
        if (!playing) return
        probe.interrupt()
        playing = false
        longestPlay = playingMillis
        startedAt = null
        generation++
        keys.reset()
        transport?.pause()
        source.pause()
        music.pause()
        syncPlayer()
        if (remoteCommand != null) status("车机已暂停，等待恢复 · $remoteCommand")
    }

    private fun syncPlayer() {
        if (playing && audioEnabled) audio.play(transport?.audioPath) else audio.pause()
        flushControl()
    }

    private fun flushControl() {
        main.removeCallbacks(retryControl)
        audio.flush { session.sendControl(IccoaAudioPlayerState.METHOD, it) }
        if (!audio.pending) music.flush(session::sendControl)
        if (audio.pending || music.pending) main.postDelayed(retryControl, 500)
    }

    private fun stopWith(reason: String, cause: IccoaCloseReason = IccoaCloseReason.FAILED) {
        if (!closed) try {
            ended(reason, cause)
        } finally {
            close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        source.close()
        transport?.close()
        transport = null
        session.stop()
    }
}
