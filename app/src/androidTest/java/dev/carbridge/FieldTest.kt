package dev.carbridge

import android.content.*
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Debug
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CompoundButton
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import app.ft.iccoa.openLoopback
import app.ft.iccoa.openTestVehicle
import dev.carbridge.core.AacFraming
import dev.carbridge.core.SpeakerTest
import dev.carbridge.core.SpeakerTrial
import com.shilapi.xcertplay.airplay.AirPlayHid
import com.shilapi.xcertplay.airplay.VideoCodec
import com.shilapi.xcertplay.iap2.message.Iap2Messages
import com.shilapi.xcertplay.network.CarPlayVpnService
import dev.carbridge.rx.CarPlaySource
import dev.carbridge.rx.BufferedMusicPeer
import dev.carbridge.rx.LocalHid
import dev.carbridge.rx.M2Recording
import dev.carbridge.rx.PhoneSession
import dev.carbridge.rx.ReceiverProbe
import dev.carbridge.rx.SimulatorPhone
import dev.carbridge.rx.openTestTunnel
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Actual dashboard, bound service, playback sources and sender; only the remote car is simulated. */
class FieldTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val context = test.targetContext
    private lateinit var ui: MainActivity
    private lateinit var bridge: BridgeService
    private val bound = CompletableFuture<BridgeService>()
    private var observing = false
    private val binding = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            bound.complete((binder as BridgeService.LocalBinder).service)
        }
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }

    private fun <T> main(block: () -> T): T {
        val task = FutureTask(block)
        test.runOnMainSync(task)
        return task.get()
    }

    private fun click(id: Int) = main {
        val button = ui.findViewById<View>(id)
        check(button.isEnabled && button.isShown) { "Button unavailable: $id" }
        // A Switch with only an OnCheckedChangeListener toggles even if performClick returns false.
        val previous = (button as? android.widget.Switch)?.isChecked
        val handled = button.performClick()
        if (previous != null) assertNotEquals(previous, (button as CompoundButton).isChecked)
        else assertTrue(handled)
    }

    private fun homeClick(id: Int) {
        click(R.id.back)
        click(id)
        click(R.id.debug)
    }

    private fun checked(id: Int) = main { ui.findViewById<CompoundButton>(id).isChecked }

    private fun dialog(id: Int, vararg choices: String) {
        // Begin observing before opening the first window, including on a cold test run.
        val automation = test.uiAutomation
        click(id)
        for (text in choices) {
            val deadline = SystemClock.elapsedRealtime() + 3000
            while (true) {
                val item = automation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)
                    ?.firstOrNull { it.packageName == context.packageName && it.text?.toString() == text && it.isEnabled }
                if (item?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) break
                if (SystemClock.elapsedRealtime() >= deadline) fail("Dialog item unavailable: $text")
                SystemClock.sleep(50)
            }
            test.waitForIdleSync()
        }
    }

    private fun await(timeoutMs: Long = 3000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!main(condition)) {
            if (SystemClock.elapsedRealtime() > deadline) fail(main { bridge.report() })
            SystemClock.sleep(20)
        }
    }

    private val opens = mutableListOf<Boolean>()

    private val vehicle = InstrumentationRegistry.getArguments().getString("vehicleIp")

    @Before fun start() {
        ui = test.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        check(context.bindService(Intent(context, BridgeService::class.java), binding, Context.BIND_AUTO_CREATE))
        observing = true
        bridge = bound.get(5, TimeUnit.SECONDS)
        await { ui.findViewById<View>(R.id.action).isEnabled }
        assertTrue(main { ui.findViewById<View>(R.id.homePanel).isShown })
        assertNull(main { ui.findViewById<View>(R.id.debugPanel) })
        if (!checked(R.id.tone)) click(R.id.tone)
        val network = if (vehicle == null)
            requireNotNull(context.getSystemService(ConnectivityManager::class.java).activeNetwork)
        else emulatorWifi(context, vehicle)
        if (!checked(R.id.autoConnect)) click(R.id.autoConnect)
        click(R.id.debug)
        click(R.id.replayMode)
        // Begin at the post-pairing media listener, on the same path used for a known car.
        main {
            bridge.prepareSender(quick = true) { connection, quick ->
                opens += quick
                if (vehicle == null) connection.openLoopback(network)
                else connection.openTestVehicle(network, vehicle)
            }
        }
    }

    @After fun stop() {
        if (::bridge.isInitialized) {
            main { if (bridge.active) bridge.disconnect() }
        }
        if (observing) context.unbindService(binding)
        if (::ui.isInitialized && !ui.isDestroyed) main { ui.finish() }
    }

    private fun withDisplay(name: String, display: String, stop: Boolean = true,
                            capture: Boolean = true, smallWindow: Boolean = false, audioModes: String? = null,
                            scenario: Car.() -> Unit) {
        val host = InetAddress.getByName("127.0.0.1")
        val recording = File(context.cacheDir, "$name.ts")
        val output = if (capture) recording.outputStream().buffered() else null
        output.use { file ->
            withVehicle(host, display, file, smallWindow, audioModes = audioModes) {
                scenario()
                if (stop) {
                    assertTrue(main { bridge.active })
                    homeClick(R.id.action)
                    assertFalse(main { bridge.active })
                }
                File(context.cacheDir, "$name.txt").writeText(main { bridge.report() })
            }
        }
    }

    private fun dashboardCapture(name: String) {
        if (Build.HARDWARE != "ranchu") return
        test.waitForIdleSync()
        val screenshot = checkNotNull(test.uiAutomation.takeScreenshot())
        File(context.cacheDir, "$name.png").outputStream().use {
            check(screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
        screenshot.recycle()
    }

    @Test fun dailyStandby1080() = standby("2764:1426", "1080")
    @Test fun dailyStandby720() = standby("1280:720", "720")

    private fun standby(display: String, size: String) {
        click(R.id.standby)
        click(R.id.back)
        withDisplay("standby-$size", display, stop = false, audioModes = "AAC 00000001 00") {
            receive(27)
            tap(8)
            receive(31)
            assertTrue(main { bridge.mode == SourceMode.STANDBY && bridge.toneEnabled && bridge.touch.events == 0 })
            assertTrue(main { bridge.stats.audio > 90 && bridge.stats.keyframes > 20 })
            assertTrue(main { ui.findViewById<View>(R.id.usbCarplay).isEnabled })
            assertFalse(main { ui.findViewById<View>(R.id.activeDebug).isShown })
            dashboardCapture("connected")
            click(R.id.debug)
            assertFalse(main { ui.findViewById<View>(R.id.touchPanel).isShown })
            assertTrue(main { ui.findViewById<View>(R.id.audioDetails).isShown })
            click(R.id.back)
            assertTrue(main { bridge.mode == SourceMode.STANDBY && bridge.streaming })
            click(R.id.action)
        }
    }

    @Test fun dashboardPreservesLivePhoneAndRestoresSilentStandby() {
        dialog(R.id.forgetPhone, context.getString(R.string.cancel))
        click(R.id.standby)
        click(R.id.back)
        withDisplay("daily-handoff", "2764:1426", stop = false) {
            receive(8)
            val session = beginFixture()
            session.events.ready()
            await { bridge.projecting && session.source.hasVideoOutput(110) }
            startPlayback(session, 26)
            await { bridge.phoneDisplaying && bridge.live!!.blocks > 0 &&
                ui.findViewById<TextView>(R.id.usbDescription).text.contains("双声道") }
            dashboardCapture("projecting")
            click(R.id.debug)
            assertTrue(main { !session.closed && bridge.phoneDisplaying })
            assertFalse(main { ui.findViewById<View>(R.id.forgetPhone).isEnabled })
            assertFalse(main { ui.findViewById<View>(R.id.touchPanel).isShown })
            dialog(R.id.gridMode, context.getString(R.string.cancel))
            assertFalse(checked(R.id.gridMode))
            assertTrue(main { !session.closed && bridge.projecting && bridge.streaming })
            click(R.id.back)
            tap(2)
            await { bridge.live!!.touches == 2 }
            click(R.id.tone)
            await { ui.findViewById<TextView>(R.id.usbDescription).text.contains("静音") }
            click(R.id.tone)
            click(R.id.usbCarplay)
            await { session.closed && !bridge.usbOpen && bridge.streaming }
            receive(main { bridge.stats.video.toInt() } + 8)
            assertTrue(main { bridge.mode == SourceMode.STANDBY && bridge.touch.events == 0 })
            click(R.id.action)
        }
    }

    @Test fun reportsOnlyDeclaredAudioAndKeepsNormalProjection() {
        withDisplay("g9-stereo", "2764:1426", audioModes = "AAC 00000001 00, LPCM 00000002 00") {
            receive(32)
            await { bridge.stats.audioBytes > 0 }
            assertFalse(main { bridge.prepareSweep(SpeakerTrial(SpeakerTest.AAC_51)) })
            assertEquals(listOf(SpeakerTest.AAC_20), main { bridge.stats.audioPath?.availableTests })
            await { ui.findViewById<View>(R.id.chooseSweep).isShown }
            assertFalse(main { ui.findViewById<View>(R.id.trialControl).isShown })
            main { bridge.toggleTrialPlayer() }
            assertFalse(main { bridge.trialPlayerPaused })
            assertTrue(main { bridge.stats.audio > 0 && bridge.stats.audioBytes > 0 })
            assertTrue(main { bridge.report().contains("M4 选择 AAC 00000001 00 · RTSP 200") })
            assertTrue(main { bridge.report().contains("M4 应答 wfd_audio_codecs = 未返回该字段") })
        }
        assertTrue(main { bridge.report().contains("AAC 00000001 00, LPCM 00000002 00") })
    }

    @Test fun speakerAac20() = checkSpeakers(SpeakerTest.AAC_20)
    @Test fun speakerAac20WithoutMethod8() = checkSpeakers(SpeakerTest.AAC_20, wfdOnly = true)
    @Test fun speakerAac51WithoutMethod8() = checkSpeakers(SpeakerTest.AAC_51, wfdOnly = true)
    @Test fun speakerAac20PlaybackStatus() = checkSpeakers(SpeakerTest.AAC_20, wfdOnly = true, query = true)
    @Test fun speakerAac51PlaybackStatus() = checkSpeakers(SpeakerTest.AAC_51, wfdOnly = true, query = true)
    @Test fun speakerAac51() = checkSpeakers(SpeakerTest.AAC_51)
    @Test fun speakerAac51Padded() = checkSpeakers(SpeakerTest.AAC_51, AacFraming.PADDED)
    @Test fun speakerAac51Id() = checkSpeakers(SpeakerTest.AAC_51, AacFraming.MPEG2_ID)
    @Test fun speakerAac51Both() = checkSpeakers(SpeakerTest.AAC_51, AacFraming.BOTH)
    @Test fun speakerAac71() = checkSpeakers(SpeakerTest.AAC_71)
    @Test fun speakerAac40() = checkSpeakers(SpeakerTest.AAC_40)
    @Test fun speakerAc351() = checkSpeakers(SpeakerTest.AC3_51)
    @Test fun speakerAc340() = checkSpeakers(SpeakerTest.AC3_40)

    @Test fun pausedOrCancelledTestCannotRestartOrChangeOrdinaryProjection() {
        val modes = "AAC 00000005 00"
        val network = requireNotNull(context.getSystemService(ConnectivityManager::class.java).activeNetwork)
        fun connect() = main { bridge.prepareSender { sender, _ -> sender.openLoopback(network) } }
        withDisplay("g9-prepare", "2764:1426", stop = false, capture = false, audioModes = modes) {
            receive(24)
            dialog(R.id.audioDetails, "知道了")
            dialog(R.id.chooseSweep, "AAC-LC 5.1  ·  6 声道", AacFraming.ORIGINAL.label, "断开并准备")
            await { !bridge.active && bridge.sweep?.test == SpeakerTest.AAC_51 }
            click(R.id.endSweep)
            assertNull(main { bridge.sweep })
            assertTrue(main { bridge.prepareSweep(SpeakerTrial(SpeakerTest.AAC_51)) })
        }
        connect()
        withDisplay("g9-pause", "2764:1426", stop = false, capture = false, audioModes = modes) {
            receive(30)
            await { ui.findViewById<View>(R.id.trialControl).isShown }
            val before = main { bridge.stats.audio }
            click(R.id.trialControl)
            await { bridge.trialPlayerPaused && !ui.findViewById<View>(R.id.playSweep).isEnabled }
            main { bridge.playSweep() }
            receive(pictures + 8)
            assertTrue(main { bridge.stats.audio > before && !bridge.sweep!!.running })
            click(R.id.trialControl)
            await { !bridge.trialPlayerPaused && ui.findViewById<View>(R.id.playSweep).isEnabled }
            assertTrue(main { bridge.report().contains("试听播放控制 · 请求恢复") })
            homeClick(R.id.tone)
            await { !ui.findViewById<View>(R.id.playSweep).isEnabled }
            main { bridge.playSweep(); bridge.toggleTrialPlayer() }
            homeClick(R.id.tone)
            receive(pictures + 18)
            assertFalse(main { bridge.sweep!!.running })
            click(R.id.playSweep)
            receive(pictures + 15)
            assertTrue(main { bridge.sweep!!.running })
            main { bridge.toggleTrialPlayer() }
            assertFalse(main { bridge.trialPlayerPaused })
            command("PAUSE")
            await { !bridge.sweepReady() && !ui.findViewById<View>(R.id.playSweep).isShown }
            main { bridge.playSweep(); bridge.toggleTrialPlayer() }
            command("PLAY")
            receive(pictures + 24)
            assertTrue(main { bridge.sweepReady() && !bridge.sweep!!.running })
            assertTrue(main { bridge.report().contains("RTSP PLAY → RTSP PAUSE → RTSP PLAY") })
            click(R.id.endSweep)
            assertFalse(main { bridge.active })
            assertTrue(main { bridge.report().contains("完成 0 轮") })
        }
        connect()
        withDisplay("g9-back-to-auto", "2764:1426", audioModes = modes) {
            receive(38)
            assertTrue(main { bridge.usbAvailable && bridge.stats.audio > 0 })
            assertNull(main { bridge.stats.audioPath?.test })
            assertEquals(MusicMode.AUTO, main { bridge.musicMode })
            assertTrue(main { bridge.report().contains("M4 选择 AAC 00000004 00 · RTSP 200") })
            assertTrue(checked(R.id.replayMode))
        }
    }

    @Test fun comparisonHistoryAndDownmixSurviveSeparateConnections() {
        val modes = "AAC 0000000F 00"
        val network = requireNotNull(context.getSystemService(ConnectivityManager::class.java).activeNetwork)
        fun connect() = main { bridge.prepareSender { sender, _ -> sender.openLoopback(network) } }
        withDisplay("g9-matrix", "1280:720", capture = false, audioModes = modes) { receive(24) }
        main { bridge.chooseMusicMode(MusicMode.INPUT) }
        try {
            val baseline = SpeakerTrial(SpeakerTest.AAC_20)
            for (trial in listOf(baseline, baseline.copy(wfdOnly = true), baseline.copy(framing = AacFraming.BOTH))) {
                assertTrue(main { bridge.prepareSweep(trial) })
                connect()
                withDisplay("g9-matrix-${if (trial.wfdOnly) "WFD" else trial.framing.code}", "1280:720",
                    capture = false, audioModes = modes) {
                    receive(24)
                    await { bridge.sweepReady() && ui.findViewById<View>(R.id.playSweep).isShown }
                    if (trial.wfdOnly) {
                        homeClick(R.id.tone)
                        await { !ui.findViewById<View>(R.id.playSweep).isEnabled }
                        homeClick(R.id.tone)
                        command("PAUSE")
                        await { !bridge.sweepReady() }
                        command("PLAY")
                        receive(pictures + 24)
                        await { bridge.sweepReady() && ui.findViewById<View>(R.id.playSweep).isEnabled }
                        assertTrue(main { bridge.report().contains("RTSP PLAY → RTSP PAUSE → RTSP PLAY") })
                        checkNoMethod8()
                    } else assertTrue(main { bridge.stats.playerPending })
                    click(R.id.playSweep)
                    receiveAudioFor(5800)
                    await { bridge.sweep?.canRate == true }
                    main { bridge.recordListening(ListeningResult.UNSURE) }
                    assertTrue(main { bridge.report().contains("双声道基准") })
                }
            }
            assertEquals(MusicMode.INPUT, main { bridge.musicMode })
            connect()
            withDisplay("g9-matrix-back", "1280:720", audioModes = modes) {
                receive(39)
                assertNull(main { bridge.stats.audioPath?.trial })
                assertEquals(2, main { bridge.stats.audioPath?.outputChannels })
                assertTrue(main { bridge.stats.playerPending })
                val report = main { bridge.report() }
                assertTrue(report.contains("有线音乐模式 · 5.1 转双声道"))
                assertTrue(report.contains("AAC-LC 2.0 · A · 原封装"))
                assertTrue(report.contains("AAC-LC 2.0 · A · 不发方法 8"))
                assertTrue(report.contains("AAC-LC 2.0 · D · 两项同时改"))
                assertFalse(report.contains("试听封装"))
            }
        } finally {
            main { if (bridge.active) bridge.disconnect(); bridge.cancelSweep(); bridge.chooseMusicMode(MusicMode.AUTO) }
        }
    }

    private fun checkNoMethod8() {
        val stats = main { bridge.stats }
        assertFalse(stats.playerPending)
        assertEquals(0, stats.playerQueued)
        assertNull(stats.playerWrite)
        assertFalse(main { ui.findViewById<View>(R.id.trialControl).isShown || ui.findViewById<View>(R.id.controlTip).isShown })
        assertTrue(main { bridge.report().contains("对照不发 · 写出 0 次 · 无待发") })
    }

    @Test fun optionalQueryTimeoutAndPauseKeepOrdinaryStreamAlive() =
        withDisplay("g9-playback-retry", "1280:720", audioModes = "AAC 00000001 00") {
            receive(30)
            await { ui.findViewById<View>(R.id.queryPlayback).isShown }
            assertNull(main { bridge.stats.playbackReport })
            dialog(R.id.queryPlayback, "取消")
            assertNull(main { bridge.stats.playbackReport })
            val before = main { bridge.stats.audio }
            var requests = 0
            onPacket = { if (answerPlayback(null)) requests++ }
            dialog(R.id.queryPlayback, "仅查询当前状态")
            receiveAudioFor(2600)
            await { bridge.stats.playbackReport?.busy == false && ui.findViewById<View>(R.id.queryPlayback).isEnabled }
            assertEquals(1, requests)
            assertTrue(main { bridge.report().contains("未收到回复") })
            assertTrue(main { bridge.stats.audio > before && bridge.streaming && bridge.sweep == null })
            onPacket = { if (answerPlayback("0030 0000000000")) requests++ }
            dialog(R.id.queryPlayback, "仅查询当前状态")
            receiveAudioFor(630)
            await { bridge.stats.playbackReport?.samples?.size == 1 }
            command("PAUSE")
            await { bridge.stats.playbackReport?.interrupted == true }
            command("PLAY")
            receive(pictures + 30)
            receiveAudioFor(2000)
            assertEquals(2, requests)
            await { ui.findViewById<View>(R.id.queryPlayback).let { it.isShown && it.isEnabled } }
            onPacket = { if (answerPlayback("none none")) requests++ }
            dialog(R.id.queryPlayback, "仅查询当前状态")
            receiveAudioFor(1100)
            await { bridge.stats.playbackReport?.busy == false }
            assertEquals(3, requests)
            assertTrue(main { bridge.report().contains("RTSP 200 · 未提供数值") })
            assertTrue(main { bridge.streaming && bridge.sweep == null })
        }

    private fun checkSpeakers(format: SpeakerTest, framing: AacFraming = AacFraming.ORIGINAL,
                              wfdOnly: Boolean = false, query: Boolean = false) {
        val trial = SpeakerTrial(format, framing, wfdOnly)
        val name = when {
            query -> "${format.name}_QUERY"
            wfdOnly -> "${format.name}_WFD"
            framing == AacFraming.ORIGINAL -> format.name
            else -> "${format.name}_${framing.code}"
        }
        val modes = "AAC 0000000f 00, AC3 00000007 00, LPCM 00000002 00"
        withDisplay("g9-offer", "2764:1426", stop = false, audioModes = modes) {
            receive(26)
            // The AAC encoder can start later than the first decoded video pictures.
            await { bridge.stats.audio > 0 && ui.findViewById<View>(R.id.chooseSweep).isShown }
            assertNull(main { bridge.stats.audioPath?.test })
            if (wfdOnly || format == SpeakerTest.AAC_20 || framing != AacFraming.ORIGINAL) {
                val label = if (format == SpeakerTest.AAC_20) "双声道基准" else "${format.channels} 声道"
                dialog(R.id.chooseSweep, "${format.label}  ·  $label", trial.optionLabel, "断开并准备")
                await { bridge.sweep?.trial == trial }
            } else assertTrue(main { bridge.prepareSweep(trial) })
            assertFalse(main { bridge.active })
        }
        val network = requireNotNull(context.getSystemService(ConnectivityManager::class.java).activeNetwork)
        main { bridge.prepareSender { sender, _ -> sender.openLoopback(network) } }
        withDisplay(name, "2764:1426", audioModes = modes) {
            receive(30)
            await { bridge.sweepReady() && ui.findViewById<View>(R.id.playSweep).isShown }
            assertEquals(trial, main { bridge.stats.audioPath?.trial })
            // Loopback supplies RTSP/TS but no player socket. Ordinary requests stay pending.
            if (wfdOnly) {
                main { bridge.toggleTrialPlayer() }
                checkNoMethod8()
                assertFalse(main { bridge.trialPlayerPaused })
                val expected = if (format == SpeakerTest.AAC_20) "00000001" else "00000004"
                assertTrue(main { bridge.report().contains("M4 选择 AAC $expected 00 · RTSP 200 · PLAY 已收到") })
                assertTrue(main { ui.findViewById<TextView>(R.id.playbackStatus).text.contains("对照不发方法 8") })
                val stats = main { bridge.stats }
                // Incoming commands are not phone writes. A leaked send must invalidate the comparison.
                assertTrue(stats.copy(incomingPlayerMessages = 1).playbackStatus().contains("收到方法 8 消息 1 次"))
                val sent = app.ft.iccoa.PlayerWrite(1, 0, format.channels, "audio/mp4a-latm")
                for (invalid in listOf(stats.copy(playerPending = true), stats.copy(playerQueued = 1), stats.copy(playerWrite = sent))) {
                    assertTrue(invalid.playerSummary().contains("对照无效"))
                    assertTrue(invalid.playbackStatus().contains("对照无效"))
                }
            } else assertTrue(main { bridge.stats.playerPending && bridge.stats.playerWrite == null })
            if (!format.isAc3) assertTrue(main { bridge.report().contains(framing.headers) })
            if (wfdOnly) dashboardCapture("speaker-$name")
            else if (format == SpeakerTest.AAC_20) dashboardCapture("speaker-baseline")
            assertFalse(main { bridge.usbAvailable || ui.findViewById<View>(R.id.usbCarplay).isShown })
            assertEquals(0, main { bridge.sweep?.rounds })
            assertFalse(main { bridge.sweep?.running == true })
            var requests = 0
            assertNull(main { bridge.stats.playbackReport })
            if (query) {
                dialog(R.id.queryPlayback, "取消")
                assertFalse(main { bridge.sweep!!.running })
                assertNull(main { bridge.stats.playbackReport })
                onPacket = {
                    val sample = if (requests == 0) "0090 0000000000" else
                        if (format == SpeakerTest.AAC_20) "0040 0001680000" else "0120 0000000000"
                    if (answerPlayback(sample)) requests++
                }
                dialog(R.id.queryPlayback, "播放一轮并查询")
                assertFalse(main { bridge.queryPlayback(true) })
                await { !ui.findViewById<View>(R.id.queryPlayback).isEnabled }
            } else click(R.id.playSweep)
            receive(pictures + 12)
            assertTrue(main { bridge.sweep?.running == true })
            // Audio buffered while opening the dialogs predates the start of this round.
            // Keep draining both lanes until the source actually finishes the cue sequence.
            val deadline = SystemClock.elapsedRealtime() + 6_000 + format.channels * 2048
            while (main { bridge.sweep?.canRate == false }) {
                check(SystemClock.elapsedRealtime() < deadline) { "Speaker round did not finish" }
                receive(pictures + 3)
            }
            assertEquals(1, main { bridge.sweep?.rounds })
            // Also retain the silent tail so byte-for-byte and decoder checks see the entire round.
            receiveAudioFor(1100)
            assertTrue(main { bridge.report().contains("音频 PTS 早于最近 PCR") })
            assertTrue(main { ui.findViewById<View>(R.id.rateSweep).isShown })
            if (query) dashboardCapture("result-$name")
            dialog(R.id.rateSweep, ListeningResult.UNSURE.label)
            await { bridge.listening == ListeningResult.UNSURE }
            assertTrue(main { bridge.report().contains("个人听感 听不清方向") })
            if (wfdOnly) checkNoMethod8()
            if (query) {
                assertEquals(2, requests)
                val expected = if (format == SpeakerTest.AAC_20) "PTS 前进 2048 ms" else "两次 PTS 相同"
                await { ui.findViewById<TextView>(R.id.queryStatus).text.contains(expected) }
                assertTrue(main { bridge.report().contains("读数 2 · 查询后") })
                assertTrue(main { bridge.report().contains(expected) })
                assertTrue(main { bridge.report().contains("第 1 轮查询  ·  车机 SDK  查询未入队") })
            } else assertNull(main { bridge.stats.playbackReport })
            assertEquals(0L, main { bridge.stats.audioEvictions })
            assertEquals(0L, main { bridge.stats.aacDelayUs })
        }
        if (!format.isAc3) verifyAndroidSweep(File(context.cacheDir, "$name.ts"), format)
        assertNull(main { bridge.sweep })
        assertEquals(SourceMode.REPLAY, main { bridge.mode })
        assertTrue(main { bridge.report().contains("完成 1 轮") })
        if (query) assertTrue(main { bridge.report().contains("读数 2 · 查询后") })
    }

    @Test fun replayTwiceMuteSwitchBothWaysAndPause() = withDisplay("g9-m4", "2764:1426") {
        receive(18)
        assertTrue(checked(R.id.replayMode))
        assertFalse(main { ui.findViewById<View>(R.id.receiver).isEnabled })
        assertEquals(0, main { bridge.touch.events })
        for (cell in 9 downTo 1) {
            tap(cell)
            receive(pictures + 3)
        }
        await { bridge.touch.sequence == "987654321" && bridge.replay?.media?.touches == 18 }
        assertEquals(9, main { bridge.touch.completed })
        assertEquals(0, main { bridge.replay!!.media.touchFailures })
        assertEquals("00 00 3F 01 31 01 01 00 00 00 00 00", main { bridge.replay!!.lastHid })
        await { ui.findViewById<TextView>(R.id.score).text.toString() == "9 / 9" }
        // The recording is already quiet near the end. The entire second lap must stay quiet.
        receive(202)
        homeClick(R.id.tone)
        assertFalse(main { bridge.toneEnabled })
        receive(430)
        assertEquals(2, main { bridge.replay!!.lap })
        assertEquals(0L, main { bridge.replay!!.media.videoDrops })
        assertEquals(0L, main { bridge.replay!!.media.audioDrops })
        receive(438)
        click(R.id.gridMode)
        assertEquals(SourceMode.GRID, main { bridge.mode })
        assertEquals(0, main { bridge.touch.completed })
        homeClick(R.id.tone)
        receive(pictures + 15)
        for (cell in 1..9) {
            tap(cell)
            receive(pictures + 3)
        }
        await { bridge.touch.sequence == "123456789" }
        receive(pictures + 36)
        click(R.id.reset)
        assertEquals(0, main { bridge.touch.events })
        input(5, 0)
        await { bridge.touch.pressed == 5 }
        click(R.id.replayMode)
        // A finger released after switching cannot score in either source.
        receive(pictures + 12)
        input(5, 1)
        receive(pictures + 6)
        assertEquals(0, main { bridge.touch.completed })
        tap(5)
        await { bridge.touch.sequence == "5" }
        receive(pictures + 15)
        command("PAUSE")
        await { bridge.status.contains("车机已暂停，等待恢复 · RTSP PAUSE") }
        SystemClock.sleep(200)
        val paused = main { bridge.stats }
        click(R.id.gridMode)
        SystemClock.sleep(350)
        assertEquals(paused, main { bridge.stats })
        command("PLAY")
        receive(pictures + 18)
        tap(7)
        await { bridge.touch.sequence == "7" }
        // Retain the resulting picture for independent decoder verification before switching.
        receive(pictures + 10)
        assertTrue(main { bridge.stats.keyframes > paused.keyframes && bridge.stats.audio > paused.audio })
        click(R.id.replayMode)
        receive(pictures + 30)
        assertTrue(main { bridge.replay!!.media.keys > 0 && bridge.replay!!.media.pcmBytes > 0 })
        assertEquals(0, main { bridge.touch.events })
        assertTrue(main { bridge.report().contains("987654321") && bridge.report().contains("123456789") })
    }

    @Test fun incompatibleDisplayKeepsWorkingGrid() = withDisplay("g9-720", "1280:720") {
        receive(18)
        await { bridge.mode == SourceMode.GRID && bridge.notice.contains("1280×720") }
        assertTrue(checked(R.id.gridMode))
        tap(2)
        await { bridge.touch.sequence == "2" }
        click(R.id.replayMode)
        assertTrue(checked(R.id.gridMode))
        receive(pictures + 14)
        tap(4)
        await { bridge.touch.sequence == "24" }
        receive(pictures + 10)
        assertTrue(main { bridge.replay == null && bridge.stats.audio > 0 })
    }

    @Test fun rapidChangesKeepTheLatestSourceAndItsTouchState() = withDisplay("g9-switch", "1920:1080") {
        receive(16)
        tap(3)
        await { bridge.touch.sequence == "3" }
        val first = main { bridge.stats }
        // Switch while a new Surface encoder or extractor might still be starting.
        repeat(5) {
            click(R.id.gridMode)
            click(R.id.replayMode)
        }
        receive(pictures + 30)
        assertTrue(checked(R.id.replayMode))
        assertTrue(main { bridge.stats.keyframes > first.keyframes && bridge.stats.audio > first.audio })
        assertEquals(0, main { bridge.touch.events })
        tap(6)
        await { bridge.touch.sequence == "6" && bridge.replay?.media?.touches == 2 }
        click(R.id.gridMode)
        receive(pictures + 15)
        tap(8)
        await { bridge.touch.sequence == "8" && bridge.replay == null }
        receive(pictures + 12)
    }

    @Test fun stereoPromptFlashAndMute() {
        click(R.id.calibrationMode)
        withDisplay("g9-m5", "2764:1426") {
            receive(12)
            assertTrue(checked(R.id.calibrationMode))
            tap(5)
            await { bridge.touch.sequence == "5" }
            receiveUntil(3900)
            assertTrue(main { bridge.calibration!!.ducking })
            receiveUntil(5500)
            assertFalse(main { bridge.calibration!!.ducking })
            // The last beep ends at 7.16 s. Allow time for video delivery and the UI
            // click before the next lap's first audible sample at 8.10 s.
            receiveUntil(7380)
            homeClick(R.id.tone)
            receiveUntil(15380)
            homeClick(R.id.tone)
            receiveUntil(23800)
            val mix = main { bridge.calibration!! }
            assertEquals(44_100, mix.pcmRate)
            assertTrue(mix.prompt.contains("24000 Hz"))
            assertTrue(mix.blocks > 1100 && mix.promptBlocks > 1100)
            assertEquals(3, mix.duckCount)
            assertEquals(0L, mix.clipped)
            assertEquals(0L, mix.audioDrops)
            assertEquals(0L, main { bridge.stats.droppedPcmFrames })
            assertTrue(main { bridge.report().contains("音画校准") })
        }
    }

    /** An offline media fixture, never a USB credential or an emulated authentication response. */
    private inner class Fixture(val events: PhoneSession.Listener) : PhoneSession {
        val hid = LocalHid(1920, 1080)
        val mediaReports = CopyOnWriteArrayList<Int>()
        override val source = CarPlaySource({}, hid::encode) { index ->
            AirPlayHid.mediaClick(index) { uid, bytes ->
                check(uid == 0x2a2a2a2c)
                mediaReports.add(bytes.single().toInt())
            }
        }
        var closed = false
        val playback = Thread({
            try { M2Recording(context.assets, source).playOnce() } catch (_: InterruptedException) { }
        }, "M5-phone-fixture")
        override fun start() { events.progress("test: waiting") }
        override fun close() {
            closed = true
            playback.interrupt()
            source.close()
        }
    }

    private fun beginFixture(): Fixture = main {
        lateinit var session: Fixture
        bridge.startPhone { plan, events ->
            check(plan.streamWidth == 1920 && plan.streamHeight == 1080)
            Fixture(events).also { session = it }
        }
        session
    }

    private fun Car.startPlayback(session: Fixture, frames: Int) {
        // The receive socket may still contain test-pattern packets after the switch.
        // Count from the writer at the start of the phone fixture, allowing one write in flight.
        val previous = main { bridge.stats.video.toInt() }
        session.playback.start()
        receive(previous + frames + 1)
        assertTrue(main { bridge.live!!.frames >= frames })
    }

    // Inject only the enumeration event. The real USB and authorization gate remains closed on
    // the emulator, so these tests can count starts without a phone, pairing record or credential.
    private fun phoneEvent(node: String?) = main {
        check(Build.HARDWARE == "ranchu")
        bridge.attachedPhone = { node }
        bridge.refreshUsb()
    }

    private fun awaitUsbGate() {
        val reason = requireNotNull(ReceiverProbe.usbCheck(context))
        await { !bridge.usbOpen && bridge.notice == reason }
    }

    private fun assertAutoStarts(count: Int) {
        val report = main { bridge.report() }
        assertTrue(report, report.contains("iPhone 自动接入 开启 · 发起 $count 次"))
        assertFalse(report.contains("fake-usb-node"))
    }

    @Test fun attachedPhoneWaitsForCarAndRejectedStartDoesNotLoop() {
        click(R.id.standby)
        phoneEvent("fake-usb-node-A")
        assertAutoStarts(0)
        withDisplay("usb-first", "2764:1426", capture = false) {
            receive(12)
            awaitUsbGate()
            assertAutoStarts(1)
            assertFalse(main { bridge.usbOpen })
            assertTrue(main { bridge.usbHandled })
            repeat(4) { phoneEvent("fake-usb-node-A") }
            command("PAUSE")
            await { !bridge.streaming }
            command("PLAY")
            await { bridge.streaming }
            SystemClock.sleep(600)
            assertAutoStarts(1)
            phoneEvent(null)
            phoneEvent("fake-usb-node-A")
            await { bridge.report().contains("iPhone 自动接入 开启 · 发起 2 次") }
            assertAutoStarts(2)
            assertTrue(main { bridge.streaming && !bridge.usbOpen && bridge.mode == SourceMode.STANDBY })
        }
    }

    @Test fun unplugOrStopBeforeQueuedStartLeavesNoLateRequest() {
        click(R.id.standby)
        withDisplay("usb-cancelled", "2764:1426", stop = false, capture = false) {
            receive(9)
            phoneEvent("fake-usb-node-A")
            phoneEvent(null)
            SystemClock.sleep(550)
            assertAutoStarts(0)
            phoneEvent("fake-usb-node-B")
            homeClick(R.id.action)
            SystemClock.sleep(550)
            assertAutoStarts(0)
            assertTrue(main { !bridge.active && !bridge.usbOpen })
        }
    }

    @Test fun plugRespectsTestsPauseOptOutAndExplicitReenable() {
        withDisplay("car-first", "2764:1426", capture = false) {
            receive(20)
            phoneEvent("fake-usb-node-A")
            SystemClock.sleep(600)
            assertAutoStarts(0)
            command("PAUSE")
            await { !bridge.streaming }
            click(R.id.standby)
            phoneEvent("fake-usb-node-B")
            SystemClock.sleep(600)
            assertAutoStarts(0)
            try {
                homeClick(R.id.autoUsb)
                assertFalse(main { UsbAttachActivity.enabled(context) })
                assertTrue(main { bridge.automatic })
                command("PLAY")
                await { bridge.streaming }
                SystemClock.sleep(600)
                assertTrue(main { bridge.report().contains("iPhone 自动接入 关闭 · 发起 0 次") })
            } finally {
                if (!main { bridge.automaticUsb }) homeClick(R.id.autoUsb)
            }
            awaitUsbGate()
            assertAutoStarts(1)
            assertTrue(main { UsbAttachActivity.enabled(context) })
        }
    }

    @Test fun manualPhoneSessionConsumesReenumerationAndStopUntilReplug() {
        click(R.id.standby)
        withDisplay("usb-reenumeration", "2764:1426", capture = false) {
            receive(6)
            val session = beginFixture()
            phoneEvent("fake-usb-node-A")
            phoneEvent(null)
            phoneEvent("fake-usb-node-B")
            session.events.ready()
            await { bridge.projecting }
            startPlayback(session, 14)
            homeClick(R.id.usbCarplay)
            await { session.closed && !bridge.usbOpen }
            phoneEvent("fake-usb-node-B")
            SystemClock.sleep(650)
            assertAutoStarts(0)
            phoneEvent(null)
            phoneEvent("fake-usb-node-C")
            awaitUsbGate()
            assertAutoStarts(1)
        }
    }

    @Test fun autoPlugWithScreenOffAndNoDashboard() {
        assumeTrue(Build.HARDWARE == "ranchu")
        click(R.id.standby)
        try {
            withDisplay("usb-no-ui", "2764:1426", stop = false, capture = false) {
                receive(9)
                leaveDashboard(screenOff = true)
                assertNull(main { bridge.usbPrompts })
                phoneEvent("fake-usb-node-B")
                awaitUsbGate()
                assertAutoStarts(1)
                assertFalse(context.getSystemService(PowerManager::class.java).isInteractive)
                assertTrue(main { bridge.streaming && !bridge.usbOpen })
                command("TEARDOWN")
                await { !bridge.active }
            }
        } finally {
            emulatorKey("KEYCODE_WAKEUP")
        }
    }

    @Test fun mutedStandbyThenPhoneUnmuteRetainsTheSameSixChannelSession() {
        click(R.id.standby)
        homeClick(R.id.tone)
        assertFalse(main { bridge.toneEnabled })
        withDisplay("g9-live-unmute", "2764:1426", audioModes = "AAC 0000000F 00", capture = false) {
            receive(12)
            assertFalse(main { bridge.stats.playerPending })
            val phone = beginFixture()
            phone.events.ready()
            await { bridge.projecting && phone.source.hasVideoOutput(110) }
            startPlayback(phone, 45)
            await { (bridge.live?.decodedLevel?.nonzeroBlocks ?: 0L) > 0 }
            val before = main { bridge.stats }
            assertEquals(0L, requireNotNull(before.encoderLevel).nonzeroBlocks)
            assertEquals(6, before.audioPath?.outputChannels)
            homeClick(R.id.tone)
            receive(pictures + 65)
            await { (bridge.stats.encoderLevel?.nonzeroBlocks ?: 0L) > 0 }
            val after = main { bridge.stats }
            assertTrue(after.playerPending)
            assertTrue(after.audio > before.audio)
            assertEquals(6, after.encoderLevel!!.peaks.size)
            assertEquals(1, main { opens.size })
            val report = main { bridge.report() }
            assertTrue(report.contains("车机播放器（方法 8）· 尚未写出 · 等待控制通道"))
            assertTrue(report.contains("AUDIO 端口请求 0 次 · 方法 8 消息 0 次"))
            assertTrue(report.contains("M3 后车机 SET_PARAMETER 音频字段 · 未观察到"))
            assertTrue(report.contains("音乐解码后 · 非零"))
            assertTrue(report.contains("AAC 编码前 · 非零"))
            assertTrue(report.contains("声音 开启"))
            assertFalse(report.contains("车机已暂停"))
            assertTrue(report.contains("音频 PTS 早于最近 PCR"))
        }
    }

    @Test fun g9AutoKeepsSixChannelOutputAcrossInputChanges() = compareG9(MusicMode.AUTO)
    @Test fun g9DownmixKeepsStereoOutputAcrossInputChanges() = compareG9(MusicMode.INPUT)

    @Test fun downmixPresetAndTemporaryInputTestRespectEachOther() {
        main { bridge.disconnect() }
        try {
            click(R.id.back)
            dialog(R.id.musicMode, "${MusicMode.INPUT.label}\n${MusicMode.INPUT.detail}")
            click(R.id.debug)
            await { ui.findViewById<CompoundButton>(R.id.inputMode).let { it.isChecked && !it.isEnabled } }
            assertFalse(main { bridge.testingInput })
            click(R.id.back)
            dialog(R.id.musicMode, "${MusicMode.STEREO.label}\n${MusicMode.STEREO.detail}")
            click(R.id.debug)
            await { ui.findViewById<CompoundButton>(R.id.inputMode).let { !it.isChecked && it.isEnabled } }
            click(R.id.inputMode)
            await { bridge.testingInput && bridge.musicMode == MusicMode.INPUT }
            assertEquals(MusicMode.STEREO.name, context.getSharedPreferences("field", Context.MODE_PRIVATE)
                .getString("musicMode", null))
            click(R.id.inputMode)
            await { !bridge.testingInput && bridge.musicMode == MusicMode.STEREO }
        } finally {
            main { bridge.chooseMusicMode(MusicMode.AUTO) }
        }
    }

    private fun compareG9(mode: MusicMode) {
        val downmix = mode == MusicMode.INPUT
        val channels = if (downmix) 2 else 6
        val target = if (downmix) "双声道" else "5.1"
        val stem = if (downmix) "g9-compare-2" else "g9-compare-6"
        val network = requireNotNull(context.getSystemService(ConnectivityManager::class.java).activeNetwork)
        main { bridge.disconnect() }
        try {
            click(R.id.back)
            dialog(R.id.musicMode, "${mode.label}\n${mode.detail}")
            await { bridge.musicMode == mode && !bridge.testingInput }
            assertEquals(mode.label, main { ui.findViewById<TextView>(R.id.musicValue).text.toString() })
            assertEquals(mode.name, context.getSharedPreferences("field", Context.MODE_PRIVATE).getString("musicMode", null))
            click(R.id.debug)
            click(R.id.standby)
            main { bridge.prepareSender { sender, _ -> sender.openLoopback(network) } }
            withDisplay(stem, "2764:1426", audioModes = "AAC 0000000F 00") {
                receive(8)
                val route = main { requireNotNull(bridge.stats.audioPath) }
                assertEquals(channels, route.outputChannels)
                assertEquals(if (downmix) "AAC 00000001 00" else "AAC 00000004 00", route.selection)
                assertTrue(mode.requestApac(route.surround))
                val phone = beginFixture()
                phone.events.ready()
                await { bridge.projecting && phone.source.hasVideoOutput(110) }
                startPlayback(phone, 5)
                BufferedMusicPeer(phone.source).use { peer ->
                    peer.start(context.assets)
                    receive(pictures + 54)
                    await { (bridge.live?.apacFrames ?: 0) > 30 && bridge.live?.pcmChannels == 6 }
                    val stats = main { bridge.stats }
                    assertEquals(channels, stats.encoderLevel?.peaks?.size)
                    val timing = requireNotNull(stats.audioTiming)
                    assertTrue(timing.frames > 0 && timing.beforePcr in 0..timing.frames)
                    assertTrue(timing.maxFrameBytes > 7)
                    assertTrue((stats.encoderLevel?.nonzeroBlocks ?: 0) > 0)
                    assertTrue(if (downmix) stats.downmixedBlocks > 0 else stats.discreteBlocks > 0)
                    assertEquals(0L, if (downmix) stats.discreteBlocks else stats.downmixedBlocks)
                    val expected = "iPhone 5.1 → G9 $target"
                    assertTrue(main { bridge.report().contains("音频路径  ·  $expected") })
                    click(R.id.back)
                    await { ui.findViewById<TextView>(R.id.usbDescription).text.toString() == expected }
                    dashboardCapture(stem)
                    receive(pictures + 100)
                    await { bridge.live?.pcmChannels == 2 && bridge.live?.apacFrames == 226L }
                    val stereo = "iPhone 双声道 → G9 $target"
                    await { ui.findViewById<TextView>(R.id.usbDescription).text.toString() == stereo }
                    assertTrue(main { bridge.report().contains("音频路径  ·  $stereo") })
                    click(R.id.debug)
                }
            }
        } finally {
            main {
                if (bridge.active) bridge.disconnect()
                bridge.chooseMusicMode(MusicMode.AUTO)
            }
        }
    }

    @Test fun live51IsOptedInOnlyBeforeConnecting() {
        assertEquals(MusicMode.AUTO, main { bridge.musicMode })
        withDisplay("g9-live51", "2764:1426", audioModes = "AAC 00000005 00") {
            receive(30)
            await { bridge.stats.audio > 0 }
            assertTrue(main { bridge.stats.audioPath?.surround == true })
            assertTrue(main { bridge.report().contains("M4 选择 AAC 00000004 00 · RTSP 200") })
            assertTrue(main { bridge.report().contains("当前普通音源仅送前左、前右") })
            assertFalse(main { ui.findViewById<View>(R.id.musicMode).isEnabled })
            main { bridge.chooseMusicMode(MusicMode.STEREO) }
            assertEquals(MusicMode.AUTO, main { bridge.musicMode })
        }
        try {
            await { ui.findViewById<View>(R.id.musicMode).isEnabled }
            click(R.id.inputMode)
            await { bridge.musicMode == MusicMode.INPUT }
            val network = requireNotNull(context.getSystemService(ConnectivityManager::class.java).activeNetwork)
            main { bridge.prepareSender { sender, _ -> sender.openLoopback(network) } }
            withDisplay("g9-input-only", "2764:1426", audioModes = "AAC 00000005 00") {
                receive(30)
                assertTrue(main { bridge.stats.audioPath?.surround == false })
                assertTrue(main { bridge.report().contains("M4 选择 AAC 00000001 00 · RTSP 200") })
            }
            click(R.id.back)
            dialog(R.id.musicMode, "${MusicMode.STEREO.label}\n${MusicMode.STEREO.detail}")
            click(R.id.debug)
            await { bridge.musicMode == MusicMode.STEREO }
            main { bridge.prepareSender { sender, _ -> sender.openLoopback(network) } }
            withDisplay("g9-force-stereo", "2764:1426", audioModes = "AAC 00000005 00") {
                receive(22)
                assertFalse(main { bridge.stats.audioPath?.surround == true })
                assertTrue(main { bridge.report().contains("M4 选择 AAC 00000001 00 · RTSP 200") })
            }
        } finally {
            main {
                if (bridge.active) bridge.disconnect()
                bridge.chooseMusicMode(MusicMode.AUTO)
            }
        }
    }

    @Test fun bufferedFailureReopensStereoOnceAndCanBeCancelled() {
        click(R.id.gridMode)
        withDisplay("g9-usb-retry", "2764:1426") {
            receive(20)
            val attempts = mutableListOf<Fixture>()
            fun begin(): Fixture = main {
                lateinit var first: Fixture
                bridge.startPhone(stereoRetry = { _, listener -> Fixture(listener).also { attempts.add(it) } }) { _, listener ->
                    Fixture(listener).also { first = it }
                }
                first
            }
            val primary = begin()
            primary.events.ready()
            await { bridge.projecting }
            startPlayback(primary, 8)
            primary.events.retryStereo("APAC 配置不支持")
            primary.events.retryStereo("迟到的错误")
            await { !bridge.projecting && bridge.usbOpen && primary.closed }
            await(4000) { attempts.size == 1 }
            val retry = main { attempts.single() }
            retry.events.ready()
            await { bridge.projecting }
            startPlayback(retry, 14)
            assertTrue(main { bridge.report().contains("USB 回退双声道 · APAC 配置不支持") })
            retry.events.retryStereo("无法打开常规音频")
            await { !bridge.usbOpen && !bridge.projecting && retry.closed }
            val cancelled = begin()
            cancelled.events.retryStereo("测试取消重试")
            await { cancelled.closed && bridge.usbOpen }
            homeClick(R.id.usbCarplay)
            await { !bridge.usbOpen }
            receive(pictures + 60)
            assertEquals(1, main { attempts.size })
            assertTrue(main { bridge.active && !bridge.usbOpen && !bridge.projecting })
        }
    }

    @Test fun steeringWheelOverUibcToPhoneOnly() {
        withDisplay("g9-wheel", "2764:1426", capture = false) {
            fun key(code: Int, vararg actions: Int) {
                val json = actions.joinToString("") { action ->
                    """{"type":2,"action":$action,"keycode":$code,"metaState":0}"""
                }.toByteArray()
                // One fragmented JSON object followed by concatenated events.
                touch.getOutputStream().apply {
                    write(json, 0, 7)
                    write(json, 7, json.size - 7)
                }
            }
            receive(6)
            val phone = beginFixture()
            key(87, 0, 1)
            await { bridge.stats.keySummary.contains("UIBC 2 ·") }
            assertTrue(phone.mediaReports.isEmpty())
            phone.events.ready()
            await { bridge.projecting && phone.source.hasVideoOutput(110) }
            startPlayback(phone, 12)
            key(88, 0, 0, 1)
            key(87, 0, 1)
            key(126, 0, 1)
            key(127, 0, 1)
            key(85, 0, 1)
            key(24, 0, 1)
            key(8107, 0, 1)
            tap(4)
            await { bridge.live!!.mediaKeys == 5 && bridge.live!!.touches == 2 }
            assertEquals(listOf(5, 0, 4, 0, 1, 0, 2, 0, 3, 0), phone.mediaReports.toList())
            assertTrue(main { bridge.report().contains("媒体键 HID · 完整写出 5 次 · 失败或过期 0 次") })
            command("PAUSE")
            await { !phone.source.hasVideoOutput(110) }
            key(87, 0, 1)
            await { bridge.stats.keySummary.contains("UIBC 19 ·") }
            command("PLAY")
            await { phone.source.hasVideoOutput(110) }
            key(87, 0, 1)
            await { bridge.live!!.mediaKeys == 6 }
            phone.events.ended("test: USB detached")
            await { !bridge.projecting }
            key(88, 0, 1)
            await { bridge.stats.keySummary.contains("UIBC 23 ·") }
            assertEquals(12, phone.mediaReports.size)
            assertEquals(listOf(4, 0), phone.mediaReports.takeLast(2))
            phone.playback.join(1500)
        }
    }

    @Test fun musicFollowsOnlyThePhoneAndNeverLeaksIntoReport() {
        withDisplay("g9-music", "2764:1426", capture = false) {
            receive(6)
            val phone = beginFixture()
            phone.source.onIap2Frame(Iap2Messages.buildRaw(0x5001) {
                group(0) { string(1, "私人曲目"); string(12, "示例艺人"); string(6, "示例唱片") }
                group(1) { u8(0, 1) }
            })
            // This loopback has RTSP and media but no control socket. Only the newest
            // notification may wait for the car and a source change must cancel it.
            assertFalse(main { bridge.stats.musicPending })
            phone.events.ready()
            await { bridge.projecting && bridge.stats.musicPending }
            startPlayback(phone, 15)
            val report = main { bridge.report() }
            assertTrue(report.contains("0x5001 收到 1 次 · 播放"))
            assertTrue(report.contains("方法 10）本次连接写出 0 次 · 待发送"))
            for (text in listOf("私人曲目", "示例艺人", "示例唱片")) assertFalse(report.contains(text))
            command("PAUSE")
            await { !phone.source.hasVideoOutput(110) }
            phone.source.onIap2Frame(Iap2Messages.buildRaw(0x5001) { group(0) { string(1, "") } })
            command("PLAY")
            await { phone.source.hasVideoOutput(110) && !bridge.stats.musicPending }
            phone.source.onIap2Frame(Iap2Messages.buildRaw(0x5001) { group(0) { string(1, "另一首") } })
            await { bridge.stats.musicPending }
            phone.events.ended("test: USB detached")
            await { !bridge.projecting && !bridge.stats.musicPending }
            phone.playback.join(1500)
            assertFalse(phone.playback.isAlive)
        }
    }

    @Test fun phoneTakeoverPauseInputAndReturn() {
        click(R.id.gridMode)
        withDisplay("g9-phone", "2764:1426") {
            receive(18)
            if (ReceiverProbe.usbCheck(context) != null) {
                homeClick(R.id.usbCarplay)
                assertTrue(main { !bridge.usbOpen && bridge.notice.contains("USB") })
            }
            val cancelled = beginFixture()
            await { bridge.notice.contains("test: waiting") }
            tap(4)
            await { bridge.touch.sequence == "4" }
            homeClick(R.id.usbCarplay)
            cancelled.events.ready()
            receive(pictures + 6)
            assertTrue(main { cancelled.closed && !bridge.projecting && bridge.touch.sequence == "4" })
            val failed = beginFixture()
            failed.events.ended("test: failed")
            await { !bridge.usbOpen && bridge.notice.contains("test: failed") }
            assertTrue(main { failed.closed && bridge.touch.sequence == "4" })

            val session = beginFixture()
            session.events.ready()
            await { bridge.projecting && session.source.hasVideoOutput(110) }
            startPlayback(session, 45)
            await { bridge.live!!.blocks > 0 && bridge.live!!.keys > 0 }
            assertFalse(main { ui.findViewById<View>(R.id.touchPanel).isShown })
            tap(2)
            await { bridge.live!!.touches == 2 }
            assertEquals(0, main { bridge.touch.events })
            assertNotNull(session.hid.reportHex)
            command("PAUSE")
            await { !session.source.hasVideoOutput(110) }
            val count = main { bridge.live!!.frames }
            SystemClock.sleep(250)
            assertEquals(count, main { bridge.live!!.frames })
            val sentBeforeResume = main { bridge.stats.video.toInt() }
            command("PLAY")
            receive(sentBeforeResume + 22)
            tap(8)
            await { bridge.live!!.touches == 4 && bridge.live!!.touchFailures == 0 }
            session.events.ended("test: USB detached")
            await { !bridge.projecting && bridge.notice.contains("USB detached") }
            assertTrue(main { session.closed && bridge.mode == SourceMode.GRID && bridge.active })
            session.playback.join(1500)
            assertFalse(session.playback.isAlive)
            receive(pictures + 18)
            tap(7)
            await { bridge.touch.sequence == "7" }
            receive(pictures + 12)
            assertTrue(main { bridge.report().contains("HID 会话发送 4 次") })
        }
    }

    @Test fun incompatibleVideoOrMissingIdrReturnsToTestSource() {
        click(R.id.gridMode)
        withDisplay("g9-recover", "1920:1080") {
            receive(12)
            val bad = beginFixture()
            bad.events.ready()
            await { bridge.projecting && bad.source.hasVideoOutput(110) }
            bad.source.onVideoCodec(110, VideoCodec.H265)
            await { bad.closed && !bridge.usbOpen && bridge.notice.contains("HEVC") }
            receive(pictures + 12)
            val lost = beginFixture()
            // Simulate a disconnect on the receiver thread before the queued RECORD callback.
            main {
                lost.events.ready()
                lost.source.close()
            }
            await { lost.closed && !bridge.usbOpen && bridge.notice.contains("会话已关闭") }
            receive(pictures + 12)
            val stalled = beginFixture()
            stalled.events.ready()
            await { bridge.projecting && stalled.source.hasVideoOutput(110) }
            await(15_000) { stalled.closed && !bridge.usbOpen && bridge.notice.contains("关键帧超时") }
            receive(pictures + 12)
            tap(6)
            await { bridge.touch.sequence == "6" }
            receive(pictures + 10)
            assertTrue(checked(R.id.gridMode))
            assertTrue(main { bridge.report().contains("HEVC") && bridge.active })
        }
    }

    @Test fun lostRtspRestoresModeSoundAndTouchThenRespectsTeardown() {
        click(R.id.calibrationMode)
        withDisplay("g9-before", "2764:1426", stop = false) {
            receive(35)
            tap(4)
            await { bridge.touch.sequence == "4" }
            rtsp.close()
            await { bridge.retrying && bridge.active && !bridge.usbAvailable }
        }
        // Wait out the real first backoff. No manual action should be necessary.
        await(5000) { !bridge.retrying && opens.size == 2 }
        withDisplay("g9-after", "2764:1426", stop = false) {
            receive(12)
            assertTrue(main { bridge.touch.events == 0 && bridge.mode == SourceMode.CALIBRATION })
            tap(8)
            await { bridge.touch.sequence == "8" }
            receiveUntil(5600)
            assertTrue(main { bridge.stats.audio > 180 && bridge.calibration!!.duckCount == 1 })
            command("TEARDOWN")
            await { !bridge.active && !bridge.retrying }
            assertTrue(main { bridge.report().contains("车机已结束投送") })
            val report = main { bridge.report() }
            assertTrue(report.contains("恢复投送 1 次") && report.contains("第 2 次连接 · 中断"))
            assertEquals(report, context.getSharedPreferences("field", Context.MODE_PRIVATE).getString("last_report", null))
            assertEquals(listOf(true, true), main { opens.toList() })
        }
    }

    @Test fun touchResetBeforeFirstPhoneFrameRetainsTheSession() {
        click(R.id.gridMode)
        lateinit var session: Fixture
        withDisplay("g9-early-reset", "2764:1426", stop = false, capture = false) {
            receive(12)
            session = beginFixture()
            session.events.ready()
            await { bridge.projecting && session.source.hasVideoOutput(110) }
            // Abrupt UIBC reset while switching sources, before the phone's first IDR.
            resetTouch()
            await { bridge.retrying && !session.source.hasVideoOutput(110) }
            assertTrue(main { bridge.report().contains("UIBC 4321") && !session.closed && bridge.live!!.keys == 0L })
        }
        await(5000) { opens.size == 2 }
        withDisplay("g9-early-after", "2764:1426") {
            await { bridge.projecting && session.source.hasVideoOutput(110) }
            startPlayback(session, 35)
            tap(5)
            await { bridge.live!!.touches == 2 && bridge.stats.audio > 0 }
            assertTrue(main { !session.closed && bridge.live!!.keys > 0 && bridge.live!!.touchFailures == 0 })
            assertTrue(main { bridge.report().contains("恢复投送 1 次") })
        }
    }

    @Test fun retainedPhoneWaitsForFreshIdrAndReleasesTouch() {
        click(R.id.gridMode)
        lateinit var session: Fixture
        var previousFrames = 0L
        withDisplay("g9-usb-before", "2764:1426", stop = false) {
            receive(12)
            session = beginFixture()
            session.events.ready()
            await { bridge.projecting && session.source.hasVideoOutput(110) }
            startPlayback(session, 23)
            input(3, 0)
            await { bridge.live!!.touches == 1 }
            rtsp.close()
            await { bridge.retrying && !session.source.hasVideoOutput(110) }
            assertTrue(main { bridge.projecting && !session.closed && bridge.live!!.touches == 2 })
            previousFrames = main { bridge.live!!.frames.toLong() }
            homeClick(R.id.retryNow)
        }
        withDisplay("g9-usb-after", "2764:1426") {
            receive(36)
            await { bridge.projecting && bridge.live!!.frames > previousFrames && bridge.stats.audio > 0 }
            tap(5)
            await { bridge.live!!.touches == 4 && bridge.live!!.touchFailures == 0 }
            assertFalse(session.closed)
            session.events.ended("test: USB detached")
            await { session.closed && !bridge.projecting && bridge.mode == SourceMode.GRID }
            receive(pictures + 24)
            tap(7)
            await { bridge.touch.sequence == "7" }
            receive(pictures + 15)
        }
        session.playback.join(1500)
        assertFalse(session.playback.isAlive)
    }

    @Test fun stopDuringCountdownCancelsQueuedReconnect() = cancelReconnect(R.id.action)

    @Test fun disablingAutoDuringCountdownCancelsQueuedReconnect() = cancelReconnect(R.id.autoConnect)

    private fun cancelReconnect(id: Int) {
        withDisplay("g9-cancel", "1280:720", stop = false, capture = false) {
            receive(8)
            rtsp.close()
            await { bridge.retrying }
            homeClick(id)
            assertTrue(main { !bridge.active && !bridge.retrying })
            SystemClock.sleep(2300)
            assertTrue(main { !bridge.active && opens.size == 1 })
        }
    }

    @Test fun unplugDuringReconnectRestoresTestPatternOnly() {
        click(R.id.gridMode)
        withDisplay("g9-unplug", "2764:1426", stop = false, capture = false) {
            receive(10)
            val session = beginFixture()
            session.events.ready()
            await { bridge.projecting }
            rtsp.close()
            await { bridge.retrying }
            session.events.ended("test: unplugged")
            await { !bridge.usbOpen && session.closed && bridge.retrying }
            assertFalse(main { ui.findViewById<View>(R.id.usbCarplay).isEnabled })
            assertTrue(main { bridge.report().contains("test: unplugged") })
            homeClick(R.id.retryNow)
            session.events.ready()
        }
        withDisplay("g9-unplugged", "1280:720", capture = false) {
            receive(20)
            assertTrue(main { bridge.mode == SourceMode.GRID && !bridge.usbOpen })
            tap(6)
            await { bridge.touch.sequence == "6" }
        }
    }

    @Test fun aNewTouchSocketReleasesHeldFingerWithoutRestartingVideo() {
        click(R.id.gridMode)
        withDisplay("g9-touch", "2764:1426", capture = false) {
            receive(12)
            input(1, 0)
            await { bridge.touch.pressed == 1 }
            touch.close()
            await { bridge.touch.pressed == 0 && bridge.touch.events == 2 }
            Socket("127.0.0.1", 4321).use { replacement ->
                touch = replacement
                tap(9)
                await { bridge.touch.sequence == "9" }
                receive(35)
                assertTrue(main { opens.size == 1 && bridge.stats.audio > 0 })
            }
        }
    }

    @Test fun flappingLinksStopAtFiveRetriesAndRetainMute() {
        click(R.id.gridMode)
        homeClick(R.id.tone)
        repeat(6) { attempt ->
            withDisplay("g9-budget", "1280:720", stop = false, capture = false) {
                receive(9)
                tap(2)
                await { bridge.touch.sequence == "2" && bridge.stats.audio > 0 }
                assertTrue(main { !bridge.toneEnabled && bridge.mode == SourceMode.GRID })
                rtsp.close()
                if (attempt < 5) {
                    await { bridge.retrying }
                    homeClick(R.id.retryNow)
                } else {
                    await { !bridge.active }
                    assertTrue(main { !bridge.retrying && bridge.status.contains("上限") })
                }
            }
        }
        assertEquals(List(6) { true }, main { opens.toList() })
    }

    @Test fun usbReadyDuringBackoffChecksReplacementDisplaySize() {
        click(R.id.gridMode)
        lateinit var session: Fixture
        withDisplay("g9-wait", "2764:1426", stop = false, capture = false) {
            receive(12)
            session = beginFixture()
            rtsp.close()
            await { bridge.retrying }
            session.events.ready()
            await { bridge.projecting }
            homeClick(R.id.retryNow)
        }
        withDisplay("g9-resize", "1280:720", capture = false) {
            receive(16)
            await { !bridge.usbOpen && session.closed && bridge.notice.contains("规格") }
            tap(2)
            await { bridge.touch.sequence == "2" }
        }
    }

    @Test fun silentRtspPeerCannotLeaveTheConnectionStuck() {
        withDisplay("g9-timeout", "2764:1426", stop = false, capture = false) {
            // Deliberately leave the first M16 unanswered, keeping the RTP socket healthy.
            receiveUntil(27800)
            await(7500) { bridge.retrying }
            assertTrue(main { bridge.report().contains("未回应 RTSP 心跳") })
            homeClick(R.id.retryNow)
        }
        withDisplay("g9-resume", "2764:1426", capture = false) {
            receive(21)
            tap(3)
            await { bridge.touch.sequence == "3" && bridge.stats.audio > 0 }
            assertEquals(2, main { opens.size })
        }
    }

    @Test fun stalledMediaWriterReleasesQueueAndRestoresPlayback() {
        click(R.id.calibrationMode)
        withDisplay("g9-stalled", "2764:1426", stop = false, capture = false, smallWindow = true) {
            receive(9)
            // Keep the sockets open but stop reading RTP. The watchdog must release the
            // blocked writer before any missed RTSP heartbeat could trigger recovery.
            await(22_000) { bridge.retrying }
            val report = main { bridge.report() }
            assertTrue(report, report.contains("媒体发送超时") || report.contains("Media output:"))
            assertTrue(main { bridge.stats.videoOverflows > 0 && bridge.stats.audioEvictions > 0 })
            homeClick(R.id.retryNow)
        }
        withDisplay("g9-unstalled", "2764:1426", capture = false) {
            receive(34)
            tap(2)
            await { bridge.touch.sequence == "2" && bridge.stats.audio > 20 }
            assertTrue(main { opens.size == 2 && bridge.stats.keyframes > 0 && bridge.stats.videoOverflows == 0L })
        }
    }

    private fun emulatorKey(name: String) {
        check(Build.HARDWARE == "ranchu")
        android.os.ParcelFileDescriptor.AutoCloseInputStream(
            test.uiAutomation.executeShellCommand("input keyevent $name")).use { it.readBytes() }
    }

    private fun leaveDashboard(screenOff: Boolean) {
        // Match a user-started foreground service before removing the UI and test bindings.
        context.startService(Intent(context, BridgeService::class.java))
        main { ui.finish() }
        await { ui.isDestroyed }
        context.unbindService(binding)
        observing = false
        if (screenOff) {
            emulatorKey("KEYCODE_SLEEP")
            val power = context.getSystemService(PowerManager::class.java)
            await { !power.isInteractive }
        }
    }

    @Test fun foregroundServiceRestoresAfterDashboardIsDestroyed() {
        val screenOff = InstrumentationRegistry.getArguments().getString("sleepDuringRetry") == "yes"
        if (screenOff) check(Build.HARDWARE == "ranchu")
        val power = context.getSystemService(PowerManager::class.java)
        click(R.id.gridMode)
        try {
            withDisplay("g9-away", "2764:1426", stop = false, capture = false) {
                receive(15)
                leaveDashboard(screenOff)
                rtsp.close()
                await { bridge.retrying && !bridge.usbAvailable }
            }
            await(5000) { !bridge.retrying && opens.size == 2 }
            withDisplay("g9-background", "2764:1426", stop = false, capture = false) {
                receive(34)
                tap(6)
                await { bridge.touch.sequence == "6" && bridge.stats.audio > 20 }
                if (screenOff) assertFalse(power.isInteractive)
                command("TEARDOWN")
                await { !bridge.active && !bridge.retrying }
            }
        } finally {
            if (screenOff) emulatorKey("KEYCODE_WAKEUP")
        }
    }

    /** Opt-in. The host switches the display off after it sees the first sample.
     * Consume every packet, including sequence wraps, without saving hours of media. */
    @Test fun screenOffSoak() {
        val args = InstrumentationRegistry.getArguments()
        val seconds = args.getString("soakSeconds")?.toIntOrNull() ?: 0
        assumeTrue(seconds in 45..28800)
        val replay = args.getString("soakSource") == "replay"
        if (!replay) click(R.id.calibrationMode)
        val power = context.getSystemService(PowerManager::class.java)
        val samples = File(context.cacheDir, "g9-soak.csv")
        samples.writeText("seconds,interactive,pictures,audio,packets,maxGapMs,heartbeats,taps,pssKiB,threads," +
            "pcmDrops,audioDrops,videoDrops,videoOverflows,audioEvictions,longestWriteMs,slowWrites,maxAudioGapMs\n")
        val record = args.getString("recordSoak") == "yes"
        withDisplay("g9-soak", "2764:1426", stop = false, capture = record) {
            val start = SystemClock.elapsedRealtime()
            var next = 0
            var off = 0
            var taps = 0
            var lastAudio = 0L
            val interval = minOf(seconds / 4, 30)
            do {
                receive(pictures + 12)
                answerHeartbeats()
                val elapsed = ((SystemClock.elapsedRealtime() - start) / 1000).toInt()
                if (elapsed < next && elapsed < seconds) continue
                tap(taps % 9 + 1)
                taps++
                await { bridge.touch.releases == taps }
                val stats = main { bridge.stats }
                val mix = main { if (replay) bridge.replay!!.media else bridge.calibration!! }
                val interactive = power.isInteractive
                if (!interactive) off++
                samples.appendText(listOf(elapsed, interactive, pictures, stats.audio, stats.packets,
                    maxVideoGap / 90, heartbeats, taps, Debug.getPss(), Thread.getAllStackTraces().size,
                    stats.droppedPcmFrames, mix.audioDrops, mix.videoDrops, stats.videoOverflows,
                    stats.audioEvictions, stats.longestWriteMs, stats.slowWrites, maxAudioGap / 90).joinToString(",") + "\n")
                assertTrue(stats.audio > lastAudio && stats.video > 0)
                lastAudio = stats.audio
                next += interval
                if (elapsed >= seconds) break
            } while (true)
            assertTrue("Screen was not off for the soak", off * 4 >= taps * 3)
            assertTrue(heartbeats >= seconds / 22 - 1)
            // Always keep a short, independently decodable sample, even without full recording.
            File(context.cacheDir, "g9-soak-tail.ts").outputStream().buffered().use { output ->
                file = output
                val end = SystemClock.elapsedRealtime() + 20_000
                do {
                    receive(pictures + 12)
                    answerHeartbeats()
                } while (SystemClock.elapsedRealtime() < end)
                file = null
            }
            assertFalse(power.isInteractive)
            assertTrue(main { bridge.active && !bridge.retrying && opens.size == 1 })
            main { bridge.disconnect() }
        }
    }

    /** Opt-in cross-OS test. The Swift source only knows which cells to light through returned HID. */
    @Test fun liveAppleVideoAudioAndHidAcrossReconnect() {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("applePort")?.toIntOrNull()
        assumeTrue(Build.HARDWARE == "ranchu" && port != null)
        val laps = appleExtraLaps
        val display = if (args.getString("appleHeight") == "720") "1280:720" else "2764:1426"
        click(R.id.gridMode)
        lateinit var phone: SimulatorPhone
        fun openPhone() {
            main {
                bridge.startPhone { plan, events ->
                    SimulatorPhone(plan, events, requireNotNull(port)).also { phone = it }
                }
            }
            await(11000) { bridge.live?.keys?.let { it > 0 } == true || !bridge.usbOpen || phone.error != null }
            assertTrue(phone.error ?: main { bridge.report() }, main { bridge.projecting })
        }
        fun checkPhone() {
            val snapshot = main { bridge.live!! }
            assertTrue(snapshot.toString(), snapshot.frames >= 250 && snapshot.blocks > 1000 &&
                snapshot.promptBlocks > 1000 && snapshot.duckCount > 0 && snapshot.touchFailures == 0)
        }
        fun checkRestored() {
            assertTrue(main { bridge.projecting && bridge.stats.audio > 20 && bridge.stats.keyframes > 0 })
            assertTrue(phone.requests.get() > 0)
        }
        fun finishPhone() {
            assertNull(phone.error)
            assertEquals(0, phone.invalidPackets.get())
            phone.finish()
            await { !bridge.usbOpen && bridge.mode == SourceMode.GRID }
            assertNull(phone.error)
        }
        if (vehicle != null) {
            // A second emulator drives RTSP and gestures. Observe only through the service,
            // with no control link between the two tests outside of the media protocol.
            await(20000) { bridge.usbAvailable && bridge.stats.video >= 12 }
            openPhone()
            val power = context.getSystemService(PowerManager::class.java)
            try {
                leaveDashboard(screenOff = true)
                await(20000) { bridge.retrying && bridge.projecting && bridge.live!!.touches == 27 }
                assertFalse(power.isInteractive)
                checkPhone()
                File(context.cacheDir, "g9-apple.txt").writeText(main { bridge.report() })
                await(18000 + laps * 8000L) {
                    opens.size == 2 && bridge.stats.video >= 168 + 240 * laps && bridge.live?.touches == 29
                }
                assertFalse(power.isInteractive)
                checkRestored()
                finishPhone()
                await(6000) { bridge.touch.sequence == "7" && !bridge.active }
                assertFalse(power.isInteractive)
                assertTrue(main { bridge.report().contains("恢复投送 1 次") })
                File(context.cacheDir, "g9-apple-resume.txt").writeText(main { bridge.report() })
            } finally {
                emulatorKey("KEYCODE_WAKEUP")
            }
            return
        }
        withDisplay("g9-apple", display, stop = false) {
            receive(12)
            openPhone()
            receive(main { bridge.stats.video.toInt() } + 9)
            appleGestures()
            await { bridge.live!!.touches == 25 }
            receive(pictures + 164)
            checkPhone()
            input(4, 0)
            await { bridge.live!!.touches == 26 }
            receive(pictures + 5)
            rtsp.close()
            await { bridge.retrying && bridge.projecting && bridge.live!!.touches == 27 }
        }
        await(5000) { !bridge.retrying && opens.size == 2 }
        withDisplay("g9-apple-resume", display) {
            receive(35)
            checkRestored()
            tap(5)
            await { bridge.live!!.touches == 29 && bridge.live!!.touchFailures == 0 }
            receiveWithHeartbeats(168 + 240 * laps)
            finishPhone()
            receive(pictures + 15)
            tap(7)
            await { bridge.touch.sequence == "7" }
            receive(pictures + 18)
            assertTrue(main { bridge.report().contains("恢复投送 1 次") })
        }
    }

    /** Opt-in emulator test. Requires Android VPN consent and an echo server on host loopback. */
    @Test fun ipv4AndCarLinkRemainAvailableDuringUsbTunnel() {
        val arg = InstrumentationRegistry.getArguments().getString("vpnEchoPort")
        assumeTrue(arg != null)
        val port = checkNotNull(arg).toInt()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        fun tunnel() = manager.activeNetwork?.takeIf {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        fun checkIpv4() = Socket().use { socket ->
            socket.soTimeout = 2000
            socket.connect(InetSocketAddress("10.0.2.2", port), 2000)
            socket.getOutputStream().write(71)
            assertEquals(71, socket.getInputStream().read())
        }
        assertNull(tunnel())
        checkIpv4()
        ReceiverProbe.vpnConsent(context)?.let { permission ->
            main { ui.startActivityForResult(permission, 900) }
            await(90_000) { ReceiverProbe.vpnConsent(context) == null }
        }
        val service = CompletableFuture<CarPlayVpnService>()
        val binding = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service.complete((binder as CarPlayVpnService.LocalBinder).service)
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        check(context.bindService(Intent(context, CarPlayVpnService::class.java), binding, Context.BIND_AUTO_CREATE))
        try {
            click(R.id.gridMode)
            withDisplay("g9-vpn", "1920:1080") {
                receive(10)
                val previous = main { bridge.stats }
                service.get(5, TimeUnit.SECONDS).openTestTunnel().use {
                    await { tunnel() != null }
                    val link = requireNotNull(manager.getLinkProperties(requireNotNull(tunnel())))
                    assertTrue(link.linkAddresses.any { it.address == InetAddress.getByName("fe80::2") && it.prefixLength == 64 })
                    assertTrue(link.routes.any { it.destination.address.isLinkLocalAddress && it.destination.prefixLength == 64 })
                    assertFalse(link.routes.any { it.isDefaultRoute })
                    checkIpv4()
                    receive(pictures + 18)
                    tap(5)
                    await { bridge.touch.sequence == "5" && bridge.stats.audio > previous.audio }
                    // VPN changes may leave older pictures buffered in the TCP socket.
                    receive(main { bridge.stats.video.toInt() } + 12)
                }
                await { tunnel() == null }
                checkIpv4()
                tap(9)
                await { bridge.touch.sequence == "59" }
                receive(main { bridge.stats.video.toInt() } + 12)
            }
        } finally {
            context.unbindService(binding)
        }
    }
}
