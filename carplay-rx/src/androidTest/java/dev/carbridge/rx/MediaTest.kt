package dev.carbridge.rx

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.shilapi.xcertplay.iap2.message.Iap2Messages
import com.shilapi.xcertplay.transport.Iap2ArtworkTransfer
import dev.carbridge.core.MediaKey
import dev.carbridge.core.NowPlaying
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import androidx.test.platform.app.InstrumentationRegistry
import app.ft.projection.CarTouch
import app.ft.projection.VideoPlan
import com.shilapi.xcertplay.airplay.*
import dev.carbridge.core.MediaSink
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class MediaTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val plan = VideoPlan(1920, 1080, 1920, 1080, 30, 6_000_000)
    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val avcC = hex("0142c029ffe100136742c0298d680780227e59080808083c2211a801000668ce01a835c8")

    private class Probe : MediaSink, NativePcmOutput {
        val frames = MessageDigest.getInstance("SHA-256")
        val pcm = CopyOnWriteArrayList<PcmBlock>()
        var lastPts = Long.MIN_VALUE
        val tracks = CopyOnWriteArrayList<NowPlaying?>()
        override fun nowPlaying(track: NowPlaying?) { tracks.add(track) }
        var configs = 0

        override fun configure(bytes: ByteArray) {
            assertEquals(7, bytes[4].toInt() and 31)
            assertEquals(8, bytes[27].toInt() and 31)
            configs++
        }

        override fun frame(data: ByteArray, key: Boolean, ptsUs: Long) {
            assertTrue(configs > 0)
            if (lastPts == Long.MIN_VALUE) assertTrue(key)
            assertTrue(ptsUs > lastPts)
            lastPts = ptsUs
            frames.update(ByteBuffer.allocate(4).putInt(data.size).array())
            frames.update(data)
        }

        override fun pcm(block: PcmBlock) { pcm.add(block) }
        override fun audio(pcm: ByteArray, ptsUs: Long) = error("double playback")

        fun checkRecording(report: ReceiverStats) {
            val hash = frames.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            Log.i("M3Probe", "M2 recording $report hash=$hash")
            assertEquals(215L, report.frames)
            assertEquals(8L, report.keys)
            assertEquals(0L, report.videoDrops)
            assertEquals(1, configs)
            // ffprobe packet boundaries, four-byte lengths replaced with 00 00 00 01.
            assertEquals("404db5431186f5d7c7825a47c87c41f5818dbca807acb2f55337cef72f25ba7f", hash)
        }

        fun checkSignal(hz: Int, channels: Int) {
            assertTrue(pcm.isNotEmpty())
            assertTrue(pcm.all { it.sampleRate == 48000 && it.channels == channels })
            assertTrue(pcm.zipWithNext().all { (a, b) -> b.ptsUs > a.ptsUs })
            val samples = ByteBuffer.wrap(ByteArrayOutputStream().apply {
                pcm.forEach { write(it.pcm16le) }
            }.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var peak = 0
            var strongest = 0.0
            for (frequency in hz - 60..hz + 60 step 5) {
                var real = 0.0
                var imag = 0.0
                var index = 0
                while (index < minOf(samples.limit() / channels, 12000)) {
                    val angle = index * (Math.PI * 2 * frequency / 48_000)
                    val sample = samples[index * channels].toDouble()
                    real += sample * cos(angle)
                    imag += sample * sin(angle)
                    index++
                }
                val power = real * real + imag * imag
                if (power > strongest) {
                    strongest = power
                    peak = frequency
                }
            }
            assertTrue("peak $peak Hz expected $hz", abs(peak - hz) <= 5)
            Log.i("M3Probe", "PCM16LE 48000 Hz channels=$channels blocks=${pcm.size} bytes=${samples.limit()*2} peak=$peak Hz")
        }
    }

    private fun await(result: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 2500
        while (!result() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(10)
        assertTrue(result())
    }

    @Test fun previewMapsContentAndDisconnectedSessionNeverAcknowledgesTouch() {
        val contacts = CopyOnWriteArrayList<List<AirPlayContact>>()
        lateinit var session: AirPlaySession
        CarPlaySource { input ->
            contacts.add(input)
            session.sendTouch(input)
        }.use { rx ->
            val config = AirPlayConfig("Test", "02:00:00:00:00:01", "02:00:00:00:00:01", "950.7.1",
                AirPlayDisplayConfig(1920, 1080, fps = 30))
            session = AirPlaySession(Socket(), config, AirPlayIdentity.generate(), PairingStore(), null,
                object : AirPlaySessionListener {}, rx.engine)
            session.use {
                rx.play(plan, Probe())
                rx.onVideoCodec(110, VideoCodec.H264)
                rx.onVideoConfig(110, avcC)
                rx.onVideoFrame(110, byteArrayOf(0, 0, 0, 1, 0x65, 1))
                fun event(action: Int, y: Float): Boolean {
                    val motion = MotionEvent.obtain(0L, 1L, action, 500f, y, 0)
                    return try { rx.previewTouch(motion, 1000, 1000) } finally { motion.recycle() }
                }
                assertFalse(event(MotionEvent.ACTION_DOWN, 40f))
                assertTrue(event(MotionEvent.ACTION_DOWN, 500f))
                assertTrue(event(MotionEvent.ACTION_CANCEL, 0f))
                await { rx.snapshot().touchFailures == 2 }
                assertEquals(AirPlayContact(0, .5, .5, true), contacts.first().single())
                assertTrue(contacts.last().isEmpty())
                assertEquals(0, rx.snapshot().touches)
            }
        }
    }

    @Test fun bufferedMusicRequiresLegacyAacEvenWhenFormatIndexIsPresent() {
        // Synthetic SETUP metadata only. No phone, audio packets or production session.
        val engine = CarPlayMediaEngine(object : com.shilapi.xcertplay.airplay.MediaSink {})
        val config = AirPlayConfig("Test", "02:00:00:00:00:01", "02:00:00:00:00:01", "950.7.1",
            AirPlayDisplayConfig(1920, 1080, fps = 30), mainBufferedAudio = true)
        val host = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, host).use { server ->
            Socket(host, server.localPort).use {
                AirPlaySession(server.accept(), config, AirPlayIdentity.generate(), PairingStore(), null,
                    object : AirPlaySessionListener {}, engine).use { session ->
                    fun setup(bits: Long, index: Int) = engine.onBufferedAudio(session, mapOf(
                        "type" to 103, "audioType" to "media", "spf" to 1024, "shk" to ByteArray(32),
                        "audioFormat" to bits, "audioFormatIndex" to index,
                    ))
                    // The extended-only 5.1 example and the AAC index alone are both declined.
                    assertNull(setup(0L, 65))
                    assertNull(setup(0L, 23))
                    val response = requireNotNull(setup(0x800000L, 23))
                    assertEquals(103, response["type"])
                    assertTrue((response["dataPort"] as Int) > 0)
                }
            }
        }
    }

    @Test fun sessionPublishes103ExactlyWhenThePhoneProposesMainBuffered() {
        val engine = CarPlayMediaEngine(object : com.shilapi.xcertplay.airplay.MediaSink {})
        val config = AirPlayConfig("Test", "02:00:00:00:00:01", "02:00:00:00:00:01", "950.7.1",
            AirPlayDisplayConfig(1920, 1080, fps = 30), mainBufferedAudio = true, apac51 = true)
        AirPlaySession(Socket(), config, AirPlayIdentity.generate(), PairingStore(), null,
            object : AirPlaySessionListener {}, engine).use { session ->
            fun offered(): Boolean {
                val info = session.sessionInfo()
                val offered = (info["audioFormats"] as List<*>).filterIsInstance<Map<*, *>>()
                    .any { it["type"] == 103 && it["audioOutputFormatsExtended"] == listOf(65, 23) }
                assertEquals("mainBufferedInfo" in info, offered)
                return offered
            }
            assertFalse(offered())
            assertFalse("mainBuffered" in session.negotiateFeatures(listOf("iAPChannel")))
            assertFalse(offered())
            assertTrue("mainBuffered" in session.negotiateFeatures(listOf("mainBuffered")))
            assertTrue(offered())
        }
    }

    @Test fun apacPartialAndFullTrimPreserveDecoderAndClock() {
        val out = Probe()
        val id = AudioStreamId(103, "media")
        val config = hex("7c41800c042000404b007c0000") // channel-only test fixture
        assertTrue(PhoneSession.apacAvailable)
        CarPlaySource { false }.use { rx ->
            rx.play(plan, out)
            val start = System.nanoTime() / 1000
            rx.startStream(id, ApapMusic.surround, 0, start)
            rx.onBufferedUnit(id, BufferedMusicUnit(hex("400000"), config, 1024, 0), 0)
            rx.onBufferedUnit(id, BufferedMusicUnit(hex("4000"), config, 48, 24), 1024)
            rx.finishRecording()
            assertEquals(rx.snapshot().toString(), 1, out.pcm.size)
            val pcm = out.pcm.single()
            assertEquals(6, pcm.channels)
            assertEquals((1024 - 48 - 24) * 12, pcm.pcm16le.size)
            assertEquals(start + 1024 * 1_000_000L / 48_000 + 1000L, pcm.ptsUs)
            assertEquals(0L, rx.snapshot().audioDrops)
        }
    }

    @Test fun unsupportedApacConfigRequestsOneFallbackAndEmitsNoPcm() {
        val errors = CopyOnWriteArrayList<String>()
        val id = AudioStreamId(103, "media")
        val out = Probe()
        CarPlaySource({ errors.add(it) }) { false }.use { rx ->
            rx.play(plan, out)
            rx.onAudioStarted(id, ApapMusic.surround, 0)
            rx.onBufferedUnit(id, BufferedMusicUnit(hex("4000"), ByteArray(13), 0, 0), 0)
            await { errors.size == 1 }
            rx.onBufferedStatus("late event", fallback = true)
            assertEquals(rx.snapshot().bufferedFailure, errors.single())
            assertTrue(errors.single().contains("APAC 配置不支持"))
            assertTrue(out.pcm.isEmpty())
            assertEquals(0L, rx.snapshot().apacFrames)
        }
    }

    @Test fun fullM2RecordingMatchesExternalDigestAndTone() {
        val out = Probe()
        CarPlaySource { false }.use { rx ->
            rx.play(plan, out)
            M2Recording(context.assets, rx).playOnce()
            val report = rx.snapshot()
            out.checkRecording(report)
            assertEquals(0L, report.audioDrops)
            assertEquals(332 * 1024 * 4L, report.pcmBytes)
            out.checkSignal(660, 2)
        }
    }

    @Test fun opusMonoWithDifferentRtpClock() {
        val out = Probe()
        CarPlaySource { false }.use { rx ->
            rx.play(plan, out)
            val music = AudioStreamId(100, "media")
            val format = AudioStreamCodec.fromFormatBits(0x20000000, 100)
            assertEquals(24000, format.rtpClockRate)
            rx.onAudioStarted(music, format, 0)
            packets("mono.ogg").forEachIndexed { i, bytes ->
                rx.onAudioRtp(music, format, bytes, i * format.rtpClockRate / 50)
            }
            await { out.pcm.size >= 18 }
            out.checkSignal(900, 1)
            assertEquals(20_000L, out.pcm[5].ptsUs - out.pcm[4].ptsUs)
        }
    }

    @Test fun blockedAudioOutputDoesNotHoldTheSessionLock() {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        val old = mutableListOf<Long>()
        CarPlaySource { false }.use { rx ->
            val music = AudioStreamId(100, "media")
            val format = AudioStreamCodec.fromFormatBits(0x800, music.type, music.audioType)
            val packet = ByteArray(12 + 882 * 4)
            val sink = object : MediaSink {
                override fun configure(bytes: ByteArray) = Unit
                override fun frame(data: ByteArray, key: Boolean, ptsUs: Long) = Unit
                override fun audio(pcm: ByteArray, ptsUs: Long) {
                    old += ptsUs
                    writing.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            rx.play(plan, sink)
            rx.onAudioStarted(music, format, 0)
            repeat(3) { rx.onAudioRtp(music, format, packet, it * 882) }
            assertTrue(writing.await(2, TimeUnit.SECONDS))
            val switched = CountDownLatch(1)
            val input = Thread {
                rx.onAudioRtp(music, format, packet, 3 * 882)
                rx.pause()
                rx.play(plan, object : MediaSink by sink {
                    override fun audio(pcm: ByteArray, ptsUs: Long) { resumed.countDown() }
                })
                rx.onAudioRtp(music, format, packet, 4 * 882)
                switched.countDown()
            }
            input.start()
            try {
                assertTrue("Audio output is blocking source changes", switched.await(1, TimeUnit.SECONDS))
            } finally {
                release.countDown()
                input.join(2000)
            }
            assertTrue(resumed.await(2, TimeUnit.SECONDS))
            assertEquals(1, old.size)
        }
    }

    private fun packets(name: String, limit: Int = 32): List<ByteArray> {
        val file = MediaExtractor()
        val assets = if (name == M2Recording.ASSET) context.assets else instrumentation.context.assets
        try {
            assets.openFd(name).use { file.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            file.selectTrack((0 until file.trackCount).first {
                file.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
            })
            val buf = ByteBuffer.allocate(4096)
            return buildList {
                do {
                    buf.clear()
                    val length = file.readSampleData(buf, 0)
                    if (length < 0) break
                    val wire = ByteArray(12 + length)
                    buf.position(0)
                    buf.get(wire, 12, length)
                    add(wire)
                } while (size < limit && file.advance())
            }
        } finally { file.release() }
    }

    @Test fun concurrentAacMediaAndOpusNavigationMixOnBothChannels() {
        val music = AudioStreamId(102, "media")
        val guidance = AudioStreamId(101, "default")
        val aac = M2Recording.musicFormat
        val opus = AudioStreamCodec.fromFormatBits(0x20000000, guidance.type, guidance.audioType)
        val media = packets(M2Recording.ASSET, 12)
        val cues = packets("mono.ogg")
        val samples = ByteArrayOutputStream()
        val pts = mutableListOf<Long>()
        CarPlaySource { false }.use { rx ->
            rx.play(plan, object : MediaSink {
                override fun configure(bytes: ByteArray) = Unit
                override fun frame(data: ByteArray, key: Boolean, ptsUs: Long) = Unit
                override fun audio(pcm: ByteArray, ptsUs: Long) { samples.write(pcm); pts.add(ptsUs) }
            })
            val origin = System.nanoTime() / 1000 + 300_000
            rx.startStream(music, aac, 0, origin)
            rx.startStream(guidance, opus, 0, origin)
            cues.forEachIndexed { i, cue ->
                media.getOrNull(i)?.let { rx.onAudioRtp(music, aac, it, i * 1024) }
                rx.onAudioRtp(guidance, opus, cue, i * opus.rtpClockRate / 50)
            }
            rx.finishRecording()
            val stats = rx.snapshot()
            assertTrue(stats.audioIssue, stats.audioIssue.isEmpty())
            assertEquals(stats.toString(), 0L, stats.audioDrops)
            assertEquals(12L, stats.blocks)
            assertTrue(stats.promptBlocks >= 18)
            assertEquals(1, stats.duckCount)
        }
        assertTrue(pts.zipWithNext().all { (a, b) -> b > a })
        val data = ByteBuffer.wrap(samples.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        // Sample the overlap after both decoders have started, away from the media pulse's ramps.
        fun level(hz: Int, channel: Int): Double {
            var real = 0.0
            var imag = 0.0
            for (i in 2880 until 5280) {
                val angle = i * (2 * Math.PI * hz / 48_000)
                val sample = data[2*i + channel].toDouble()
                real += sample * cos(angle)
                imag += sample * sin(angle)
            }
            return kotlin.math.hypot(real, imag) / 1200
        }
        for (side in 0..1) {
            val background = level(660, side)
            val prompt = level(900, side)
            assertTrue("media=$background, prompt=$prompt", background in 340.0..700.0 && prompt in 3000.0..4800.0)
        }
    }

    /** Restore MP4's NAL sizes after MediaExtractor has converted them into start codes. */
    private fun wireFrame(sample: ByteBuffer, size: Int): ByteArray {
        val bytes = ByteArray(size)
        sample.position(0)
        sample.get(bytes)
        val frame = ByteBuffer.wrap(bytes)
        check(frame.getInt(0) == 1)
        var start = 0
        for (i in 4..size - 4) if (frame.getInt(i) == 1) {
            frame.putInt(start, i - start - 4)
            start = i
        }
        frame.putInt(start, size - start - 4)
        return bytes
    }

    @Test fun completeRecordingThroughScreenSocketAndNineHidPresses() {
        val loopback = InetAddress.getByName("::1")
        val videoKey = ByteArray(32).apply { SecureRandom().nextBytes(this) }
        val out = Probe()
        val hid = LocalHid(plan.streamWidth, plan.streamHeight)
        val reports = CopyOnWriteArrayList<ByteArray>()
        CarPlaySource { hid.encode(it) && reports.add(checkNotNull(hid.report)) }.use { rx ->
            rx.play(plan, out)
            ScreenStream(videoKey, loopback).use { stream ->
                val port = stream.listen(currentScreenListener(110, rx) { true })
                Socket(loopback, port).use { socket ->
                    fun header(bytes: Int, op: Int, ptsUs: Long) = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(bytes).putInt(op).putLong((17L shl 32) + (ptsUs shl 32) / 1_000_000).array()
                    val output = socket.getOutputStream()
                    output.write(header(avcC.size, 1, 0) + avcC)
                    val file = MediaExtractor()
                    try {
                        context.assets.openFd(M2Recording.ASSET).use {
                            file.setDataSource(it.fileDescriptor, it.startOffset, it.length)
                        }
                        file.selectTrack((0 until file.trackCount).first {
                            file.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC
                        })
                        val sample = ByteBuffer.allocate(1024 * 1024)
                        var seq = 0L
                        do {
                            sample.clear()
                            val plain = wireFrame(sample, file.readSampleData(sample, 0))
                            val h = header(plain.size + 16, 0, file.sampleTime)
                            val wrapped = AirPlayCrypto.chachaSeal(videoKey, AirPlayCrypto.nonce64(seq++), plain, h)
                            output.write(h)
                            output.write(wrapped)
                        } while (file.advance())
                        assertEquals(215L, seq)
                    } finally { file.release() }
                    await { rx.snapshot().frames == 215L }
                    out.checkRecording(rx.snapshot())
                    for (y in listOf(180, 540, 900)) for (x in listOf(320, 960, 1600)) {
                        rx.touch(CarTouch(CarTouch.DOWN, x, y))
                        rx.touch(CarTouch(CarTouch.UP, x, y))
                    }
                    await { rx.snapshot().touches == 18 }
                    assertEquals(0, rx.snapshot().touchFailures)
                    assertEquals(18, reports.size)
                    reports.forEachIndexed { i, report ->
                        val x = 320 + (i / 2 % 3) * 640
                        val y = 180 + (i / 6) * 360
                        val expected = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                            .put(0).put((1 - i % 2).toByte()).putShort(x.toShort()).putShort(y.toShort()).put(1)
                        assertArrayEquals(expected.array(), report)
                    }
                }
            }
        }
    }

    @Test fun musicOnlyUplinkSendsTimedSilenceThenStops() {
        val key = ByteArray(32).apply { SecureRandom().nextBytes(this) }
        val id = AudioStreamId(100, "speechrecognition")
        val packets = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
        AudioStream(key, 100).use { receiver ->
            val port = receiver.listen(object : AudioStream.Listener {
                override fun onRtp(rtp: ByteArray, sample: Int) {
                    packets.add(sample to rtp.copyOfRange(12, rtp.size))
                }
            }).first
            val cfg = MicrophoneConfig(id.audioType, 48000, 1, 100, 10, InetAddress.getByName("::1"), port, key)
            CarPlaySource({}, { false }, WiredUplink(false)).use { rx ->
                assertTrue(rx.snapshot().inputRoute.contains("未请求"))
                rx.onMicrophoneStarted(id, cfg)
                await { packets.size >= 6 }
                rx.onMicrophoneStopped(id)
                Thread.sleep(100)
                val count = packets.size
                Thread.sleep(100)
                assertEquals(count, packets.size)
                assertTrue(packets.all { it.second.size == 960 && it.second.all { b -> b == 0.toByte() } })
                assertTrue(packets.zipWithNext().all { (a, b) -> b.first - a.first == 480 })
                assertTrue(rx.snapshot().inputRoute.contains("已停止"))
                val music = AudioStreamId(102, "media")
                rx.onAudioSetup(AudioStreamId(101, "default"), true)
                assertFalse(rx.snapshot().mediaSetup)
                rx.onAudioSetup(music, false)
                rx.onAudioSetup(music, true)
                rx.onAudioPacket(music, false)
                rx.onAudioPacket(music, true)
                val stats = rx.snapshot()
                assertTrue(stats.mediaSetup && stats.firstPacketMs != null)
                assertEquals(1L, stats.mediaPackets)
                assertEquals(1L, stats.rejectedPackets)
                assertEquals(0L, stats.blocks)
            }
        }
    }

    @Test fun realAudioDatagramWithEphemeralTestKey() {
        val loopback = InetAddress.getByName("::1")
        val audioKey = ByteArray(32).apply { SecureRandom().nextBytes(this) }
        val out = Probe()
        CarPlaySource { false }.use { rx ->
            rx.play(plan, out)
            val id = AudioStreamId(100, "media")
            val format = AudioFormat(AudioCodecKind.LPCM, 48_000, 2, 100)
            AudioStream(audioKey, 100).use { audio ->
                val port = audio.listen(object : AudioStream.Listener {
                    override fun onStarted(firstSample: Int) = rx.onAudioStarted(id, format, firstSample)
                    override fun onRtp(rtp: ByteArray, sample: Int) = rx.onAudioRtp(id, format, rtp, sample)
                }).first
                DatagramSocket().use { udp ->
                    val header = hex("80600001000000ff01020304")
                    val nonce = AirPlayCrypto.nonce64(0)
                    val data = hex("1234abcd80007fff")
                    val sealed = AirPlayCrypto.chachaSeal(audioKey, nonce, data, header.copyOfRange(4, 12))
                    val wire = header + sealed + nonce.copyOfRange(4, 12)
                    udp.send(DatagramPacket(wire, wire.size, loopback, port))
                    await { out.pcm.size == 1 }
                    assertArrayEquals(hex("3412cdab0080ff7f"), out.pcm.single().pcm16le)
                }
            }
        }
    }

    @Test fun oldMediaPressCannotRunAfterCarReconnectOrUsbClose() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val reports = CopyOnWriteArrayList<Int>()
        val rx = CarPlaySource({}, { true }) { index ->
            reports.add(index)
            entered.countDown()
            resume.await(3, TimeUnit.SECONDS)
            index != 3
        }
        try {
            assertFalse(rx.mediaKey(MediaKey.NEXT))
            rx.play(plan, Probe())
            assertTrue(rx.mediaKey(MediaKey.PLAY))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(rx.mediaKey(MediaKey.NEXT))
            rx.pause()
            assertFalse(rx.mediaKey(MediaKey.TOGGLE))
            rx.play(plan, Probe())
            assertTrue(rx.mediaKey(MediaKey.TOGGLE))
            assertTrue(rx.mediaKey(MediaKey.PREVIOUS))
            resume.countDown()
            val deadline = SystemClock.elapsedRealtime() + 2000
            while (rx.snapshot().mediaKeys < 2 && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10)
            assertEquals(listOf(1, 3, 5), reports.toList())
            assertEquals(2, rx.snapshot().mediaKeys)
            assertEquals(2, rx.snapshot().mediaKeyFailures)
        } finally {
            resume.countDown()
            rx.close()
        }
        assertFalse(rx.mediaKey(MediaKey.PLAY))
    }

    @Test fun musicSurvivesCarReconnectButStopsAtUsbClose() {
        val rx = CarPlaySource { true }
        val original = Probe()
        val restored = Probe()
        try {
            rx.onIap2Frame(Iap2Messages.buildRaw(0x5001) {
                group(0) { string(1, "私有测试曲目"); string(12, "测试歌手"); u8(26, 123) }
                group(1) { u8(0, 1) }
            })
            rx.play(plan, original)
            assertEquals("私有测试曲目", original.tracks.single()!!.title)
            val image = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888)
            image.eraseColor(0xff224466.toInt())
            val png = ByteArrayOutputStream()
            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, png))
            image.recycle()
            rx.onArtwork(Iap2ArtworkTransfer(123, png.toByteArray()))
            val end = SystemClock.elapsedRealtime() + 3000
            while (original.tracks.size < 2 && SystemClock.elapsedRealtime() < end) SystemClock.sleep(20)
            val bytes = requireNotNull(original.tracks.last()!!.cover)
            assertTrue(bytes.size in 1..49152)
            val thumbnail = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertTrue(thumbnail.width in 1..384)
            thumbnail.recycle()
            assertFalse(rx.snapshot().musicInfo.contains("私有测试曲目"))
            rx.pause()
            rx.onIap2Frame(Iap2Messages.buildRaw(0x5001) { group(1) { u8(0, 2); u32(1, 5030) } })
            assertTrue(original.tracks.last()!!.playing)
            rx.play(plan, restored)
            assertFalse(restored.tracks.single()!!.playing)
            assertEquals(5030L, restored.tracks.single()!!.positionMs)
            assertArrayEquals(bytes, restored.tracks.single()!!.cover)
            rx.onIap2Frame(Iap2Messages.buildRaw(0x5001) { group(0) { string(1, "") } })
            assertNull(restored.tracks.last())
        } finally { rx.close() }
        rx.onIap2Frame(Iap2Messages.buildRaw(0x5001) { group(0) { string(1, "旧会话") } })
        assertEquals(2, restored.tracks.size)
    }
}
