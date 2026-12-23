package dev.carbridge.demo

import android.content.res.AssetManager
import android.os.Handler
import android.os.Looper
import app.ft.projection.CarTouch
import app.ft.projection.VideoPlan
import dev.carbridge.core.MediaSink
import dev.carbridge.core.withSound
import dev.carbridge.rx.CarPlaySource
import dev.carbridge.rx.LocalHid
import dev.carbridge.rx.M2Recording
import dev.carbridge.rx.ReceiverStats

/** The stored test pattern is immutable. Only UIBC input can change the phone's grid or HID count. */
class ReplaySource(
    private val assets: AssetManager,
    private val onFailure: (String) -> Unit
) : TestSource {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var current: Playback? = null
    private var last: ReplayStats? = null
    @Volatile override var toneEnabled = true
    override var report = TouchReport()
        private set

    override fun play(plan: VideoPlan, sink: MediaSink) {
        pause()
        val playback = Playback(plan, sink)
        current = playback
        playback.worker.start()
    }

    override fun requestKeyframe() {
        // A file cannot synthesize an IDR. Resume at the next complete recorded reference chain.
        current?.receiver?.requestKeyframe()
    }

    override fun touch(event: CarTouch) {
        val playback = current ?: return
        report = report.accept(event, playback.grid)
        playback.receiver.touch(event)
    }

    override fun reset() { report = TouchReport() }

    fun snapshot(): ReplayStats? = current?.snapshot() ?: last

    override fun pause() {
        val playback = current ?: return
        current = null
        playback.worker.interrupt()
        playback.receiver.close()
        last = playback.snapshot()
        report = report.copy(pressed = 0)
    }

    override fun close() = pause()

    private inner class Playback(val plan: VideoPlan, val sink: MediaSink) {
        val grid = Grid(plan.streamWidth, plan.streamHeight)
        private val hid = LocalHid(grid.width, grid.height)
        val receiver = CarPlaySource(hid::encode)
        @Volatile private var lap = 0
        val worker = Thread(::run, "CarBridge-replay")

        fun snapshot() = ReplayStats(lap, receiver.snapshot(), hid.reportHex)

        private fun failed(message: String) {
            main.post { if (current === this) onFailure(message) }
        }

        private fun run() {
            try {
                incompatibility(plan)?.let { return failed(it) }
                if (current !== this) return
                // The direct path never creates a video codec, a Surface or a local AudioTrack.
                receiver.play(plan, sink.withSound { toneEnabled })
                val recording = M2Recording(assets, receiver)
                while (current === this && !Thread.currentThread().isInterrupted) {
                    lap++
                    recording.playOnce()
                    val stats = receiver.snapshot()
                    if (stats.videoIssue.isNotBlank()) return failed(stats.videoIssue)
                    if (stats.audioIssue.isNotBlank()) return failed(stats.audioIssue)
                }
            } catch (e: Exception) {
                if (current === this) failed("回放中断 · ${e.javaClass.simpleName}")
            }
        }
    }

    companion object {
        fun incompatibility(target: VideoPlan): String? {
            val file = M2Recording.plan
            if (target.streamWidth == file.streamWidth && target.streamHeight == file.streamHeight &&
                target.fps >= file.fps) return null
            return "车机协商为 ${target.streamWidth}×${target.streamHeight} / ${target.fps} fps，录像需要 ${file.streamWidth}×${file.streamHeight} / ${file.fps} fps"
        }
    }
}

data class ReplayStats(val lap: Int, val media: ReceiverStats, val lastHid: String?)
