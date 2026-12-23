package app.ft.iccoa

import dev.carbridge.core.SpeakerTest
import dev.carbridge.core.SpeakerTrial
import dev.carbridge.core.AacFraming
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** All RTSP fixtures connect locally. Bound the accept as well as the socket reads. */
internal fun rtspTestListener() = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 3_000 }

class IccoaAudioPathTest {
    @Test fun parseReturnsOnlyKnownCodecMasks() {
        val offer = IccoaAudioPath.parse(
            "WFD_Audio_Codecs: aac   0000000f 0A, AC3 00000005 00, LPCM 00000003 01\r\n" +
                "wfd_display_edid: SENSITIVE\r\nignored: SENSITIVE\r\n")
        assertEquals(IccoaAudioPath.Declaration.PRESENT, offer.declaration)
        assertEquals(listOf(2, 4, 6, 8), offer.codecs.first().channels)
        assertEquals(listOf(2, 6), offer.codecs[1].channels)
        assertEquals(listOf(2), offer.codecs[2].channels)
        assertEquals("AAC 0000000F 0A", offer.codecs.first().modes)
        assertEquals("AAC 00000001 00", offer.selection)
        assertFalse(offer.toString().contains("SENSITIVE"))
        assertTrue(SpeakerTest.AAC_71 in offer.availableTests)
        assertFalse(SpeakerTest.AC3_40 in offer.availableTests)
    }

    @Test fun badMissingOrConflictingModesNeverAuthorizeTests() {
        for (response in listOf("wfd2_audio_codecs: AAC 0000000f 00", "wfd_audio_codecs: none",
            "wfd_audio_codecs: AAC 80000000 00", "wfd_audio_codecs: AAC 00000004 00 secret",
            "wfd_audio_codecs: AAC 00000008 00\r\nwfd_audio_codecs: AAC 00000001 00",
            "wfd_audio_codecs: AAC 00000000 00, LPCM 00000002 00, EAC3 0000000f 00")) {
            val parsed = IccoaAudioPath.parse(response, SpeakerTrial(SpeakerTest.AAC_71))
            assertTrue(parsed.availableTests.isEmpty())
            assertFalse(parsed.offered)
            assertFalse(parsed.toString().contains("secret"))
        }
        assertEquals(IccoaAudioPath.Declaration.ABSENT, IccoaAudioPath.parse("").declaration)
        assertEquals(IccoaAudioPath.Declaration.NONE, IccoaAudioPath.parse("wfd_audio_codecs: none").declaration)
    }

    @Test fun stereoBaselineIsAvailableOnlyWhenDeclaredAndRemainsStereo() {
        for (mode in AacFraming.entries) {
            val trial = SpeakerTrial(SpeakerTest.AAC_20, mode)
            val session = IccoaAudioNegotiation(trial, prefer51 = true)
            assertFalse(session.received("wfd_audio_codecs: AAC 00000004 00"))
            assertTrue(session.received("wfd_audio_codecs: AAC 00000001 00, LPCM 00000002 00, EAC3 0000000f 00"))
            assertEquals(listOf(SpeakerTest.AAC_20), session.path!!.availableTests)
            assertTrue(session.received("wfd_audio_codecs: AAC 0000000F 00") { error("Live encoder requested") })
            assertEquals("AAC 00000001 00", session.path!!.selection)
            assertFalse(session.response(200))
            session.play()
            assertEquals(trial, session.path!!.trial)
            assertEquals(2, session.path!!.outputChannels)
        }
    }

    @Test fun method8ComparisonIsLimitedToDeclaredAacStereoAnd51WithOriginalFraming() {
        for (test in SpeakerTest.entries) for (option in AacFraming.entries) {
            if (test !in listOf(SpeakerTest.AAC_20, SpeakerTest.AAC_51) || option != AacFraming.ORIGINAL) {
                assertThrows(IllegalArgumentException::class.java) { SpeakerTrial(test, option, wfdOnly = true) }
                continue
            }
            val normal = SpeakerTrial(test)
            val silentControl = normal.copy(wfdOnly = true)
            assertNotEquals(normal.label, silentControl.label)
            val session = IccoaAudioNegotiation(silentControl, prefer51 = true)
            val other = if (test == SpeakerTest.AAC_20) "04" else "01"
            assertFalse(session.received("wfd_audio_codecs: AAC 000000$other 00"))
            val offer = "wfd_audio_codecs: AAC 0000000F 00"
            assertTrue(session.received(offer) { error("Test must not open the live encoder") })
            assertEquals(IccoaAudioPath.parse(offer, normal).selection, session.path!!.selection)
            assertFalse(session.response(200))
            session.play()
            assertEquals(silentControl, session.path!!.trial)
            assertEquals(test.channels, session.path!!.outputChannels)
        }
    }

    @Test fun oneNegotiatedModePerTest() {
        val variants = mapOf(SpeakerTest.AAC_20 to "AAC 00000001 00",
            SpeakerTest.AAC_40 to "AAC 00000002 00", SpeakerTest.AAC_51 to "AAC 00000004 00",
            SpeakerTest.AAC_71 to "AAC 00000008 00", SpeakerTest.AC3_40 to "AC3 00000002 00",
            SpeakerTest.AC3_51 to "AC3 00000004 00")
        for ((mode, expected) in variants) {
            val connection = IccoaAudioNegotiation(SpeakerTrial(mode))
            assertTrue(connection.received("wfd_audio_codecs: AAC 0000000F 05, AC3 00000007 06"))
            assertEquals(expected, connection.path!!.selection)
            assertThrows(IllegalStateException::class.java) { connection.play() }
            connection.response(200)
            assertFalse(connection.path!!.playReceived)
            connection.play()
            assertTrue(connection.path!!.playReceived)
        }
    }

    @Test fun anOfferCanChangeOnReconnectAndM4RejectionDoesNotMeanPlayback() {
        for (available in listOf(false, true)) {
            rtspTestListener().use { server ->
                Socket("127.0.0.1", server.localPort).use { car ->
                    car.soTimeout = 3000
                    val input = DataInputStream(car.getInputStream())
                    fun read() = IccoaRtsp.read(input)
                    fun send(text: String) = car.getOutputStream().write(text.toByteArray())
                    fun respond(request: IccoaRtsp.Message, code: Int, body: String = "") =
                        send("RTSP/1.0 $code Reply\r\nCSeq: ${request.headers["cseq"]}\r\nContent-Length: ${body.length}\r\n\r\n$body")
                    val check = IccoaAudioNegotiation(SpeakerTrial(SpeakerTest.AAC_51))
                    val end = CompletableFuture<String>()
                    val session = IccoaRtsp(server.accept(), { end.complete("Unexpected PLAY") },
                        {}, {}, { reason, _ -> end.complete(reason) }, check)
                    val worker = Thread { session.run() }.apply { start() }
                    try {
                        respond(read(), 200)
                        send("OPTIONS * RTSP/1.0\r\nCSeq: 61\r\n\r\n")
                        assertTrue(read().first.contains("200"))
                        val request = read()
                        assertTrue(request.body.contains("wfd_audio_codecs"))
                        val modes = if (available) "00000005" else "00000001"
                        respond(request, 200, "wfd_audio_codecs: AAC $modes 00\r\n")
                        if (available) {
                            val selection = read()
                            assertTrue(selection.body.contains("wfd_audio_codecs: AAC 00000004 00"))
                            respond(selection, 406)
                        }
                        val reason = end.get(3, TimeUnit.SECONDS)
                        assertTrue(reason, reason.contains(if (available) "406" else "未声明"))
                        assertFalse(check.path!!.playReceived)
                        assertEquals(if (available) 406 else null, check.path!!.status)
                        assertEquals(-1, input.read())
                    } finally {
                        session.close()
                        worker.join(3000)
                    }
                }
            }
        }
    }
}
