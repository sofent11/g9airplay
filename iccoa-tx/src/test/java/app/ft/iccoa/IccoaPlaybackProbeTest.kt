package app.ft.iccoa

import app.ft.core.ProtoWriter
import org.junit.Assert.*
import org.junit.Test
import java.util.PriorityQueue

class IccoaPlaybackProbeTest {
    private fun reading(value: String) = PlaybackSample.parse(200, "wfd2_audio_playback_status: $value\r\n")

    @Test fun bufferAndPtsAreOptionalIndependentlyAndZeroIsData() {
        val both = reading("0000 0000000000")
        assertEquals(PlaybackResult.DATA, both.result)
        assertEquals(0, both.bufferMs)
        assertEquals(0L, both.pts90k)
        assertEquals(42, reading("0042 none").bufferMs)
        assertNull(reading("0042 none").ptsField)
        assertNull(reading("none 0000A00000").bufferMs)
        assertEquals(81920L, reading("none 0000a00000").pts90k)
        assertNull(reading("0001 0000000001").pts90k)
        assertEquals(1L, reading("0001 0000000001").ptsField)
        assertEquals(PlaybackResult.NONE, reading("none NONE").result)
        assertEquals(PlaybackResult.NONE, reading("none").result)
        assertEquals(PlaybackResult.MISSING, PlaybackSample.parse(200, "other: 0000 0000000000").result)
        assertEquals(PlaybackResult.INVALID, PlaybackSample.parse(null, "").result)
        assertEquals(PlaybackResult.REJECTED, PlaybackSample.parse(451, "wfd2_audio_playback_status: 0000 0000000000").result)
    }

    @Test fun ignoresExtraneousFieldsAndRejectsDuplicatesAndNonNumericData() {
        val field = "WFD2_AUDIO_PLAYBACK_STATUS: 0048\t0000A00000\r\n"
        val ok = PlaybackSample.parse(200, "vendor: HIDDEN\r\n$field")
        assertEquals(48, ok.bufferMs)
        assertFalse(ok.toString().contains("HIDDEN"))
        assertEquals(PlaybackResult.INVALID, PlaybackSample.parse(200, field + field).result)
        for (bad in listOf("1 0000000000", "00000 none", "0012 123456789", "none 12345678901", "0001 SECRET",
            "-101 0000000000", "0000 0000000000 HIDDEN", "0000 00000000XZ")) {
            assertEquals(bad, PlaybackResult.INVALID, reading(bad).result)
            assertFalse(reading(bad).toString().contains("HIDDEN"))
        }
    }

    @Test fun elapsedPtsUsesTheUpper33BitsAndHandlesWrap() {
        fun delta(a: String, b: String) = PlaybackReport(PlaybackResult.NONE,
            samples = listOf(reading("0010 $a"), reading("0010 $b")), sampling = false).ptsDelta
        assertEquals(180000L, delta("0000000000", "00015F9000"))
        assertEquals(2L, delta("FFFFFFFF80", "0000000080"))
        assertEquals(0L, delta("0000000000", "0000000000"))
        assertNull(delta("0000000000", "none"))
        assertNull(delta("0000000001", "0000000002"))
    }

    private class Fixture(val connected: Boolean = true) {
        var clock = 0L
        val control = mutableListOf<Int>()
        val reads = mutableListOf<Long>()
        val replies = mutableListOf<(PlaybackSample) -> Unit>()
        val tasks = PriorityQueue<Pair<Long, () -> Unit>>(compareBy { it.first })
        val probe = IccoaPlaybackProbe({ clock }, { delay, task -> tasks.add(clock + delay to task) },
            { method, body ->
                assertTrue(body.isEmpty())
                control += method
                connected
            }, { callback -> reads += clock; replies += callback })

        fun runUntil(time: Long) {
            while (tasks.isNotEmpty() && tasks.first().first <= time) {
                val (at, task) = tasks.remove()
                clock = at
                task()
            }
            clock = time
        }
    }

    @Test fun manualOnlyOneControlRequestAndTwoTimedReadingsWithoutAnyMethod8() {
        val f = Fixture()
        val config = ProtoWriter().string(1, "PRIVATE").string(17, "v1.2.12-202301290958-revision")
            .string(25, "PRIVATE").toByteArray()
        f.probe.config(config)
        assertNull(f.probe.report)
        assertTrue(f.reads.isEmpty() && f.control.isEmpty())
        assertTrue(f.probe.start(round = 1))
        assertFalse(f.probe.start(round = 1))
        f.probe.config(config)
        f.runUntil(1499)
        assertTrue(f.reads.isEmpty())
        f.runUntil(1600)
        f.replies.single()(reading("0120 0000000000"))
        f.runUntil(3550)
        f.replies.last()(reading("0090 00015F9000"))
        val report = requireNotNull(f.probe.report)
        assertEquals("1.2.12", report.sdkVersion)
        assertFalse(report.busy)
        assertFalse(report.toString().contains("PRIVATE") || report.toString().contains("2023"))
        assertEquals(listOf(1500L, 3548L), f.reads)
        assertEquals(listOf(1600L, 3550L), report.samples.map { it.elapsedMs })
        assertTrue(f.probe.start())
        f.runUntil(3550)
        assertEquals(listOf(24), f.control)
        assertEquals("1.2.12", f.probe.report?.sdkVersion)
        assertEquals(3550L, f.reads.last())
    }

    @Test fun stopsOnEmptyRejectedOrTimedOutRepliesAndSeparatesSdkTimeout() {
        for (result in listOf(PlaybackResult.REJECTED, PlaybackResult.TIMEOUT, PlaybackResult.NONE,
            PlaybackResult.MISSING, PlaybackResult.INVALID, PlaybackResult.NOT_SENT)) {
            val f = Fixture()
            f.probe.start()
            f.runUntil(1)
            f.replies.single()(PlaybackSample(result))
            assertTrue(f.probe.report!!.busy)
            f.runUntil(4_000)
            f.probe.config(ProtoWriter().string(17, "2.1").toByteArray())
            assertEquals(1, f.reads.size)
            assertEquals(PlaybackResult.TIMEOUT, f.probe.report!!.sdkResult)
            assertEquals(result, f.probe.report!!.samples.single().result)
            assertFalse(f.probe.report!!.busy)
        }
    }

    @Test fun interruptedReadCannotContaminateLaterPlayback() {
        val f = Fixture(connected = false)
        f.probe.start(round = 1)
        f.probe.interrupt()
        f.runUntil(2000)
        assertTrue(f.reads.isEmpty())
        assertTrue(f.probe.report!!.interrupted)
        f.probe.start()
        f.runUntil(2001)
        f.probe.interrupt()
        f.probe.start(round = 1)
        f.replies.single()(reading("0100 0000000000"))
        f.runUntil(4000)
        f.replies.last()(reading("0000 0000a00000"))
        f.probe.interrupt()
        f.runUntil(9000)
        assertEquals(listOf(2000L, 3501L), f.reads)
        assertEquals(PlaybackResult.NOT_SENT, f.probe.report!!.sdkResult)
        assertEquals(81920L, f.probe.report!!.samples.single().pts90k)
        assertFalse(f.probe.report!!.busy)
    }

    @Test fun configOnlyRetainsNumericVersionWhenExplicitlyRequested() {
        val cases = listOf(
            ProtoWriter().string(17, "v3.4.1_202609").toByteArray() to PlaybackResult.DATA,
            ProtoWriter().string(17, "").toByteArray() to PlaybackResult.NONE,
            ProtoWriter().string(25, "HIDDEN").toByteArray() to PlaybackResult.MISSING,
            ProtoWriter().string(17, "HIDDEN").toByteArray() to PlaybackResult.INVALID,
            ProtoWriter().string(17, "1.2.3").string(17, "2.3.4").toByteArray() to PlaybackResult.INVALID,
            ProtoWriter().int32(17, 12345).toByteArray() to PlaybackResult.INVALID
        )
        for ((body, expected) in cases) {
            val f = Fixture()
            f.probe.start(round = 1)
            f.probe.config(body)
            assertEquals(expected, f.probe.report!!.sdkResult)
            assertEquals(if (expected == PlaybackResult.DATA) "3.4.1" else null, f.probe.report!!.sdkVersion)
            assertFalse(f.probe.report.toString().contains("HIDDEN"))
        }
    }
}
