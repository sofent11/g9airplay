package dev.carbridge.rx

import app.ft.projection.CarTouch
import app.ft.projection.VideoPlan
import com.shilapi.xcertplay.airplay.*
import dev.carbridge.core.MediaSink
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ReceiverTest {
    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val record = hex("0142c029ffe100136742c0298d680780227e59080808083c2211a801000668ce01a835c8")
    private val config = hex("000000016742c0298d680780227e59080808083c2211a80000000168ce01a835c8")
    private val idr = hex("0000000109f000000001658844")
    private val delta = hex("000001419a38")
    private val output = object : MediaSink {
        val configured = mutableListOf<ByteArray>()
        val frames = mutableListOf<Triple<ByteArray, Boolean, Long>>()
        val sounds = LinkedBlockingQueue<ByteArray>()
        override fun configure(bytes: ByteArray) { configured.add(bytes) }
        override fun frame(data: ByteArray, key: Boolean, ptsUs: Long) { frames.add(Triple(data, key, ptsUs)) }
        override fun audio(pcm: ByteArray, ptsUs: Long) { sounds.add(pcm) }
    }
    private val touches = LinkedBlockingQueue<List<AirPlayContact>>()
    private val receiver = CarPlaySource { touches.offer(it) }
    private val plan = VideoPlan(1920, 1080, 1920, 1080, 30, 6_000_000)

    private fun configure() {
        receiver.play(plan, output)
        receiver.onVideoCodec(110, VideoCodec.H264)
        receiver.onVideoConfig(110, record)
    }

    @After fun finish() = receiver.close()

    @Test fun readsRealCroppedSps() {
        val avc = requireNotNull(Avc.parse(record))
        assertEquals(1920, avc.width)
        assertEquals(1080, avc.height)
        assertEquals(66, avc.profile)
        assertEquals(41, avc.level)
        assertArrayEquals(config, avc.annexB())
    }

    @Test fun everyTruncationAndWrongLengthFieldRejected() {
        for (size in record.indices) assertNull("size $size", Avc.parse(record.copyOf(size)))
        assertNull(Avc.parse(record.clone().apply { this[4] = 1 }))
        assertNull(Avc.parse(record.clone().apply { this[8] = 8 }))
    }

    @Test fun mainScreenOnlyOwnsBuffersAndRestartsAtIdr() {
        configure()
        receiver.onVideoCodec(111, VideoCodec.H265)
        receiver.onVideoFrame(111, idr)
        receiver.onVideoFrame(110, delta)
        assertEquals(0, output.frames.size)
        val input = idr.clone()
        receiver.onVideoFrame(110, input, 900_000_000, 1_000_000_000)
        input.fill(0)
        receiver.onVideoFrame(110, delta, 933_333_333, 1_038_000_000)
        assertArrayEquals(config, output.configured.single())
        assertArrayEquals(idr, output.frames.first().first)
        assertEquals(listOf(true, false), output.frames.map { it.second })
        assertEquals(listOf(1_000_000L, 1_033_333L), output.frames.map { it.third })
        receiver.pause()
        receiver.onVideoFrame(110, idr)
        output.configured.first().fill(0)
        receiver.play(plan, output)
        receiver.onVideoFrame(110, delta)
        receiver.onVideoFrame(110, idr, 1, 1_080_000_000)
        assertArrayEquals(config, output.configured.last())
        assertEquals(3, output.frames.size)
        assertEquals(2L, receiver.snapshot().keys)
        assertEquals(2L, receiver.snapshot().videoDrops)
    }

    @Test fun restoredDisplayAnchorsVideoWithTheRestartedAudioClock() {
        configure()
        receiver.onVideoFrame(110, idr, 17_000_000_000, 1_000_000_000)
        receiver.pause()
        receiver.play(plan, output)
        // Sender time is continuous, but the original connection had 90 ms more buffering.
        receiver.onVideoFrame(110, idr, 20_000_000_000, 3_910_000_000)
        receiver.onVideoFrame(110, delta, 20_033_333_333, 3_949_000_000)
        assertEquals(listOf(1_000_000L, 3_910_000L, 3_943_333L), output.frames.map { it.third })
        receiver.pause()
        receiver.play(plan, output)
        // The opposite delta must not date a new IDR before the new PLAY window.
        receiver.onVideoFrame(110, idr, 23_000_000_000, 7_020_000_000)
        assertEquals(7_020_000L, output.frames.last().third)
    }

    @Test fun realDiPlayListenerFiltersOldStreamAndConvertsNalLengths() {
        receiver.play(plan, output)
        var current = true
        val upstream = currentScreenListener(110, receiver) { current }
        val (codec, data) = ScreenCodec.detectConfig(hex("0000002c61766343") + record)
        upstream.onCodec(codec)
        upstream.onConfig(data)
        upstream.onFrame(ScreenCodec.lengthPrefixedToAnnexB(hex("0000000209f000000003658844")), 100, 123456)
        current = false
        upstream.onFrame(idr)
        assertArrayEquals(idr, output.frames.single().first)
        assertEquals(123L, output.frames.single().third)
    }

    @Test fun invalidFormatDoesNotReusePreviousSps() {
        configure()
        receiver.onVideoConfig(110, byteArrayOf())
        receiver.onVideoFrame(110, idr)
        receiver.onVideoCodec(110, VideoCodec.H265)
        receiver.onVideoConfig(110, record)
        receiver.onVideoFrame(110, idr)
        assertTrue(receiver.snapshot().videoIssue.contains("HEVC"))
        receiver.play(plan.copy(streamWidth = 1280), output)
        receiver.onVideoCodec(110, VideoCodec.H264)
        receiver.onVideoConfig(110, record)
        receiver.onVideoFrame(110, idr)
        assertTrue(receiver.snapshot().videoIssue.contains("1280"))
        assertTrue(output.frames.isEmpty())
    }

    @Test fun lostReferenceRequestsFreshIdr() {
        val requested = CountDownLatch(1)
        configure()
        receiver.setVideoRecoveryHandler(110) { requested.countDown() }
        receiver.onVideoFrame(110, idr)
        receiver.onVideoFrame(110, byteArrayOf(0,0,0,44,4))
        assertTrue(requested.await(1, TimeUnit.SECONDS))
        receiver.onVideoFrame(110, delta)
        assertEquals(1, output.frames.size)
        receiver.onVideoFrame(110, idr)
        assertEquals(2, output.frames.size)
    }

    @Test fun senderDiscontinuitiesAreMonotonic() {
        val clock = FrameTime()
        val times = listOf(0L, 0L, 100_000_000_000, 100_033_000_000, 2, 0, 20_000_000_000)
            .mapIndexed { index, source -> clock.micros(source, 88_000_000 + index * 1_000L) }
        assertTrue(times.zipWithNext().all { it.first < it.second })
        assertTrue(times.all { it in 88_000..122_000 })
    }

    @Test fun lpcmNetworkOrderAndSampleRollover() {
        val clock = SampleTime(48000, -240, 5)
        assertEquals(5L, clock.micros(-240, 20))
        assertEquals(10005L, clock.micros(240, 14000))
        assertNull(clock.micros(240, 15000))
        assertNull(clock.micros(100, 20000))
        assertEquals(20005L, clock.micros(720, 20100))
        assertEquals(31000L, clock.micros(480000, 31000))
        assertEquals(41000L, clock.micros(480480, 41999))
        assertArrayEquals(hex("3412feff0080ff7f"), decodeLpcm(hex("1234fffe80007fff"), 2))
        assertNull(decodeLpcm(hex("0080"), 2))
        assertNull(decodeLpcm(hex("120034"), 1))
    }

    @Test fun onlyActiveMediaCanDeliverUnchangedStereoPcm() {
        receiver.play(plan, output)
        val media = AudioStreamId(100, "media")
        val nav = AudioStreamId(101, "alert")
        val format = AudioFormat(AudioCodecKind.LPCM, 48000, 2, 100)
        receiver.onAudioStarted(media, format, -10)
        receiver.onAudioStarted(nav, format.copy(audioType = "alert"), 0)
        receiver.onAudioRtp(nav, format, ByteArray(20), 0)
        receiver.onAudioRtp(media, format, ByteArray(9), -10)
        receiver.onAudioRtp(media, format, ByteArray(12) + hex("0123ffff"), -10)
        assertArrayEquals(hex("2301ffff"), output.sounds.poll(1, TimeUnit.SECONDS))
        receiver.onAudioStopped(media)
        receiver.onAudioRtp(media, format, ByteArray(16), 0)
        assertEquals(1L, receiver.snapshot().blocks)
        assertEquals(1L, receiver.snapshot().audioDrops)
        assertTrue(output.sounds.isEmpty())
    }

    @Test fun bufferedMusicYieldsToAnOpenRealtimeStreamButNeverToARetiredOne() {
        receiver.play(plan, output)
        val stereo = AudioStreamId(100, "media")
        val format = AudioFormat(AudioCodecKind.LPCM, 48000, 2, 100)
        val music = AudioStreamId(103, "media")
        val surround = AudioFormat(AudioCodecKind.APAC, 48000, 6, 103)
        val packet = ByteArray(12) + hex("01020304")
        receiver.onAudioStarted(stereo, format, 0)
        receiver.onAudioStarted(music, surround, 0)
        receiver.onAudioRtp(stereo, format, packet, 1024)
        receiver.onAudioStopped(music)
        receiver.onAudioRtp(stereo, format, packet, 48000)
        assertArrayEquals(hex("02010403"), output.sounds.poll(1, TimeUnit.SECONDS))
        assertTrue(receiver.snapshot().audio.contains("100 · LPCM"))
        receiver.onAudioStarted(music, surround, 0)
        receiver.onAudioStopped(stereo)
        receiver.onAudioStopped(music)
        receiver.onAudioRtp(stereo, format, packet, 96000)
        receiver.finishRecording()
        assertEquals(1L, receiver.snapshot().blocks)
        assertTrue(output.sounds.isEmpty())
    }

    @Test fun compatibilityPromptAndMediaShareOneTimelineAndIgnoreCalls() {
        val media = AudioStreamId(100, "compatibility")
        val cue = AudioStreamId(101, "compatibility")
        val call = AudioStreamId(100, "telephony")
        receiver.play(plan, output)
        val origin = System.nanoTime() / 1000 + 150_000
        fun enqueue(id: AudioStreamId, value: String) {
            val format = AudioStreamCodec.fromFormatBits(0x8000, id.type, id.audioType)
            receiver.startStream(id, format, 0, origin)
            receiver.onAudioRtp(id, format, ByteArray(12) + hex(value), 0)
        }
        enqueue(media, "000a0014")
        enqueue(call, "11112222")
        enqueue(cue, "00010002")
        receiver.finishRecording()
        assertArrayEquals(hex("0b001600"), output.sounds.single())
        val stats = receiver.snapshot()
        assertEquals(1L, stats.mixedFrames)
        assertEquals(1L, stats.promptBlocks)
        assertEquals(1L, stats.blocks)
        assertTrue(stats.otherAudio.isNotEmpty())
    }

    @Test fun explicitlyMultichannelPcmIsRejectedBeforeMixingAndStereoStillPlays() {
        receiver.play(plan, output)
        val id = AudioStreamId(100, "media")
        val origin = System.nanoTime() / 1000 + 150_000
        // Synthetic decoder outputs. No guessed CarPlay format bits or live phone required.
        for (channels in listOf(6, 8, 12)) {
            val format = AudioFormat(AudioCodecKind.LPCM, 48_000, channels, id.type)
            receiver.startStream(id, format, 0, origin)
            receiver.onAudioRtp(id, format, ByteArray(12 + 2 * channels), 0)
            receiver.finishRecording()
            val stats = receiver.snapshot()
            assertTrue(stats.otherAudio.contains("$channels 声道"))
            assertEquals(0L, stats.blocks)
            assertTrue(output.sounds.isEmpty())
        }
        val stereo = AudioStreamCodec.fromFormatBits(0x8000, id.type)
        receiver.startStream(id, stereo, 0, origin)
        receiver.onAudioRtp(id, stereo, ByteArray(12) + hex("00010002"), 0)
        receiver.finishRecording()
        assertArrayEquals(hex("01000200"), output.sounds.single())
    }

    @Test fun fallbackStereoIsNotReportedAsObservedPhoneInput() {
        val music = AudioStreamId(100, "media")
        assertNull(AudioStreamCodec.fromFormatBits(0x8000L, 100).unrecognizedBits)
        assertNull(AudioStreamCodec.fromFormatBits(0x800000L, 100).unrecognizedBits)
        for (bits in listOf(0L, 0x1000000L, 0xc000L, 0xc00000L)) {
            val format = AudioStreamCodec.fromFormatBits(bits, 100)
            assertEquals(bits, format.unrecognizedBits)
            receiver.startStream(music, format, 0, 0)
            val observed = receiver.snapshot().audio
            assertTrue(observed, observed.contains("原始格式未知 (0x${bits.toString(16)})"))
            assertFalse(observed.contains("2 声道"))
        }
    }

    @Test fun sameTypeAlertDoesNotReplaceMusicOrSurviveAStop() {
        receiver.play(plan, output)
        val music = AudioStreamId(100, "media")
        val alert = AudioStreamId(100, "alert")
        val stereo = AudioStreamCodec.fromFormatBits(0x8000, 100)
        val mono = AudioStreamCodec.fromFormatBits(0x40, 100, "alert")
        val origin = System.nanoTime() / 1000 + 150_000
        receiver.startStream(music, stereo, 0, origin)
        receiver.startStream(alert, mono, 0, origin)
        receiver.onAudioRtp(alert, mono, ByteArray(12) + hex("4000"), 0)
        receiver.onAudioStopped(alert)
        receiver.onAudioRtp(alert, mono, ByteArray(12) + hex("4000"), 1)
        receiver.onAudioRtp(music, stereo, ByteArray(12) + hex("00010002"), 0)
        receiver.finishRecording()
        assertArrayEquals(hex("01000200"), output.sounds.single())
        assertEquals(0, receiver.snapshot().duckCount)
    }

    @Test fun normalizedTwoFingerIdsSurviveIndexSwapAndCancel() {
        configure()
        receiver.onVideoFrame(110, idr)
        receiver.touch(CarTouch(CarTouch.DOWN, 960, 540))
        receiver.touch(CarTouch(CarTouch.POINTER_DOWN, 960, 540, 120, 200, 1))
        receiver.touch(CarTouch(CarTouch.POINTER_UP, 960, 540, 120, 200, 0))
        receiver.touch(CarTouch(CarTouch.MOVE, 200, 300))
        receiver.touch(CarTouch(CarTouch.CANCEL, 0, 0))
        fun next() = requireNotNull(touches.poll(1, TimeUnit.SECONDS))
        assertEquals(AirPlayContact(0, .5, .5, true), next().single())
        assertEquals(listOf(0,1), next().map { it.id })
        assertEquals(listOf(false,true), next().map { it.down })
        assertEquals(1, next().single().id)
        assertEquals(emptyList<AirPlayContact>(), next())
    }

    @Test fun actualDiPlayHidReportUsesLastPositionAtRelease() {
        val hid = LocalHid(1920, 1080)
        hid.encode(listOf(AirPlayContact(9, .5, .5, true)))
        assertArrayEquals(hex("0001c0031c02010000000000"), hid.report)
        hid.encode(emptyList())
        assertArrayEquals(hex("0000c0031c02010000000000"), hid.report)
    }

    @Test fun pauseReleasesHeldFingerAndCloseStopsCallbacks() {
        configure()
        receiver.onVideoFrame(110, idr)
        receiver.touch(CarTouch(CarTouch.DOWN, 100, 500))
        receiver.pause()
        receiver.close()
        receiver.onVideoFrame(110, idr)
        assertTrue(requireNotNull(touches.poll(1, TimeUnit.SECONDS)).single().down)
        assertTrue(requireNotNull(touches.poll(1, TimeUnit.SECONDS)).isEmpty())
        assertEquals(1, output.frames.size)
    }

    @Test fun highProfileSpsWithEmulationPreventionAndSizeSwitch() {
        // libx264 1280x720 High profile avcC including optional high-profile fields
        val high = hex("01640028ffe1001a67640028acd9405005bb0110000003001000000303c0f183196001000668ebe3cb22c0fdf8f800")
        val parsed = requireNotNull(Avc.parse(high))
        assertEquals(1280, parsed.width)
        assertEquals(720, parsed.height)
        assertEquals(100, parsed.profile)
        configure()
        receiver.onVideoFrame(110, idr)
        receiver.onVideoConfig(110, high)
        receiver.onVideoFrame(110, idr)
        assertEquals(1, output.frames.size)
        receiver.play(plan.copy(streamWidth = 1280, streamHeight = 720), output)
        receiver.onVideoFrame(110, delta)
        receiver.onVideoFrame(110, idr)
        assertEquals(2, output.frames.size)
        assertTrue(receiver.snapshot().videoIssue.isEmpty())
    }

    @Test fun pauseAndRestartDoNotReusePendingAudio() {
        val id = AudioStreamId(100, "media")
        val format = AudioFormat(AudioCodecKind.LPCM, 48000, 2, 100)
        receiver.play(plan, output)
        receiver.onAudioStarted(id, format, 1)
        receiver.onAudioRtp(id, format, ByteArray(12) + hex("00100010"), 1)
        assertArrayEquals(hex("10001000"), output.sounds.poll(1, TimeUnit.SECONDS))
        receiver.pause()
        receiver.onAudioRtp(id, format, ByteArray(12) + hex("00200020"), 2)
        receiver.play(plan, output)
        receiver.onAudioRtp(id, format, ByteArray(12) + hex("00300030"), 3)
        assertArrayEquals(hex("30003000"), output.sounds.poll(1, TimeUnit.SECONDS))
        assertEquals(2, receiver.snapshot().blocks.toInt())
    }

    @Test fun stalledAudioWriteCannotBlockScreenOrCarryPcmIntoNextPlay() {
        val id = AudioStreamId(100, "media")
        val format = AudioFormat(AudioCodecKind.LPCM, 48000, 2, 100)
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = object : MediaSink by output {
            override fun audio(pcm: ByteArray, ptsUs: Long) {
                writing.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
        }
        receiver.play(plan, slow)
        receiver.onVideoCodec(110, VideoCodec.H264)
        receiver.onVideoConfig(110, record)
        receiver.onAudioStarted(id, format, 1)
        receiver.onAudioRtp(id, format, ByteArray(12) + hex("01000100"), 1)
        assertTrue(writing.await(1, TimeUnit.SECONDS))
        try {
            val replacement = java.util.concurrent.FutureTask {
                receiver.onAudioRtp(id, format, ByteArray(12) + hex("02000200"), 2)
                receiver.onVideoFrame(110, idr)
                receiver.pause()
                receiver.play(plan, output)
                receiver.onVideoFrame(110, idr)
                receiver.onAudioRtp(id, format, ByteArray(12) + hex("03000300"), 3)
            }
            Thread(replacement).start()
            replacement.get(1, TimeUnit.SECONDS)
            assertEquals(2, output.frames.size)
        } finally {
            release.countDown()
        }
        assertArrayEquals(hex("00030003"), output.sounds.poll(1, TimeUnit.SECONDS))
        receiver.finishRecording()
        assertTrue(output.sounds.isEmpty())
    }

    @Test fun monoInputIsConvertedBeforeReachingFt() {
        val id = AudioStreamId(100, "media")
        val format = AudioFormat(AudioCodecKind.LPCM, 44100, 1, 100)
        receiver.play(plan, output)
        receiver.onAudioStarted(id, format, 0)
        receiver.onAudioRtp(id, format, ByteArray(12) + hex("1234"), 0)
        receiver.finishRecording()
        assertEquals(44100, receiver.snapshot().pcmRate)
        assertEquals(1, receiver.snapshot().pcmChannels)
        assertEquals(2, receiver.snapshot().pcmChunk)
        assertTrue(receiver.snapshot().audioIssue.isEmpty())
        assertArrayEquals(hex("34123412"), output.sounds.poll(1, TimeUnit.SECONDS))
    }

    @Test fun stoppedVideoCannotBeRevivedByFramesAlone() {
        configure()
        receiver.onVideoFrame(110, idr)
        receiver.onScreenStreamActive(110, false)
        receiver.onScreenStreamActive(110, true)
        receiver.onVideoFrame(110, idr)
        assertEquals(1, output.frames.size)
        receiver.onVideoCodec(110, VideoCodec.H264)
        receiver.onVideoConfig(110, record)
        receiver.onVideoFrame(110, delta)
        receiver.onVideoFrame(110, idr)
        assertEquals(2, output.frames.size)
    }

    @Test fun slowHidWriterKeepsPressNewestMoveAndRelease() {
        val press = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val events = LinkedBlockingQueue<List<AirPlayContact>>()
        val first = AirPlayContact(3, .0, .5, true)
        TouchRoute { contacts ->
            if (press.count > 0) {
                press.countDown()
                ready.await(2, TimeUnit.SECONDS)
            }
            events.offer(contacts)
        }.use { route ->
            route.post(listOf(first), false)
            assertTrue(press.await(1, TimeUnit.SECONDS))
            repeat(100) { route.post(listOf(first.copy(x = it * .01)), true) }
            route.post(listOf(first.copy(x = .99, down = false)), false)
            ready.countDown()
            assertEquals(listOf(first), events.poll(1, TimeUnit.SECONDS))
            assertEquals(listOf(first.copy(x = .99)), events.poll(1, TimeUnit.SECONDS))
            assertEquals(false, events.poll(1, TimeUnit.SECONDS)!!.single().down)
        }
    }
}
