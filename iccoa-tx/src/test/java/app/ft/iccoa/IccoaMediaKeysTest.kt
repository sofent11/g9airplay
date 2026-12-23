package app.ft.iccoa

import app.ft.core.ProtoWriter
import app.ft.iccoa.IccoaMediaKeys.Lane.CONTROL
import app.ft.iccoa.IccoaMediaKeys.Lane.UIBC
import dev.carbridge.core.MediaKey
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class IccoaMediaKeysTest {
    private val keys = IccoaMediaKeys()
    private val sent = mutableListOf<MediaKey>()
    private fun push(key: CarKey?, time: Long, lane: IccoaMediaKeys.Lane = UIBC) {
        keys.receive(lane, key, time, sent::add)
    }

    @Test fun controlAndUibcMatchTheSameMediaCommands() {
        assertEquals(12, CarKey.METHOD)
        for ((code, action) in mapOf(88 to MediaKey.PREVIOUS, 87 to MediaKey.NEXT,
            126 to MediaKey.PLAY, 127 to MediaKey.PAUSE, 85 to MediaKey.TOGGLE)) {
            val control = CarKey.control(ProtoWriter().int32(2, code).int64(4, 1800000000000L).toByteArray())
            val uibc = CarKey.uibc(JSONObject("""{"type":2,"action":0,"keycode":$code,"metaState":0}"""))
            assertEquals(CarKey(code, true), control)
            assertEquals(control, uibc)
            assertEquals(action, control!!.media)
            val up = ProtoWriter().int32(1, 1).int32(2, code).int32(3, 0).int64(4, 9).toByteArray()
            assertEquals(CarKey(code, false), CarKey.control(up))
        }
    }

    @Test fun rejectsMalformedKeysAndTruncatedSuffixEvenAfterValidKey() {
        for (body in listOf(byteArrayOf(), byteArrayOf(8, 0), byteArrayOf(16, 87, 32),
            byteArrayOf(16, 87, 16, 88), byteArrayOf(16, 87, 8, 2), byteArrayOf(18, 1, 87),
            byteArrayOf(8, 0, 8, 0, 16, 87), ByteArray(80),
            ProtoWriter().int64(2, 0x100000057L).toByteArray())) assertNull(CarKey.control(body))
        for (json in listOf("""{"action":0}""", """{"keycode":87}""",
            """{"action":0,"keycode":87.3}""", """{"action":0,"keycode":4294967383}""",
            """{"type":1,"keycode":87,"action":0}""", """{"keycode":87,"action":2}"""))
            assertNull(CarKey.uibc(JSONObject(json)))
    }

    @Test fun bothPathsAndHeldDownSendOnlyOneClickUntilReleased() {
        push(CarKey(87, true), 0)
        push(CarKey(87, false), 15)
        push(CarKey(87, true), 35, CONTROL)
        push(CarKey(87, false), 38, CONTROL)
        push(CarKey(87, true), 72)
        push(CarKey(87, true), 275)
        push(CarKey(87, true, true), 530)
        push(CarKey(87, false), 660)
        push(CarKey(87, false), 661)
        assertEquals(listOf(MediaKey.NEXT, MediaKey.NEXT), sent)
        assertTrue(keys.summary.contains("重复 3"))
    }

    @Test fun toggleAndExplicitPauseAreOneGestureButOppositeCommandsBothPass() {
        push(CarKey(85, true), 10)
        push(CarKey(127, true), 80, CONTROL)
        push(CarKey(127, false), 85, CONTROL)
        push(CarKey(126, true), 440, CONTROL)
        push(CarKey(127, true), 480)
        assertEquals(listOf(MediaKey.TOGGLE, MediaKey.PLAY, MediaKey.PAUSE), sent)
    }

    @Test fun mediaFocusVoiceVolumeAndTextAreNotMediaPlaybackKeys() {
        listOf(4, 24, 25, 29, 79, 86, 89, 90, 231, 8106, 8107, 8114, 8115, 8118).forEach {
            push(CarKey(it, true), 0)
        }
        assertTrue(sent.isEmpty())
        assertFalse(keys.summary.contains("8107"))
    }

    @Test fun noReplayAfterIdleOrGenerationChangeAndLostUpCanRecover() {
        keys.receive(UIBC, CarKey(88, true), 0) { false }
        keys.reset()
        push(CarKey(88, true), 15)
        push(CarKey(88, true), 50)
        push(CarKey(88, true), 1500)
        keys.reset()
        push(CarKey(88, true), 1530, CONTROL)
        assertEquals(List(3) { MediaKey.PREVIOUS }, sent)
        assertTrue(keys.summary.contains("未转交 1"))
    }
}
