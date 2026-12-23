package app.ft.iccoa

import dev.carbridge.core.AacFraming
import dev.carbridge.core.SpeakerTest
import dev.carbridge.core.SpeakerTrial
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class IccoaMediaTest {
    private fun rtp(bytes: ByteArray): List<ByteArray> {
        val stream = DataInputStream(ByteArrayInputStream(bytes))
        val result = mutableListOf<ByteArray>()
        while (stream.available() > 0) {
            val length = stream.readUnsignedShort()
            assertTrue(length in 200..1328)
            result += ByteArray(length).also(stream::readFully)
        }
        return result
    }

    private fun timestamp(pes: ByteArray) =
        ((pes[9].toLong() and 14) shl 29) or ((pes[10].toLong() and 255) shl 22) or
            ((pes[11].toLong() and 254) shl 14) or ((pes[12].toLong() and 255) shl 7) or ((pes[13].toLong() and 254) ushr 1)

    @Test fun audioTimingMeasuresWrittenPacketsAcrossTimestampWrapAndRestartsWithEachSource() {
        val output = ByteArrayOutputStream()
        val muxer = IccoaTsMuxer(output, surround = true)
        val wrapUs = (1L shl 33) * 1000 / 90
        muxer.audio(byteArrayOf(1), wrapUs - 50_000)
        assertNull(muxer.audioTiming)
        muxer.video(byteArrayOf(0x65), true, wrapUs + 20_000)
        muxer.audio(ByteArray(1024), wrapUs - 80_000, epoch = 1)
        assertEquals(AudioPacketTiming(1, 1, -9000, -9000, 1031), muxer.audioTiming)
        muxer.audio(ByteArray(512), wrapUs + 20_000, epoch = 1)
        assertEquals(AudioPacketTiming(2, 1, -9000, 0, 1031), muxer.audioTiming)
        muxer.video(byteArrayOf(0x61), false, wrapUs + 40_000)
        muxer.audio(ByteArray(512), wrapUs + 60_000, epoch = 2)
        assertEquals(AudioPacketTiming(1, 0, 1800, 1800, 519), muxer.audioTiming)
    }

    @Test fun preframedAudioCountsItsHeaderOnceAndFailedWritesDoNotChangeTiming() {
        val output = object : ByteArrayOutputStream() {
            var fail = false
            override fun flush() { if (fail) throw java.io.IOException("closed") }
        }
        val muxer = IccoaTsMuxer(output, SpeakerTrial(SpeakerTest.AAC_51))
        fun frame(size: Int) = ByteArray(size).apply { this[0] = -1; this[1] = -15 }
        muxer.video(byteArrayOf(0x65), true, 100_000)
        muxer.audio(frame(501), 110_000)
        output.fail = true
        assertThrows(java.io.IOException::class.java) { muxer.audio(frame(800), 90_000) }
        assertEquals(AudioPacketTiming(1, 0, 900, 900, 501), muxer.audioTiming)
    }

    @Test fun framingChangesOnlyTheSelectedHeaderFieldsEvenAtTsBoundaries() {
        val expected = mapOf(AacFraming.ORIGINAL to (0xf1 to 5), AacFraming.PADDED to (0xf1 to 7),
            AacFraming.MPEG2_ID to (0xf9 to 5), AacFraming.BOTH to (0xf9 to 7))
        for ((option, values) in expected) {
            val (marker, length) = values
            for (size in listOf(7, 168, 169, 170, 171, 1007, 1850)) {
                val output = ByteArrayOutputStream()
                val muxer = IccoaTsMuxer(output, SpeakerTrial(SpeakerTest.AAC_71, option))
                for (sourceId in listOf(0xf1, 0xf9)) {
                    val bytes = ByteArray(size) { (it * 17).toByte() }
                    bytes[0] = -1
                    bytes[1] = sourceId.toByte()
                    val original = bytes.copyOf()
                    output.reset()
                    muxer.audio(bytes, 2_000_000)
                    val pes = pesFor(output.toByteArray(), 257)
                    assertEquals(0xc0, pes[3].toInt() and 255)
                    assertEquals(pes.size - 6, ByteBuffer.wrap(pes).getShort(4).toInt())
                    assertEquals(length, pes[8].toInt())
                    assertEquals(180000L, timestamp(pes))
                    assertArrayEquals(ByteArray(length - 5) { -1 }, pes.copyOfRange(14, 9 + length))
                    assertArrayEquals(original, bytes)
                    original[1] = marker.toByte()
                    assertArrayEquals(original, pes.copyOfRange(9 + length, pes.size))
                }
                output.reset()
                muxer.video(byteArrayOf(0x65), true, 2_100_000)
                assertEquals(5, pesFor(output.toByteArray(), 256)[8].toInt())
            }
        }
    }

    @Test fun omittingMethod8DoesNotChangeTheProgramTablesOrMedia() {
        fun stream(trial: SpeakerTrial): List<List<Byte>> {
            val output = ByteArrayOutputStream()
            val muxer = IccoaTsMuxer(output, trial)
            muxer.video(byteArrayOf(0x65), true, 100_000)
            for ((index, size) in listOf(41, 579, 715).withIndex()) {
                val frame = ByteArray(size) { (it * 17).toByte() }
                frame[0] = -1
                frame[1] = -15
                frame[2] = (0x4c or (trial.test.adtsConfiguration ushr 2)).toByte()
                frame[3] = (trial.test.adtsConfiguration shl 6).toByte()
                muxer.audio(frame, 120_000L + index * 21_333)
            }
            // Sequence number and SSRC are random per connection. Compare the full TS payloads.
            return rtp(output.toByteArray()).map { it.drop(12) }
        }
        for (mode in listOf(SpeakerTest.AAC_20, SpeakerTest.AAC_51)) {
            val a = SpeakerTrial(mode)
            val regular = stream(a)
            assertTrue(regular.isNotEmpty())
            assertEquals(regular, stream(a.copy(wfdOnly = true)))
        }
    }

    @Test fun comparisonNeverChangesAc3OrLiveAudio() {
        assertThrows(IllegalArgumentException::class.java) { SpeakerTrial(SpeakerTest.AC3_40, AacFraming.PADDED) }
        val output = ByteArrayOutputStream()
        val trial = SpeakerTrial(SpeakerTest.AAC_20, AacFraming.BOTH)
        assertThrows(IllegalArgumentException::class.java) { IccoaTsMuxer(output, trial, surround = true) }
        IccoaTsMuxer(output, SpeakerTrial(SpeakerTest.AC3_51)).audio(byteArrayOf(11, 119), 0)
        val ac3 = pesFor(output.toByteArray(), 257)
        assertEquals(0xbd, ac3[3].toInt() and 255)
        assertEquals(7, ac3[8].toInt())
        assertArrayEquals(byteArrayOf(-1, -1, 11, 119), ac3.copyOfRange(14, ac3.size))
        for (surround in listOf(true, false)) {
            output.reset()
            IccoaTsMuxer(output, surround = surround).audio(byteArrayOf(0x60), 0)
            val live = pesFor(output.toByteArray(), 257)
            assertEquals(5, live[8].toInt())
            assertEquals(0xf1, live[15].toInt() and 255)
            assertEquals(if (surround) 0x4d else 0x4c, live[16].toInt())
        }
    }

    @Test fun videoClockSurvivesSourceChangesRoundingAndWrap() {
        val output = ByteArrayOutputStream()
        val muxer = IccoaTsMuxer(output)
        fun video(us: Long): Long {
            output.reset()
            muxer.video(byteArrayOf(0, 0, 0, 1, 0x65), true, us)
            val bytes = output.toByteArray()
            val clock = timestamp(pesFor(bytes, 256))
            assertEquals(clock.toInt(), ByteBuffer.wrap(rtp(bytes).first()).getInt(4))
            return clock
        }
        assertEquals(90_000L, video(1_000_000))
        muxer.audio(byteArrayOf(1), 1_100_000)
        // A live Surface may start a few ms behind the last scheduled replay frame.
        assertEquals(90_001L, video(994_822))
        assertEquals(93_000L, video(1_033_334))
        assertEquals(93_001L, video(1_033_335))
        val wrapUs = ((1L shl 33) * 1000 + 89) / 90
        assertEquals((1L shl 33) - 1, video(wrapUs - 1))
        assertEquals(0L, video(wrapUs))
        assertEquals(90L, video(wrapUs + 1000))
    }

    @Test fun transportPreservesNalDataAndPresentationClock() {
        val output = ByteArrayOutputStream()
        val muxer = IccoaTsMuxer(output)
        val config = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1f, 0, 0, 0, 1, 0x68, 0x12)
        val nal = ByteArray(2300) { (it * 13).toByte() }.apply { this[0] = 0x65 }
        muxer.configure(config)
        muxer.video(ByteBuffer.allocate(nal.size + 4).putInt(nal.size).put(nal).array(), true, 1_234_000)
        val packets = rtp(output.toByteArray())
        assertTrue(packets.size >= 2)
        val sequence = ByteBuffer.wrap(packets.first()).getShort(2).toInt() and 65535
        val video = ByteArrayOutputStream()
        val counters = mutableMapOf<Int, Int>()
        packets.forEachIndexed { index, packet ->
            assertEquals(0x80, packet[0].toInt() and 255)
            assertEquals(33, packet[1].toInt() and 127)
            assertEquals(index == packets.lastIndex, packet[1].toInt() and 128 != 0)
            assertEquals((sequence + index) and 65535, ByteBuffer.wrap(packet).getShort(2).toInt() and 65535)
            assertEquals(111060, ByteBuffer.wrap(packet).getInt(4))
            assertEquals(0, (packet.size - 12) % 188)
            (12 until packet.size step 188).forEach { at ->
                val ts = packet.copyOfRange(at, at + 188)
                assertEquals(0x47, ts[0].toInt())
                val pid = ((ts[1].toInt() and 31) shl 8) or (ts[2].toInt() and 255)
                val counter = ts[3].toInt() and 15
                counters[pid]?.let { assertEquals((it + 1) and 15, counter) }
                counters[pid] = counter
                val payload = 4 + if (ts[3].toInt() and 32 != 0) 1 + (ts[4].toInt() and 255) else 0
                if (pid == 256) video.write(ts, payload, 188 - payload)
                if (pid == 0 || pid == 4096) {
                    val start = payload + 1 + (ts[payload].toInt() and 255)
                    val length = ((ts[start + 1].toInt() and 15) shl 8) or (ts[start + 2].toInt() and 255)
                    // ISO 13818 CRC has zero remainder when the transmitted CRC is included.
                    assertEquals(0, crc(ts.copyOfRange(start, start + length + 3)))
                }
            }
        }
        val pes = video.toByteArray()
        assertArrayEquals(byteArrayOf(0, 0, 1, 0xe0.toByte()), pes.copyOfRange(0, 4))
        assertEquals(111060L, timestamp(pes))
        assertArrayEquals(config + byteArrayOf(0, 0, 0, 1) + nal, pes.copyOfRange(14, pes.size))
    }

    @Test fun streamedPacketsPreserveLargeFramesAndExactSevenPacketBoundary() {
        // 898 bytes + PES header = five video TS packets, plus PAT/PMT = seven.
        for (size in listOf(898, 899, 1_000_000)) {
            val output = ByteArrayOutputStream()
            val muxer = IccoaTsMuxer(output)
            val nal = ByteArray(size) { (it * 13).toByte() }.apply {
                this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1; this[4] = 0x65
            }
            muxer.video(nal, true, 1_000_000)
            val packets = rtp(output.toByteArray())
            if (size == 898) assertEquals(1, packets.size)
            if (size == 899) assertEquals(2, packets.size)
            val video = ByteArrayOutputStream()
            packets.forEachIndexed { index, packet ->
                assertEquals(index == packets.lastIndex, packet[1].toInt() and 128 != 0)
                for (at in 12 until packet.size step 188) {
                    val pid = ((packet[at + 1].toInt() and 31) shl 8) or (packet[at + 2].toInt() and 255)
                    if (pid == 256) {
                        val adaptation = if (packet[at + 3].toInt() and 32 != 0) 1 + (packet[at + 4].toInt() and 255) else 0
                        video.write(packet, at + 4 + adaptation, 184 - adaptation)
                    }
                }
            }
            assertArrayEquals(nal, video.toByteArray().drop(14).toByteArray())
            // Reusing the buffers for another access unit must not send old TS bytes.
            output.reset()
            muxer.audio(byteArrayOf(1, 2, 3), 1_020_000)
            muxer.video(byteArrayOf(0, 0, 0, 1, 0x61, 42), false, 1_033_333)
            val next = rtp(output.toByteArray())
            assertEquals(2, next.size)
            assertTrue(next.all { it.size == 200 && it[1].toInt() and 128 != 0 })
        }
    }

    private fun pesFor(bytes: ByteArray, pid: Int): ByteArray {
        val result = ByteArrayOutputStream()
        rtp(bytes).forEach { packet ->
            for (at in 12 until packet.size step 188) {
                val current = ((packet[at + 1].toInt() and 31) shl 8) or (packet[at + 2].toInt() and 255)
                if (current == pid) {
                    val adaptation = if (packet[at + 3].toInt() and 32 != 0)
                        1 + (packet[at + 4].toInt() and 255) else 0
                    result.write(packet, at + 4 + adaptation, 184 - adaptation)
                }
            }
        }
        return result.toByteArray()
    }

    @Test fun configPrefixCrossesTsBoundariesWithoutChangingPesPayload() {
        for (size in listOf(5, 161, 162, 163, 345, 346, 347, 700)) {
            val output = ByteArrayOutputStream()
            val muxer = IccoaTsMuxer(output)
            val config = byteArrayOf(0, 0, 0, 1, 0x67) + ByteArray(size - 5) { 42 }
            val frame = byteArrayOf(0, 0, 1, 0x65) + ByteArray(1200) { 73 }
            muxer.configure(config)
            muxer.video(frame, true, 0)
            val pes = pesFor(output.toByteArray(), 256)
            assertEquals(config.size + frame.size + 8,
                ((pes[4].toInt() and 255) shl 8) or (pes[5].toInt() and 255))
            assertArrayEquals(config + frame, pes.copyOfRange(14, pes.size))
        }
    }

    @Test fun spsAfterLongSeiIsNotDuplicatedAndLargePesLengthRemainsUnbounded() {
        val output = ByteArrayOutputStream()
        val muxer = IccoaTsMuxer(output)
        val config = byteArrayOf(0, 0, 0, 1, 0x67, 42, 0, 0, 1, 0x68, 43)
        val frame = byteArrayOf(0, 0, 1, 6) + ByteArray(600) { 55 } +
            config + byteArrayOf(0, 0, 1, 0x65) + ByteArray(70_000) { 42 }
        muxer.configure(config)
        muxer.video(frame, true, 0)
        val pes = pesFor(output.toByteArray(), 256)
        assertEquals(0, pes[4].toInt())
        assertEquals(0, pes[5].toInt())
        assertArrayEquals(frame, pes.copyOfRange(14, pes.size))
    }

    @Test fun bufferedOutputFlushesEveryFrameAndReusableAdtsHandlesSizeChanges() {
        val output = ByteArrayOutputStream()
        val muxer = IccoaTsMuxer(java.io.BufferedOutputStream(output, 65536))
        for (size in listOf(8184, 1, 162, 163, 164)) {
            output.reset()
            val audio = ByteArray(size) { (it * 11).toByte() }
            muxer.audio(audio, 1_000_000)
            val pes = pesFor(output.toByteArray(), 257)
            assertEquals(size + 21, pes.size)
            assertEquals(size + 15, ((pes[4].toInt() and 255) shl 8) or (pes[5].toInt() and 255))
            val length = ((pes[17].toInt() and 3) shl 11) or
                ((pes[18].toInt() and 255) shl 3) or ((pes[19].toInt() ushr 5) and 7)
            assertEquals(size + 7, length)
            assertArrayEquals(audio, pes.copyOfRange(21, pes.size))
        }
    }

    @Test fun annexBHandlesLengthPrefixedAndBareNals() {
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 1, 0, 0, 0, 1, 0x61),
            IccoaTsMuxer.annexB(byteArrayOf(0, 0, 0, 2, 0x65, 1, 0, 0, 0, 1, 0x61)))
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65), IccoaTsMuxer.annexB(byteArrayOf(0x65)))
    }

    @Test fun aacIsFramedAsStereo48KhzAdtsWithPresentationTimestamp() {
        val output = ByteArrayOutputStream()
        val aac = ByteArray(400) { (it * 7).toByte() }
        IccoaTsMuxer(output).audio(aac, 2_000_000)
        val pesBytes = ByteArrayOutputStream()
        rtp(output.toByteArray()).forEach { packet ->
            assertEquals(180000, ByteBuffer.wrap(packet).getInt(4))
            for (at in 12 until packet.size step 188) {
                val ts = packet.copyOfRange(at, at + 188)
                assertEquals(257, ((ts[1].toInt() and 31) shl 8) or (ts[2].toInt() and 255))
                val payload = 4 + if (ts[3].toInt() and 32 != 0) 1 + (ts[4].toInt() and 255) else 0
                pesBytes.write(ts, payload, 188 - payload)
            }
        }
        val pes = pesBytes.toByteArray()
        assertEquals(0xc0, pes[3].toInt() and 255)
        assertEquals(180000L, timestamp(pes))
        val adts = pes.copyOfRange(14, 21)
        assertEquals(0xff, adts[0].toInt() and 255)
        assertEquals(1, (adts[2].toInt() ushr 6) and 3) // AAC-LC object type minus one
        assertEquals(3, (adts[2].toInt() ushr 2) and 15) // 48 kHz
        assertEquals(2, ((adts[2].toInt() and 1) shl 2) or ((adts[3].toInt() ushr 6) and 3))
        assertEquals(aac.size + 7, ((adts[3].toInt() and 3) shl 11) or
            ((adts[4].toInt() and 255) shl 3) or ((adts[5].toInt() ushr 5) and 7))
        assertArrayEquals(aac, pes.copyOfRange(21, pes.size))
    }

    @Test fun rtspRejectsOversizedAndConflictingMessages() {
        listOf("RTSP/1.0 200 OK\r\nContent-Length: 65537\r\n\r\n",
            "RTSP/1.0 200 OK\r\nCSeq: 1\r\ncseq: 2\r\n\r\n").forEach { text ->
            assertThrows(IllegalArgumentException::class.java) {
                IccoaRtsp.read(DataInputStream(ByteArrayInputStream(text.toByteArray())))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            IccoaRtsp.capabilities(IccoaVideoConfig("127.0.0.1"), "display=99999:720;dpi=200;fps=30")
        }
    }

    @Test fun rtspCombinesRepeatedListHeadersInWireOrder() {
        val input = "RTSP/1.0 200 OK\r\nCSeq: 7\r\nPublic: SETUP, PLAY\r\npublic: PAUSE\r\n" +
            "Require: org.wfa.wfd1.0\r\nrequire: another.extension\r\n\r\n"
        val message = IccoaRtsp.read(DataInputStream(ByteArrayInputStream(input.toByteArray())))
        assertEquals("SETUP, PLAY, PAUSE", message.headers["public"])
        assertEquals("org.wfa.wfd1.0, another.extension", message.headers["require"])
    }

    @Test fun rtspIdenticalSingletonsPreserveBodyAndFollowingMessage() {
        val input = "RTSP/1.0 200 OK\r\nCSeq: 7\r\ncseq: 7\r\nContent-Length: 4\r\ncontent-length: 4\r\n\r\nbody" +
            "GET_PARAMETER * RTSP/1.0\r\nCSeq: 8\r\n\r\n"
        val stream = DataInputStream(ByteArrayInputStream(input.toByteArray()))
        val first = IccoaRtsp.read(stream)
        assertEquals("7", first.headers["cseq"])
        assertEquals("body", first.body)
        val second = IccoaRtsp.read(stream)
        assertEquals("GET_PARAMETER * RTSP/1.0", second.first)
        assertEquals("8", second.headers["cseq"])
        assertEquals(0, stream.available())
    }

    @Test fun rtspRejectsConflictingSingletonsAndRetainsHeaderLimits() {
        listOf("CSeq: 1\r\nCSeq: 2", "Content-Length: 4\r\nContent-Length: 5",
            "Session: 1\r\nSession: 2", "Transport: RTP/AVP/TCP;port=1\r\nTransport: RTP/AVP/TCP;port=2",
            (1..65).joinToString("\r\n") { "Public: PLAY" }).forEach { headers ->
            val input = "RTSP/1.0 200 OK\r\n$headers\r\n\r\n"
            assertThrows(IllegalArgumentException::class.java) {
                IccoaRtsp.read(DataInputStream(ByteArrayInputStream(input.toByteArray())))
            }
        }
    }

    @Test fun rtspMalformedMessageStopsWhileSocketEofAllowsRecovery() {
        for (malformed in listOf(false, true)) {
            val listener = rtspTestListener()
            val car = Socket("127.0.0.1", listener.localPort).apply { soTimeout = 3000 }
            val phone = listener.accept(); listener.close()
            val cause = CompletableFuture<IccoaCloseReason>()
            val rtsp = IccoaRtsp(phone, {}, {}, {}, { _, reason -> cause.complete(reason) })
            val worker = Thread { rtsp.run() }.apply { start() }
            try {
                IccoaRtsp.read(DataInputStream(car.getInputStream()))
                if (malformed) {
                    car.getOutputStream().write("OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nCSeq: 2\r\n\r\n".toByteArray())
                } else car.shutdownOutput()
                assertEquals(if (malformed) IccoaCloseReason.FAILED else IccoaCloseReason.TRANSPORT_FAILURE,
                    cause.get(3, TimeUnit.SECONDS))
                worker.join(3000)
                assertFalse(worker.isAlive)
            } finally { rtsp.close(); car.close(); worker.join(3000) }
        }
    }

    @Test fun fakeCarCompletesWfdNegotiationAndClosesOnce() {
        val listener = rtspTestListener()
        val car = Socket("127.0.0.1", listener.localPort).apply { soTimeout = 3000 }
        val phone = listener.accept(); listener.close()
        val played = CompletableFuture<IccoaVideoConfig>()
        var closes = 0
        val reason = CompletableFuture<IccoaCloseReason>()
        val rtsp = IccoaRtsp(phone, { played.complete(it) }, {}, {}, { _, cause ->
            reason.complete(cause)
            closes++
        })
        val worker = Thread { rtsp.run() }.apply { start() }
        try {
            val input = DataInputStream(car.getInputStream())
            fun read() = IccoaRtsp.read(input)
            fun send(text: String) { car.getOutputStream().write(text.toByteArray()); car.getOutputStream().flush() }
            fun reply(message: IccoaRtsp.Message, body: String = "") = send("RTSP/1.0 200 OK\r\nCSeq: ${message.headers["cseq"]}\r\nContent-Length: ${body.toByteArray().size}\r\n\r\n$body")
            reply(read()) // source OPTIONS
            send("OPTIONS * RTSP/1.0\r\nCSeq: 20\r\n\r\n")
            assertTrue(read().first.startsWith("RTSP/1.0 200"))
            val get = read(); assertTrue(get.first.startsWith("GET_PARAMETER"))
            reply(get, "wfd_car_display_mode: display=1920:720;dpi=200;fps=30\r\nwfd_client_rtp_ports: RTP/AVP/TCP;unicast 23456 0 mode=play\r\n")
            val settings = read()
            assertTrue(settings.body.contains("uibc_encrypted=true"))
            assertTrue(settings.body.contains("wfd_audio_codecs: AAC 00000001 00"))
            reply(settings); reply(read()) // trigger SETUP
            send("SETUP rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 21\r\nTransport: RTP/AVP/TCP;unicast;client_port=23456\r\n\r\n")
            assertTrue(read().headers["session"]!!.startsWith("1"))
            send("PLAY rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 22\r\nSession: 1\r\n\r\n")
            read()
            assertEquals(IccoaVideoConfig("127.0.0.1", 1920, 720, 30, 23456), played.get(3, TimeUnit.SECONDS))
            checkOptionalPlaybackRequests(rtsp, input, car)
            send("TEARDOWN rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 23\r\n\r\n")
            read(); worker.join(3000)
            assertFalse(worker.isAlive)
            assertEquals(IccoaCloseReason.CAR_ENDED, reason.get(1, TimeUnit.SECONDS))
            assertEquals(1, closes)
        } finally { rtsp.close(); car.close(); worker.join(3000) }
    }

    private fun checkOptionalPlaybackRequests(rtsp: IccoaRtsp, input: DataInputStream, car: Socket) {
        val replies = java.util.concurrent.LinkedBlockingQueue<PlaybackSample>()
        fun query(): String {
            rtsp.queryPlayback { replies.add(it) }
            val message = IccoaRtsp.read(input)
            assertEquals("GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0", message.first)
            assertEquals("1", message.headers["session"])
            assertEquals("text/parameters", message.headers["content-type"])
            assertEquals("wfd2_audio_playback_status\r\n", message.body)
            return requireNotNull(message.headers["cseq"])
        }
        fun send(text: String) = car.getOutputStream().write(text.toByteArray())
        fun reply(sequence: String, status: Int, body: String = "") =
            send("RTSP/1.0 $status Reply\r\nCSeq: $sequence\r\nContent-Length: ${body.length}\r\n\r\n$body")
        fun take() = checkNotNull(replies.poll(3, TimeUnit.SECONDS))

        reply(query(), 451)
        assertEquals(PlaybackSample(PlaybackResult.REJECTED, 451), take())
        reply(query(), 200)
        assertEquals(PlaybackResult.MISSING, take().result)
        val late = query()
        assertEquals(PlaybackResult.TIMEOUT, take().result)
        val current = query()
        reply(late, 200, "wfd2_audio_playback_status: 0100 0000000000\r\n")
        // The car can send its own GET_PARAMETER while our optional request is in flight.
        send("GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 98\r\nSession: 1\r\n\r\n")
        val ok = IccoaRtsp.read(input)
        assertEquals("98", ok.headers["cseq"])
        assertEquals("RTSP/1.0 200 OK", ok.first)
        reply(current, 200, "wfd2_audio_playback_status: 0025 00015F9000\r\n")
        val sample = take()
        assertEquals(25, sample.bufferMs)
        assertEquals(180000L, sample.pts90k)
        assertTrue(replies.isEmpty())
    }

    @Test fun fragmentedInputKeepsObjectBoundariesInsideStrings() {
        val values = mutableListOf<Int>()
        val parser = IccoaInputJson { values += it.getInt("type") }
        parser.accept("{\"type\":1,\"text\":\"}\\\"{\"".toByteArray())
        parser.accept("}{\"type\":2}".toByteArray())
        assertEquals(listOf(1, 2), values)
        assertThrows(IllegalArgumentException::class.java) { parser.accept(ByteArray(65537) { 32 }) }
    }

    private fun crc(bytes: ByteArray): Int {
        var value = -1
        bytes.forEach { byte ->
            value = value xor ((byte.toInt() and 255) shl 24)
            repeat(8) { value = if (value and Int.MIN_VALUE != 0) (value shl 1) xor 0x04c11db7 else value shl 1 }
        }
        return value
    }
}
