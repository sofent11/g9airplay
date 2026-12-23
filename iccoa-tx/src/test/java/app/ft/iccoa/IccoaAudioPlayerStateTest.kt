package app.ft.iccoa

import app.ft.core.ProtoReader
import dev.carbridge.core.SpeakerTest
import dev.carbridge.core.SpeakerTrial
import org.junit.Assert.*
import org.junit.Test

class IccoaAudioPlayerStateTest {
    private fun negotiated(reject: Boolean = false, prefer51: Boolean = true): IccoaAudioPath {
        val audio = IccoaAudioNegotiation(prefer51 = prefer51)
        assertTrue(audio.received("wfd_audio_codecs: AAC 0000000F 00") { true })
        if (reject) assertTrue(audio.response(406))
        assertFalse(audio.response(200))
        audio.play()
        return requireNotNull(audio.path)
    }

    @Test fun forcedStereoKeepsG9PlayerStereoThroughPauseAndResume() {
        val path = negotiated(prefer51 = false)
        assertEquals("AAC 00000001 00", path.selection)
        val player = IccoaAudioPlayerState()
        player.controlReady()
        var last: PlayerWrite? = null
        for (state in listOf(0, 2, 3)) {
            if (state == 2) player.pause() else player.play(path)
            assertEquals(state, player.flush { bytes ->
                last = PlayerWrite.from(bytes, last)
                assertEquals(2, ProtoReader(bytes).int(4))
                true
            })
        }
        assertEquals(PlayerWrite(3, 3, 2, "audio/mp4a-latm", listOf(0, 2, 3)), last)
        assertEquals(3, player.queuedCount)
    }

    @Test fun g9StartPauseResumeAndReconnectedLaneUseAcceptedSixChannels() {
        val path = negotiated()
        assertEquals("AAC 00000004 00", path.selection)
        val player = IccoaAudioPlayerState()
        var last: PlayerWrite? = null
        fun flush() = player.flush { bytes ->
            last = PlayerWrite.from(bytes, last)
            assertEquals(6, ProtoReader(bytes).int(4))
            assertEquals(2, ProtoReader(bytes).int(5))
            true
        }
        player.controlReady()
        player.pause()
        assertNull(flush())
        player.play(path)
        assertNull(player.flush { false })
        assertEquals(0, flush())
        player.pause()
        assertEquals(2, flush())
        player.play(path)
        assertEquals(3, flush())
        player.controlReady()
        assertEquals(0, flush())
        assertNull(flush())
        assertEquals(PlayerWrite(4, 0, 6, "audio/mp4a-latm", listOf(0, 2, 3, 0)), last)
        assertEquals(4, player.queuedCount)
    }

    @Test fun m4RejectionAndStereoCarKeepPlayerStereoDespiteRequestedSurround() {
        val path = negotiated(reject = true)
        assertEquals("AAC 00000001 00", path.selection)
        val player = IccoaAudioPlayerState()
        player.play(path)
        assertEquals(0, player.flush { bytes ->
            assertEquals(PlayerWrite(1, 0, 2, "audio/mp4a-latm"), PlayerWrite.from(bytes, null))
            true
        })
        player.controlReady()
        assertFalse(player.pending)
    }

    @Test fun speakerTestMatchesEachSelectedFormatAndKeepsPcmEncoding() {
        for (mode in SpeakerTest.entries) {
            val player = IccoaAudioPlayerState()
            val trial = IccoaAudioNegotiation(SpeakerTrial(mode))
            assertTrue(trial.received("wfd_audio_codecs: AAC 0000000F 00, AC3 00000007 00"))
            trial.response(200)
            trial.play()
            player.play(trial.path)
            assertEquals(0, player.flush { bytes ->
                val message = ProtoReader(bytes)
                assertEquals(mode.channels, message.int(4))
                assertEquals(2, message.int(5))
                assertEquals(if (mode.isAc3) "audio/ac3" else "audio/mp4a-latm", message.string(6))
                true
            })
        }
    }

    @Test fun wfdOnlyNeverQueuesOnStartMuteResumeOrControlReconnect() {
        for (mode in listOf(SpeakerTest.AAC_20, SpeakerTest.AAC_51)) {
            val trial = SpeakerTrial(mode, wfdOnly = true)
            val player = IccoaAudioPlayerState(trial)
            val audio = IccoaAudioNegotiation(trial)
            assertTrue(audio.received("wfd_audio_codecs: AAC 00000005 00"))
            audio.response(200)
            audio.play()
            fun assertIdle() {
                assertNull(player.flush { error("Unexpected method 8 for ${trial.label}") })
                assertFalse(player.pending)
                assertEquals(0, player.queuedCount)
            }
            player.play()
            assertIdle()
            repeat(2) {
                player.play(audio.path)
                assertIdle()
                player.controlReady()
                assertIdle()
                player.pause()
                assertIdle()
                player.play(audio.path)
                assertIdle()
                player.controlReady()
                assertIdle()
                player.reset()
            }
            val standard = IccoaAudioPlayerState(SpeakerTrial(mode))
            standard.controlReady()
            standard.play(audio.path!!.copy(trial = SpeakerTrial(mode)))
            assertEquals(0, standard.flush { ProtoReader(it).int(4) == mode.channels })
        }
    }

    @Test fun queuedAndWrittenCommandsRemainDistinctAndHistoryIsBounded() {
        val player = IccoaAudioPlayerState()
        val messages = mutableListOf<ByteArray>()
        val path = negotiated()
        player.play(path)
        assertNull(player.flush { false })
        assertEquals(0, player.queuedCount)
        assertTrue(player.pending)
        repeat(11) { i ->
            if (i % 2 == 0) player.play(path) else player.pause()
            assertNotNull(player.flush(messages::add))
            assertNull(player.flush(messages::add))
        }
        assertEquals(11, player.queuedCount)
        var confirmed: PlayerWrite? = null
        for (message in messages.dropLast(1)) confirmed = PlayerWrite.from(message, confirmed)
        assertEquals(10, confirmed?.count)
        assertEquals(listOf(3, 2, 3, 2, 3, 2, 3, 2), confirmed?.recent)
        assertEquals(6, confirmed?.field4)
        player.reset()
        assertEquals(0, player.queuedCount)
        assertFalse(player.pending)
    }

    @Test fun delayedLaneReceivesAacStartWithReferenceFields() {
        val player = IccoaAudioPlayerState()
        player.play()
        repeat(3) { assertNull(player.flush { false }) }
        assertTrue(player.pending)
        assertEquals(0, player.flush { bytes ->
            val body = ProtoReader(bytes)
            assertEquals(setOf(1, 2, 3, 4, 5, 6), body.fields.keys)
            assertEquals(16, body.int(1))
            assertEquals(0, body.int(2))
            assertEquals(48000, body.int(3))
            assertEquals(2, body.int(4))
            assertEquals(2, body.int(5)) // UCar encoding_format PCM_16BIT
            assertEquals("audio/mp4a-latm", body.string(6))
            assertTrue(bytes.toList().zipWithNext().any { (a, b) ->
                (a.toInt() and 0xff) == 0x28 && (b.toInt() and 0xff) == 0x02
            })
            true
        })
        assertFalse(player.pending)
    }

    @Test fun pauseSupersedesAnUnsentStart() {
        val player = IccoaAudioPlayerState()
        player.play()
        player.flush { false }
        player.pause()
        assertEquals(2, player.flush { assertEquals(2, ProtoReader(it).int(2)); true })
        player.play()
        assertEquals(3, player.flush { true })
    }

    @Test fun repeatedPlayDoesNotRestartAnActivePlayer() {
        val player = IccoaAudioPlayerState()
        val states = mutableListOf<Int>()
        fun flush() = player.flush { states += ProtoReader(it).int(2); true }
        player.play(); flush()
        player.play(); flush()
        player.pause(); flush()
        player.pause(); flush()
        player.play(); flush()
        assertEquals(listOf(0, 2, 3), states)
    }

    @Test fun reconnectDropsPendingStateAndStartsANewPlayer() {
        val player = IccoaAudioPlayerState()
        player.play(); player.flush { true }
        player.pause(); player.flush { false }
        player.reset()
        assertFalse(player.pending)
        player.pause()
        assertNull(player.flush { fail("No old-session notification should be sent"); true })
        player.play()
        assertEquals(0, player.flush { true })
    }

    @Test fun failedPauseIsNotReplayedAfterAnotherPlay() {
        val player = IccoaAudioPlayerState()
        player.play(); player.flush { true }
        player.pause(); player.flush { false }
        player.play()
        assertFalse(player.pending)
        assertNull(player.flush { fail("Receiver already has the active state"); true })
    }
}
