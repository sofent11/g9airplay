package dev.carbridge.demo

import android.content.res.AssetManager
import android.os.Handler
import android.os.Looper
import app.ft.projection.CarTouch
import app.ft.projection.SurfaceEncoder
import app.ft.projection.VideoPlan
import dev.carbridge.core.MediaSink
import dev.carbridge.core.ProjectionSource
import dev.carbridge.core.SpeakerTestSink
import dev.carbridge.rx.ReceiverStats
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Only real car input updates this report, including during a recording playback. */
sealed interface TestSource : ProjectionSource {
    var toneEnabled: Boolean
    val report: TouchReport
    fun reset()
}

/** One instance per selection. Only the main thread mutates the touch report. */
class DemoSource(
    private val assets: AssetManager,
    private val calibrate: Boolean = false,
    private val preferCompatibility: () -> Boolean = { false },
    private val onCompatibility: () -> Unit = {},
    private val sweep: SpeakerSweep? = null,
    private val standby: Boolean = false,
    private val onFailure: (String) -> Unit
) : TestSource {
    private val main = Handler(Looper.getMainLooper())
    private val render = Executors.newSingleThreadScheduledExecutor { Thread(it, "G9-pattern") }
    private val sound = Executors.newSingleThreadScheduledExecutor { Thread(it, "G9-tone") }
    @Volatile override var toneEnabled = true
    @Volatile override var report = TouchReport()
        private set
    @Volatile private var active: Run? = null

    private var pausedStats: ReceiverStats? = null
    val calibrationStats get() = active?.calibration?.receiver?.snapshot() ?: pausedStats

    override fun play(plan: VideoPlan, sink: MediaSink) {
        // After an asynchronous codec failure, do not retry the same Surface on every PLAY.
        val compatible = (standby || preferCompatibility()) && AvcPattern.supports(plan)
        startRun(plan, sink, if (compatible) null else 0)
    }

    private fun startRun(plan: VideoPlan, sink: MediaSink, firstCandidate: Int?) {
        pause()
        val run = Run(plan, sink, firstCandidate)
        active = run
        render.execute { run.start() }
    }

    override fun requestKeyframe() {
        val run = active ?: return
        render.execute { if (active === run && !run.grid.compatible) run.encoder.requestKeyframe() }
    }

    override fun touch(event: CarTouch) {
        if (standby) return
        val grid = active?.grid ?: return
        report = report.accept(event, grid)
    }

    override fun reset() { report = TouchReport() }

    override fun pause() {
        val run = active ?: return
        active = null
        sweep?.stop()
        report = report.copy(pressed = 0)
        pausedStats = run.calibration?.receiver?.snapshot()
        run.calibration?.close()
        render.execute { run.encoder.stop() }
    }

    override fun close() {
        pause()
        sound.shutdownNow()
        render.shutdown()
    }

    private inner class Run(private val plan: VideoPlan, private val sink: MediaSink, firstCandidate: Int?) {
        val grid = Grid(plan.streamWidth, plan.streamHeight, compatible = firstCandidate == null)
        private var prepared: AvcPattern? = null
        private var track: SpeakerSweep.Track? = null
        val calibration = if (calibrate) Calibration { toneEnabled } else null
        private val pattern = TestPattern(calibrate)
        @Volatile private var origin = 0L
        private var frames = 0L
        val encoder = SurfaceEncoder(
            plan.streamWidth, plan.streamHeight, plan.fps, plan.bitrate, plan.qpFloor,
            onConfig = { if (active === this) sink.configure(it) },
            onFrame = { _, _ -> },
            onTimedFrame = ::publish,
            constantBitrate = plan.constantBitrate, allowVbrFallback = plan.allowVbrFallback,
            startCandidateIndex = firstCandidate ?: 0,
            allowFormatCapabilityProbe = true, allowDirectFallback = true,
            alignedStreamLimit = plan.streamWidth to plan.streamHeight,
            onFailure = { fail("H.264 编码", it) }
        )

        private fun fail(stage: String, error: Throwable, video: Boolean = true) {
            main.post {
                if (active !== this) return@post
                // Some codecs accept configure/start but reject the first actual Surface buffer.
                val startup = video && !grid.compatible && !encoder.hasProducedOutput
                val next = encoder.selectedCandidateIndex + 1
                when {
                    startup && AvcPattern.supports(plan) -> startRun(plan, sink, null)
                    startup && next in 1 until encoder.candidateCount -> startRun(plan, sink, next)
                    else -> onFailure("$stage 失败 · ${error.javaClass.simpleName}")
                }
            }
        }

        fun start() {
            if (active !== this) return
            try {
                track = sweep?.Track(assets)
                if (grid.compatible) {
                    val avc = AvcPattern(assets, plan.streamHeight, standby)
                    if (active !== this) return
                    prepared = avc
                    sink.configure(avc.config)
                    if (!standby) main.post { if (active === this) onCompatibility() }
                } else {
                    encoder.start()
                    if (active !== this) return
                }
                draw()
            } catch (e: Exception) {
                fail("启动视频编码", e)
            }
        }

        // A cold Surface may take hundreds of milliseconds to deliver its first IDR.
        // The transport drops audio until then. Hold the pattern at t=0 and start both
        // clocks only once video is admitted. Each Run has just one video producer.
        private fun publish(data: ByteArray, key: Boolean, ptsUs: Long) {
            if (active !== this) return
            sink.frame(data, key, ptsUs)
            if (key && origin == 0L && active === this) {
                origin = System.nanoTime()
                calibration?.start(plan, sink, origin / 1000)
                audio(0)
            }
        }

        private fun elapsedMillis(): Long {
            val start = origin
            return if (start == 0L) 0 else (System.nanoTime() - start) / 1_000_000
        }

        // Schedule against the original clock. Skip missed slots instead of queuing bursts.
        private fun draw() {
            if (active !== this) return
            try {
                val avc = prepared
                if (avc != null) {
                    val ms = elapsedMillis()
                    val cue = if (sweep == null) pattern.cue(ms, toneEnabled) else TestCue.QUIET
                    val data = avc.frame(report, cue, pattern.progress(ms))
                    publish(data, true, System.nanoTime() / 1000)
                } else {
                    val surface = requireNotNull(encoder.surface)
                    val canvas = surface.lockHardwareCanvas()
                    try {
                        val ms = elapsedMillis()
                        if (standby) Standby.draw(canvas)
                        else if (sweep != null) sweep.draw(canvas, toneEnabled)
                        else pattern.draw(canvas, grid, report, ++frames, pattern.cue(ms, toneEnabled), pattern.progress(ms))
                    } finally {
                        surface.unlockCanvasAndPost(canvas)
                    }
                }
                // A still frame needs no 30 fps encoder. Keep both media clocks running for USB handoff.
                val period = 1_000_000_000L / (if (standby) minOf(10, plan.fps) else plan.fps)
                val start = origin
                val wait = if (start == 0L) period else period - (System.nanoTime() - start) % period
                if (active === this) render.schedule(::draw, wait, TimeUnit.NANOSECONDS)
            } catch (e: Exception) {
                fail("绘制投屏画面", e)
            }
        }

        private fun audio(block: Long) {
            val check = track
            val period = check?.period ?: (TestSignal.BLOCK_MS * 1_000_000L)
            val due = origin + block * period
            sound.schedule({
                if (active === this) {
                    try {
                        if (check != null) (sink as SpeakerTestSink).testFrame(check.frame(block, toneEnabled), due / 1000)
                        else if (calibration != null) calibration.play(block)
                        else sink.audio(TestSignal.block(block, !standby && toneEnabled), due / 1000)
                        // Retain up to 120 ms of sound after a scheduling hiccup. Skipping a
                        // 20 ms slot on every late wake-up audibly shortens the calibration.
                        val now = (System.nanoTime() - origin) / period
                        audio(if (now - block > 6) now else block + 1)
                    } catch (e: Exception) {
                        fail("生成测试音", e, video = false)
                    }
                }
            }, due - System.nanoTime(), TimeUnit.NANOSECONDS)
        }
    }
}
