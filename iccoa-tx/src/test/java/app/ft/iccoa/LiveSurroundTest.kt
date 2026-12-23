package app.ft.iccoa

import dev.carbridge.core.Surround51
import dev.carbridge.core.withSound
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LiveSurroundTest {
    @Test fun liveOfferRequiresOneUnambiguousAac51AndReadyEncoder() {
        val audio = IccoaAudioNegotiation(prefer51 = true)
        val good = "wfd_audio_codecs: AAC 00000005 00"
        for (offer in listOf("", "wfd_audio_codecs: none", "wfd_audio_codecs: AC3 00000005 00",
            "wfd_audio_codecs: AAC 00000009 00", "$good, AAC 00000001 00", "$good, OTHER 03 00",
            "wfd_audio_codecs: AAC 80000005 00", "$good\r\n$good")) {
            assertTrue(audio.received(offer) { error("must not allocate encoder") })
            assertEquals(IccoaAudioPath.STEREO, audio.path!!.selection)
        }
        assertTrue(audio.received(good) { false })
        assertFalse(audio.path!!.surround)
        assertTrue(audio.received(good) { true })
        assertTrue(audio.path!!.surround)
        assertEquals("AAC 00000004 00", audio.path!!.selection)
        assertTrue(audio.response(406))
        assertFalse(audio.response(406))
        assertEquals(406, audio.path!!.status)
    }

    @Test fun liveM4NegotiatesOrRetriesStereoBeforePlay() {
        for (reject in listOf(true, false)) rtspTestListener().use { server ->
            Socket("127.0.0.1", server.localPort).use { car ->
                car.soTimeout = 3000
                val input = DataInputStream(car.getInputStream())
                fun read() = IccoaRtsp.read(input)
                fun send(text: String) = car.getOutputStream().write(text.toByteArray())
                fun reply(msg: IccoaRtsp.Message, status: Int = 200, body: String = "") =
                    send("RTSP/1.0 $status Reply\r\nCSeq: ${msg.headers["cseq"]}\r\nContent-Length: ${body.length}\r\n\r\n$body")
                val audio = IccoaAudioNegotiation(prefer51 = true)
                val played = CompletableFuture<Boolean>()
                val rtsp = IccoaRtsp(server.accept(), { played.complete(true) }, {}, {},
                    { _, _ -> played.complete(false) }, audio) { true }
                val worker = Thread { rtsp.run() }.apply { start() }
                try {
                    reply(read())
                    send("OPTIONS * RTSP/1.0\r\nCSeq: 40\r\n\r\n")
                    assertTrue(read().first.contains("200"))
                    reply(read(), body = "wfd_audio_codecs: AAC 0000000F 00\r\n")
                    val first = read()
                    assertTrue(first.body.contains("AAC 00000004 00"))
                    if (reject) {
                        reply(first, 406)
                        val retry = read()
                        assertNotEquals(first.headers["cseq"], retry.headers["cseq"])
                        assertTrue(retry.body.contains(IccoaAudioPath.STEREO))
                        reply(retry)
                    } else reply(first, body = "wfd_audio_codecs: AAC 00000001 00\r\nunknown: ignored\r\n")
                    val setup = read()
                    assertTrue(setup.body.contains("wfd_trigger_method: SETUP"))
                    reply(setup)
                    for (method in listOf("SETUP", "PLAY")) {
                        send("$method * RTSP/1.0\r\nCSeq: 42\r\n\r\n")
                        assertTrue(read().first.contains("200"))
                    }
                    assertTrue(played.get(3, TimeUnit.SECONDS))
                    val path = requireNotNull(audio.path)
                    assertEquals(!reject, path.surround)
                    assertEquals(if (reject) null else IccoaAudioPath.STEREO, path.m4ReplyAudio)
                    assertEquals("AAC 0000000F 00", path.declaredModes)
                    assertEquals(reject, path.stereoReason.contains("406"))
                    assertTrue(path.playReceived)
                    val setting = "WFD_AUDIO_CODECS: AAC 00000001 00\r\nwfd_route: primary\r\nunknown: ignored\r\n"
                    send("SET_PARAMETER * RTSP/1.0\r\nCSeq: 43\r\nContent-Length: ${setting.length}\r\n\r\n$setting")
                    assertTrue(read().first.contains("200"))
                    assertEquals(path.copy(sinkAudioSettings = setOf("wfd_audio_codecs", "wfd_route")), audio.path)
                } finally { rtsp.close(); worker.join(3000) }
            }
        }
    }

    @Test fun m4ObservationDoesNotExposeRawDataOrOverrideAacSelection() {
        val audio = IccoaAudioNegotiation(prefer51 = true)
        val codec = "wfd_audio_codecs: AAC 00000004 00"
        for ((body, expected) in listOf(
            "" to null, "wfd_display_edid: private" to null, "wfd_audio_codecs: none" to "NONE",
            "wfd_audio_codecs: private" to "PARTIAL", "$codec\r\n$codec" to "PARTIAL",
            "$codec\r\nwfd_display_edid: private" to "AAC 00000004 00"
        )) {
            assertTrue(audio.received(codec) { true })
            assertFalse(audio.response(200, body))
            val path = requireNotNull(audio.path)
            assertEquals(expected, path.m4ReplyAudio)
            assertEquals("AAC 00000004 00", path.selection)
            assertFalse(path.toString().contains("private"))
        }
    }

    @Test fun adtsAndClockUseSixChannelsWithoutChangingSampleRate() {
        val sink = ByteArrayOutputStream()
        IccoaTsMuxer(sink, surround = true).audio(byteArrayOf(1, 2, 3), 0)
        val adts = sink.toByteArray().takeLast(10)
        assertEquals(0x4d, adts[2].toInt())
        assertEquals(6, (adts[2].toInt() and 1) * 4 + ((adts[3].toInt() and 255) shr 6))
        val q = IccoaPcmQueue(12)
        q.offer(ByteArray(3000 * 12), 1_000_000, 1)
        val clock = IccoaPcmClock(12)
        val a = q.poll()!!
        val b = q.poll()!!
        assertEquals(2048*12, a.size)
        assertEquals(1_000_000L, clock.take(a.size, a.atUs))
        assertEquals(1_042_666L, clock.take(b.size, 1_000_000))
        assertEquals(1_042_666L, b.atUs)
        assertEquals(952*12, b.size)
    }

    @Test fun muteAndStereoFallbackPreserveLayoutAndSampleCount() {
        val leftRight = byteArrayOf(5, 1, 6, 2)
        val front = Surround51.frontOnly(leftRight)
        assertArrayEquals(byteArrayOf(0,0,5,1,6,2,0,0,0,0,0,0), front)
        val center = byteArrayOf(0,32,0,0,0,0,0,0,0,0,0,0)
        val stereo = Surround51.downmix(center)
        assertEquals(4, stereo.size)
        assertTrue(stereo[1] > 0)
        assertEquals(stereo[1], stereo[3])
        val received = mutableListOf<ByteArray>()
        IccoaMediaFeed(IccoaStreamQueue(), { data, _, _ -> received.add(data) }, {}, true).use {
            it.configure(byteArrayOf(1))
            it.frame(byteArrayOf(1), true, System.nanoTime()/1000 + 100)
            it.audio(leftRight, 1)
            it.withSound { false }.audio51(center, 2)
        }
        assertArrayEquals(front, received.first())
        assertArrayEquals(ByteArray(12), received.last())
    }
}
