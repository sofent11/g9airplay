package dev.carbridge

import android.os.Handler
import android.os.Looper
import app.ft.projection.CarTouch
import app.ft.projection.VideoPlan
import dev.carbridge.core.MediaKey
import dev.carbridge.core.MediaSink
import dev.carbridge.core.ProjectionSource
import dev.carbridge.core.withSound
import dev.carbridge.rx.PhoneSession

/** The standby or test source keeps playing during USB pairing. Only an active phone session takes over. */
internal class PhoneProjection(
    private val requested: VideoPlan,
    private val audible: () -> Boolean,
    private val message: (String) -> Unit,
    private val activate: (PhoneProjection) -> Unit,
    private val fallback: (String) -> Unit,
    private val retry: (String) -> Unit = fallback,
) : ProjectionSource, PhoneSession.Listener {
    companion object {
        const val LIVE = "USB CarPlay · 正在直通 iPhone 画面"
    }
    var displaying = false
        private set
    private val main = Handler(Looper.getMainLooper())
    private var link: PhoneSession? = null
    private var closed = false
    var selected = false
        private set
    val stats get() = link?.source?.snapshot()

    // BridgeService owns the USB session. Losing just the vehicle socket detaches
    // media and releases any held contacts while the authorized phone stays online.
    val vehicleOutput = object : ProjectionSource by this {
        override fun close() = pause()
    }

    fun start(open: (VideoPlan, PhoneSession.Listener) -> PhoneSession) {
        try {
            link = open(requested, this)
            requireNotNull(link).start()
        } catch (e: Exception) {
            ended("无法启动 USB 接收 · ${e.javaClass.simpleName}")
        }
    }

    private fun dispatch(action: () -> Unit) {
        main.post { if (!closed) action() }
    }

    override fun progress(message: String) = dispatch { this.message(message) }
    override fun ended(message: String) = dispatch { fallback(message) }
    override fun retryStereo(reason: String) = dispatch { retry(reason) }
    override fun ready() = dispatch {
        if (!selected) {
            selected = true
            activate(this)
        }
    }

    private val firstFrame = Runnable { fallback("等待 iPhone 视频关键帧超时") }
    private var playback = 0L

    override fun play(plan: VideoPlan, sink: MediaSink) {
        if (plan.streamWidth != requested.streamWidth || plan.streamHeight != requested.streamHeight ||
            plan.fps != requested.fps) {
            ended("车机视频规格已变更，请重新接入 iPhone")
            return
        }
        val receiver = requireNotNull(link).source
        val generation = ++playback
        main.postDelayed(firstFrame, 12_000)
        val output = object : MediaSink by sink.withSound(audible) {
            private var first = true
            override fun frame(data: ByteArray, key: Boolean, ptsUs: Long) {
                sink.frame(data, key, ptsUs)
                if (first && key) {
                    first = false
                    dispatch {
                        if (generation == playback) {
                            main.removeCallbacks(firstFrame)
                            displaying = true
                            message(LIVE)
                        }
                    }
                }
            }
        }
        try {
            receiver.play(plan, output) { reason ->
                dispatch { if (generation == playback && stats?.videoIssue == reason) fallback(reason) }
            }
        } catch (_: IllegalStateException) {
            // USB may have been unplugged between RECORD on the worker and PLAY on main.
            ended("iPhone 会话已关闭")
            return
        }
        message("USB CarPlay · 等待 iPhone 画面")
    }

    override fun touch(event: CarTouch) { link?.source?.touch(event) }
    override fun mediaKey(key: MediaKey) = !closed && selected && link?.source?.mediaKey(key) == true
    override fun requestKeyframe() { link?.source?.requestKeyframe() }
    override fun pause() {
        displaying = false
        playback++
        main.removeCallbacks(firstFrame)
        link?.source?.pause()
    }
    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        link?.close()
        link = null
    }
}
