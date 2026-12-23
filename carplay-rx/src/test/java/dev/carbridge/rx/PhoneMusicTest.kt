package dev.carbridge.rx

import com.shilapi.xcertplay.iap2.message.Iap2Messages
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import org.junit.Assert.*
import org.junit.Test

class PhoneMusicTest {
    private val music = PhoneMusic()
    private val item = Iap2Messages.buildRaw(0x5001) {
        group(0) { string(1, "歌名 α"); string(6, "唱片"); string(12, "歌手"); u8(26, 8) }
        group(1) { u8(0, 1); u32(1, 45000) }
    }

    @Test fun artworkBeforeTitleAndIncrementalChanges() {
        val jpeg = byteArrayOf(1, 2)
        assertFalse(music.artwork(8, jpeg))
        assertTrue(music.accept(item))
        assertSame(jpeg, music.current!!.cover)
        assertFalse(music.artwork(8, jpeg.copyOf()))
        assertFalse(music.accept(item))
        assertTrue(music.accept(Iap2Messages.buildRaw(0x5001) { group(1) { u8(0, 2) } }))
        assertFalse(music.current!!.playing)
        assertEquals("歌名 α", music.current!!.title)
        assertEquals(45000L, music.current!!.positionMs)
        assertTrue(music.accept(Iap2Messages.buildRaw(0x5001) { group(0) { string(1, "新曲") } }))
        assertNull(music.current!!.cover)
        assertEquals(0L, music.current!!.positionMs)
        assertEquals("唱片", music.current!!.album)
        assertFalse(music.artwork(8, jpeg))
        assertNull(music.current!!.cover)
        assertFalse(music.summary.contains("新曲"))
        assertFalse(music.summary.contains("唱片"))
        assertTrue(music.accept(Iap2Messages.buildRaw(0x5001) { group(0) { string(1, "") } }))
        assertNull(music.current)
    }

    @Test fun malformedOrUnrelatedMessagesCannotClearPlayingTrack() {
        music.accept(item)
        val previous = music.current
        assertFalse(music.accept(Iap2Frame(0x5001, byteArrayOf(0, 1, 2))))
        assertFalse(music.accept(Iap2Messages.buildRaw(0x5201) { group(0) { string(1, "") } }))
        assertFalse(music.accept(Iap2Messages.buildRaw(0x5001) { group(1) { u8(1, 2) } }))
        assertEquals(previous, music.current)
        music.close()
        assertNull(music.current)
    }
}
