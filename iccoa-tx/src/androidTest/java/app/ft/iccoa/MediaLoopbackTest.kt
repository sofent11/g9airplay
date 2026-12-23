package app.ft.iccoa

import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.ft.projection.VideoPlan
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayHid
import dev.carbridge.core.ProjectionSource
import dev.carbridge.core.MediaSink
import dev.carbridge.core.withSound
import dev.carbridge.demo.DemoSource
import dev.carbridge.rx.CarPlaySource
import dev.carbridge.rx.BufferedMusicPeer
import dev.carbridge.rx.M2Recording
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.FutureTask
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean

/** Local sink for the post-pairing media path. No BLE, real car, PIN or credential is involved. */
class MediaLoopbackTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val context = test.targetContext
    private val loopback = "127.0.0.1"

    @Test fun transmitAndReturnNineTaps() = loopback(replay = false)

    @Test fun passThroughAvcAndReturnNineContacts() = loopback(replay = true)

    @Test fun bufferedApacToIccoa51() = loopback(replay = true, surround = true)
    @Test fun bufferedApacToStereoCar() = loopback(replay = true, surround = false)
    @Test fun unmuteWhileReceivingApac51() = loopback(replay = true, surround = true, startMuted = true)

    private fun loopback(replay: Boolean, surround: Boolean? = null, startMuted: Boolean = false) {
        val network = requireNotNull(context.getSystemService(ConnectivityManager::class.java).activeNetwork)
        val failure = AtomicReference<String>()
        val contacts = CopyOnWriteArrayList<AirPlayContact>()
        val media = CopyOnWriteArrayList<Int>()
        val source: ProjectionSource = if (replay) CarPlaySource({}, { contacts.addAll(it) }) { index ->
            AirPlayHid.mediaClick(index) { uid, bytes ->
                check(uid == 0x2a2a2a2c)
                media.add(bytes.single().toInt())
            }
        } else DemoSource(context.assets) { failure.set(it) }
        var task: FutureTask<Unit>? = null
        var peer: BufferedMusicPeer? = null
        val audible = AtomicBoolean(!startMuted)
        val output = if (!startMuted) source else object : ProjectionSource by source {
            override fun play(plan: VideoPlan, sink: MediaSink) = source.play(plan, sink.withSound(audible::get))
        }
        val sender = CarLinkSender(context, output, {}, {}, { reason, _ -> failure.set(reason) },
            prefer51 = surround != null)
        try {
            test.runOnMainSync {
                sender.audioEnabled = audible.get()
                sender.openMedia(network, loopback)
            }
            ServerSocket(0, 1, InetAddress.getByName(loopback)).use { listener ->
                listener.soTimeout = 6000
                Socket(loopback, 7236).use { car ->
                    car.soTimeout = 5000
                    val control = DataInputStream(car.getInputStream())
                    fun read() = IccoaRtsp.read(control)
                    fun send(request: String) = car.getOutputStream().write(request.toByteArray())
                    fun reply(body: String = "") {
                        val sequence = read().headers["cseq"]
                        send("RTSP/1.0 200 OK\r\nCSeq: $sequence\r\nContent-Length: ${body.length}\r\n\r\n$body")
                    }
                    fun command(method: String, seq: Int, extra: String = "") {
                        send("$method * RTSP/1.0\r\nCSeq: $seq\r\n$extra\r\n")
                        assertTrue(read().first.contains("200"))
                    }
                    reply()
                    command("OPTIONS", 20)
                    val audio = when (surround) {
                        true -> "wfd_audio_codecs: AAC 0000000F 00\r\n"
                        false -> "wfd_audio_codecs: AAC 00000001 00\r\n"
                        null -> ""
                    }
                    reply("wfd_car_display_mode: display=2764:1426;dpi=200;fps=30\r\n$audio")
                    reply()
                    reply()
                    command("SETUP", 21, "Transport: RTP/AVP/TCP;unicast;client_port=${listener.localPort}\r\n")
                    command("PLAY", 22)
                    if (surround == true) {
                        sender.onMessage(1, IccoaPortNegotiation.REQUEST, byteArrayOf(8, 2))
                        sender.onMessage(1, IccoaAudioPlayerState.METHOD, byteArrayOf())
                        sender.onMessage(4, IccoaAudioPlayerState.METHOD, byteArrayOf())
                        test.runOnMainSync {
                            assertEquals(1, sender.stats().audioPortRequests)
                            assertEquals(1, sender.stats().incomingPlayerMessages)
                        }
                    }
                    listener.accept().use { socket ->
                        socket.soTimeout = 7000
                        val input = DataInputStream(socket.getInputStream().buffered())
                        if (source is CarPlaySource) {
                            val deadline = SystemClock.elapsedRealtime() + 4000
                            while (!source.hasVideoOutput(110) && SystemClock.elapsedRealtime() < deadline) {
                                SystemClock.sleep(10)
                            }
                            assertTrue(source.hasVideoOutput(110))
                            test.waitForIdleSync()
                            task = FutureTask { M2Recording(context.assets, source).playOnce() }
                            Thread(task, "M3-replay-test").start()
                        }
                        val name = when (surround) {
                            true -> if (startMuted) "g9-unmute.ts" else "g9-apac51.ts"
                            false -> "g9-apac2.ts"
                            null -> if (replay) "g9-m3.ts" else "g9.ts"
                        }
                        File(context.cacheDir, name).outputStream().buffered().use { file ->
                            var pictures = 0
                            var audioUnits = 0
                            fun receive(ms: Long, untilFrames: Int = 0, untilAudio: Int = 0) {
                                val end = SystemClock.elapsedRealtime() + ms
                                do {
                                    val rtp = ByteArray(input.readUnsignedShort())
                                    input.readFully(rtp)
                                    assertEquals(33, rtp[1].toInt() and 127)
                                    assertEquals(0, (rtp.size - 12) % 188)
                                    for (i in 12 until rtp.size step 188) {
                                        assertEquals(0x47, rtp[i].toInt())
                                        val pid = ((rtp[i+1].toInt() and 31) shl 8) or (rtp[i+2].toInt() and 255)
                                        if (rtp[i+1].toInt() and 64 != 0) {
                                            if (pid == 256) pictures++
                                            if (pid == 257) audioUnits++
                                        }
                                    }
                                    file.write(rtp, 12, rtp.size - 12)
                                    assertNull(failure.get())
                                    // Never cut an access unit in half when retaining the test recording.
                                    val now = SystemClock.elapsedRealtime()
                                    check(now < end + 5000) { "Missing RTP marker" }
                                    val done = if (untilFrames > 0) pictures >= untilFrames && audioUnits >= untilAudio else now >= end
                                    if (done && rtp[1].toInt() and 128 != 0) break
                                } while (true)
                            }
                            // Measure audible time after the first picture, independently of codec startup.
                            receive(0, untilFrames = 1)
                            if (surround != null) {
                                receive(0, untilFrames = 2, untilAudio = 3)
                                peer = BufferedMusicPeer(source as CarPlaySource)
                                peer.start(context.assets)
                            }
                            receive(2400)
                            if (surround != null) {
                                val report = (source as CarPlaySource).snapshot()
                                val sent = sender.stats()
                                assertTrue("$report $sent", report.apacFrames >= 40 && report.bufferedFailure.isEmpty() &&
                                    sent.audio >= 40 && (sent.discreteBlocks + sent.downmixedBlocks) >= 40)
                                assertTrue(requireNotNull(report.decodedLevel).nonzeroBlocks > 0)
                                if (startMuted) {
                                    assertFalse(sent.playerPending)
                                    assertEquals(0L, requireNotNull(sent.encoderLevel).nonzeroBlocks)
                                    test.runOnMainSync {
                                        audible.set(true)
                                        sender.audioEnabled = true
                                        // The local media peer has no UCAR socket. The start must be pending.
                                        assertTrue(sender.stats().playerPending)
                                    }
                                }
                            }
                            if (replay) {
                                // CONTROL(12) after the session layer. DOWN and metaState=0
                                // are elided in proto3. Include a nonzero optional timestamp.
                                for (code in listOf(87, 88, 127, 126, 85)) {
                                    sender.onMessage(1, 12, byteArrayOf(16, code.toByte(), 32, -128, 1))
                                    sender.onMessage(1, 12, byteArrayOf(8, 1, 16, code.toByte()))
                                }
                            }
                            Socket(loopback, 4321).use { uibc ->
                                for (y in listOf(285, 510, 740)) for (x in listOf(200, 540, 880)) {
                                    for (action in 0..1) {
                                        val event = """{"type":1,"action":$action,"width":1080,"height":900,"x0":$x,"y0":$y}"""
                                        uibc.getOutputStream().write(event.toByteArray())
                                    }
                                    receive(120)
                                }
                            }
                            receive(1300)
                            if (source is CarPlaySource) {
                                receive(5000, untilFrames = 215, untilAudio = if (surround != null) 220 else 332)
                                task!!.get(3, java.util.concurrent.TimeUnit.SECONDS)
                                val report = source.snapshot()
                                assertEquals(listOf(4, 0, 5, 0, 2, 0, 1, 0, 3, 0), media.toList())
                                assertEquals(5, report.mediaKeys)
                                assertEquals(0, report.mediaKeyFailures)
                                // The reader can consume the final packet before the writer returns from
                                // write() and increments its counters. Require both observations to agree.
                                val deadline = SystemClock.elapsedRealtime() + 1000
                                while (sender.stats().let { it.video < pictures || it.audio < audioUnits } &&
                                    SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(5)
                                val written = sender.stats()
                                assertEquals(215L, report.frames)
                                assertEquals(report.frames, pictures.toLong())
                                assertEquals(report.frames, written.video)
                                assertEquals(8L, written.keyframes)
                                if (surround == null) {
                                    assertEquals(332L, written.audio)
                                    assertEquals(332, audioUnits)
                                } else {
                                    assertEquals(report.toString(), 226L, report.apacFrames)
                                    assertEquals(248L, report.bufferedPackets)
                                    assertEquals(0L, report.bufferedRejected)
                                    assertEquals(1, report.bufferedRate)
                                    assertEquals(report.toString(), 2, report.pcmChannels)
                                    assertTrue(report.toString(), report.audio.contains("103 · AAC_LC"))
                                    assertEquals(written.toString(), surround, written.audioPath?.surround)
                                    assertEquals(if (surround) 6 else 2, written.audioPath?.outputChannels)
                                    assertTrue(requireNotNull(written.encoderLevel).nonzeroBlocks > 0)
                                    assertTrue(written.toString(), written.audio >= 220 && !written.surroundFailure)
                                    assertEquals(written.toString(), 226L, if (surround) written.discreteBlocks else written.downmixedBlocks)
                                    assertEquals(0L, if (surround) written.downmixedBlocks else written.discreteBlocks)
                                }
                                assertEquals(18, contacts.size)
                                assertEquals(18, report.touches)
                                assertEquals(0, report.touchFailures)
                                contacts.chunked(2).forEachIndexed { i, (down, up) ->
                                    assertTrue(down.down)
                                    assertEquals(down.copy(down = false), up)
                                    assertEquals(listOf(200, 540, 880)[i % 3] / 1080.0, down.x, .002)
                                    assertEquals(listOf(285, 510, 740)[i / 3] / 900.0, down.y, .002)
                                }
                                android.util.Log.i("G9Test", "M3: $report written=$written")
                                test.runOnMainSync { sender.close() }
                                return
                            }
                            check(source is DemoSource)
                            assertEquals("123456789", source.report.sequence)
                            assertEquals(9, source.report.completed)
                            assertEquals(18, source.report.events)
                            val before = sender.stats()
                            assertTrue(before.toString(), before.video > 10 && before.audio > 50 && before.keyframes > 0)
                            command("PAUSE", 23)
                            SystemClock.sleep(350)
                            val paused = sender.stats()
                            SystemClock.sleep(250)
                            assertEquals(paused, sender.stats())
                            source.toneEnabled = false
                            command("PLAY", 24)
                            receive(0, untilFrames = pictures + 1)
                            receive(2400)
                            val after = sender.stats()
                            assertTrue(after.toString(), after.keyframes > paused.keyframes && after.audio > paused.audio)
                            android.util.Log.i("G9Test", "before=$before paused=$paused after=$after touches=${source.report.sequence}")
                            // End the session deliberately before either receiver socket closes.
                            test.runOnMainSync { sender.close() }
                        }
                    }
                }
            }
        } finally {
            task?.cancel(true)
            peer?.close()
            test.runOnMainSync { sender.close() }
            // receive() checks transport errors while the test peer is still connected.
        }
    }
}
