package app.ft.iccoa

import app.ft.core.ProtoReader
import dev.carbridge.core.NowPlaying
import org.junit.Assert.*
import org.junit.Test

class IccoaMusicInfoTest {
    private val song = NowPlaying("星空 🎶", "歌手", "专辑", 251000, 12000, true, byteArrayOf(1, 2, 3))
    private val state = IccoaMusicInfo()
    private val messages = mutableListOf<ProtoReader>()
    private fun send() = state.flush { method, bytes ->
        assertEquals(10, method)
        messages += ProtoReader(bytes)
        true
    }

    @Test fun mapsSongFieldsAndRetainsArtworkAcrossPause() {
        state.update(song)
        send()
        val item = messages.single()
        assertEquals("歌手", item.string(1))
        assertEquals("专辑", item.string(2))
        assertEquals(251000L, item.long(5))
        assertEquals("星空 🎶", item.string(6))
        assertEquals(12000, item.int(10))
        assertTrue(item.bool(12))
        assertArrayEquals(song.cover, item.bytes(13))
        state.pause()
        send()
        assertFalse(messages.last().bool(12))
        assertArrayEquals(song.cover, messages.last().bytes(13))
        state.update(song)
        send()
        assertTrue(messages.last().bool(12))
    }

    @Test fun disconnectedLaneReceivesLatestOnlyAndClearsExactlyOnce() {
        state.update(song)
        state.flush { _, _ -> false }
        state.update(NowPlaying("第二首"))
        assertTrue(state.pending)
        send()
        assertEquals("第二首", messages.single().string(6))
        assertFalse(messages.single().has(13))
        state.controlReady()
        send()
        assertEquals(2, messages.size)
        state.update(null)
        state.flush { _, _ -> false }
        assertTrue(state.pending)
        send()
        send()
        assertEquals(3, messages.size)
        assertEquals("", messages.last().string(6))
        assertFalse(messages.last().bool(12))
        assertFalse(state.pending)
    }

    @Test fun progressIsCoalescedButSeeksAndChangesAreImmediate() {
        state.update(song)
        send()
        repeat(10) { state.update(song.copy(positionMs = 12000 + it * 500L)); send() }
        assertEquals(1, messages.size)
        state.update(song.copy(positionMs = 17000))
        send()
        assertEquals(17000, messages.last().int(10))
        state.update(song.copy(positionMs = 1000))
        send()
        assertEquals(1000, messages.last().int(10))
        state.update(song.copy(positionMs = 1001, cover = null))
        send()
        assertFalse(messages.last().has(13))
        assertEquals(4, messages.size)
        state.pause()
        send()
        state.update(song.copy(playing = false, positionMs = 2300, cover = null))
        send()
        assertEquals(2300, messages.last().int(10))
    }

    @Test fun clipsOnlyAtWholeCodePoints() {
        state.update(NowPlaying("歌".repeat(42) + "🎶", "a".repeat(128)))
        send()
        assertEquals("歌".repeat(42), messages.single().string(6))
        assertEquals(127, messages.single().bytes(1)!!.size)
    }

    @Test fun retiredMediaFeedCannotOverwriteNextSong() {
        val seen = mutableListOf<NowPlaying?>()
        val feed = IccoaMediaFeed(IccoaStreamQueue(), null, {}, onMusic = { seen.add(it) })
        feed.nowPlaying(song)
        feed.close()
        feed.nowPlaying(null)
        assertEquals(listOf(song), seen)
    }
}
